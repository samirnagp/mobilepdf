package com.example.smartcompressor.repository

import android.content.Context
import android.net.Uri
import com.example.smartcompressor.engine.CompressionEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object RemoteCompressorRepository {
    private const val SERVER_URL = "http://10.0.2.2:3000/api/compress"

    suspend fun compressViaServer(
        context: Context,
        fileUri: Uri,
        targetKb: Int
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val mimeType = context.contentResolver.getType(fileUri)
                ?: throw IllegalArgumentException("Unable to determine file type")
            val fileName = CompressionEngine.getFileName(context, fileUri)
            val boundary = "----SizeSnap${UUID.randomUUID()}"
            val connection = URL(SERVER_URL).openConnection() as HttpURLConnection

            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 30_000
                connection.readTimeout = 120_000
                connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")

                connection.outputStream.use { output ->
                    output.write("--$boundary\r\n".toByteArray())
                    output.write(
                        "Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n".toByteArray()
                    )
                    output.write("Content-Type: $mimeType\r\n\r\n".toByteArray())
                    context.contentResolver.openInputStream(fileUri)?.use { input ->
                        input.copyTo(output)
                    } ?: throw IllegalArgumentException("Unable to open selected file")
                    output.write("\r\n--$boundary\r\n".toByteArray())
                    output.write("Content-Disposition: form-data; name=\"targetKb\"\r\n\r\n".toByteArray())
                    output.write("$targetKb\r\n".toByteArray())
                    output.write("--$boundary--\r\n".toByteArray())
                }

                if (connection.responseCode !in 200..299) {
                    val errorMessage = connection.errorStream?.bufferedReader()?.use { it.readText() }
                        ?.ifBlank { "Server returned HTTP ${connection.responseCode}" }
                        ?: "Server returned HTTP ${connection.responseCode}"
                    throw IllegalStateException(errorMessage)
                }

                val extension = when (mimeType) {
                    "application/pdf" -> "pdf"
                    else -> "jpg"
                }
                val outputFile = File(context.cacheDir, "compressed_${targetKb}kb.$extension")
                connection.inputStream.use { input ->
                    FileOutputStream(outputFile).use { output -> input.copyTo(output) }
                }
                outputFile
            } finally {
                connection.disconnect()
            }
        }
    }
}
