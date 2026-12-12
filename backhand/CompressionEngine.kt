package com.example.smartcompressor.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

enum class TargetSize(val label: String, val bytes: Long) {
    KB_10("10 KB", 10 * 1024L),
    KB_50("50 KB", 50 * 1024L),
    KB_100("100 KB", 100 * 1024L),
    KB_200("200 KB", 200 * 1024L)
}

data class CompressionResult(
    val outputFile: File,
    val fileName: String,
    val mimeType: String,
    val originalSizeBytes: Long,
    val compressedSizeBytes: Long
)

object CompressionEngine {

    suspend fun compressFile(
        context: Context,
        uri: Uri,
        targetSize: TargetSize
    ): Result<CompressionResult> = withContext(Dispatchers.IO) {
        try {
            val mimeType = context.contentResolver.getType(uri) ?: ""
            val originalName = getFileName(context, uri)
            val originalSize = getFileSize(context, uri)

            // Leave a 4% safety buffer so the final file never exceeds the strict limit
            val safeTargetBytes = (targetSize.bytes * 0.96).toLong()

            when {
                mimeType.startsWith("image/") -> {
                    val compressedBytes = compressImageUriToTarget(context, uri, safeTargetBytes)
                    val outName = "compressed_${targetSize.label.replace(" ", "")}_${originalName.substringBeforeLast(".")}.jpg"
                    val outFile = File(context.cacheDir, outName)
                    outFile.writeBytes(compressedBytes)

                    Result.success(
                        CompressionResult(
                            outputFile = outFile,
                            fileName = outName,
                            mimeType = "image/jpeg",
                            originalSizeBytes = originalSize,
                            compressedSizeBytes = outFile.length()
                        )
                    )
                }

                mimeType == "application/pdf" -> {
                    val outName = "compressed_${targetSize.label.replace(" ", "")}_${originalName.substringBeforeLast(".")}.pdf"
                    val outFile = File(context.cacheDir, outName)
                    compressPdfUriToTarget(context, uri, outFile, safeTargetBytes)

                    Result.success(
                        CompressionResult(
                            outputFile = outFile,
                            fileName = outName,
                            mimeType = "application/pdf",
                            originalSizeBytes = originalSize,
                            compressedSizeBytes = outFile.length()
                        )
                    )
                }

                else -> Result.failure(IllegalArgumentException("Unsupported file type: $mimeType"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun compressImageUriToTarget(context: Context, uri: Uri, maxBytes: Long): ByteArray {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open image stream")
        val originalBitmap = BitmapFactory.decodeStream(inputStream)
        inputStream.close()

        // Ensure white background for transparent PNGs converted to JPEG
        val cleanBitmap = Bitmap.createBitmap(originalBitmap.width, originalBitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(cleanBitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(originalBitmap, 0f, 0f, null)
        if (cleanBitmap != originalBitmap) originalBitmap.recycle()

        return compressBitmapToTarget(cleanBitmap, maxBytes)
    }

    /**
     * Core Iterative Algorithm:
     * Combines Binary Search on JPEG quality + Resolution Downscaling until size <= maxBytes.
     */
    private fun compressBitmapToTarget(sourceBitmap: Bitmap, maxBytes: Long): ByteArray {
        var currentBitmap = sourceBitmap
        var bestBytes = ByteArray(0)

        // Up to 12 downscale passes if ultra-small targets (e.g., 10 KB) are requested
        for (scalePass in 0..12) {
            var minQuality = 5
            var maxQuality = 100
            var passBest: ByteArray? = null

            // Binary search for highest quality that fits under maxBytes
            while (minQuality <= maxQuality) {
                val midQuality = (minQuality + maxQuality) / 2
                val baos = ByteArrayOutputStream()
                currentBitmap.compress(Bitmap.CompressFormat.JPEG, midQuality, baos)
                val data = baos.toByteArray()

                if (data.size <= maxBytes) {
                    passBest = data
                    minQuality = midQuality + 1 // Try higher quality
                } else {
                    maxQuality = midQuality - 1 // Reduce quality
                }
            }

            if (passBest != null) {
                if (currentBitmap != sourceBitmap) currentBitmap.recycle()
                return passBest
            }

            // Even at quality = 5, file is too big -> downscale dimensions by 70%
            val newWidth = (currentBitmap.width * 0.70f).toInt().coerceAtLeast(16)
            val newHeight = (currentBitmap.height * 0.70f).toInt().coerceAtLeast(16)
            val scaled = Bitmap.createScaledBitmap(currentBitmap, newWidth, newHeight, true)
            if (currentBitmap != sourceBitmap) currentBitmap.recycle()
            currentBitmap = scaled

            // Fallback capture in case we hit the final pass
            val fallbackBaos = ByteArrayOutputStream()
            currentBitmap.compress(Bitmap.CompressFormat.JPEG, 5, fallbackBaos)
            bestBytes = fallbackBaos.toByteArray()
        }

        if (currentBitmap != sourceBitmap) currentBitmap.recycle()
        return bestBytes
    }

    private fun compressPdfUriToTarget(
        context: Context,
        uri: Uri,
        outputFile: File,
        maxTotalBytes: Long
    ) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open PDF descriptor")

        val renderer = PdfRenderer(pfd)
        val pageCount = renderer.pageCount
        if (pageCount == 0) {
            renderer.close()
            pfd.close()
            throw IllegalStateException("PDF has 0 pages")
        }

        // Calculate how many bytes each page can afford
        val pdfOverhead = 2000L
        val availableBudget = (maxTotalBytes - pdfOverhead).coerceAtLeast(pageCount * 600L)
        val perPageBudget = availableBudget / pageCount

        val pdfDocument = PdfDocument()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        // Shrink render scale dynamically based on both target size AND page count
        val baseScale = when {
            maxTotalBytes <= 15 * 1024L -> 0.45f
            maxTotalBytes <= 60 * 1024L -> 0.70f
            else -> 1.0f
        }
        val pagePenalty = if (pageCount > 5) (5f / pageCount).coerceAtLeast(0.25f) else 1.0f
        val renderScale = (baseScale * pagePenalty).coerceAtLeast(0.20f)

        for (i in 0 until pageCount) {
            val page = renderer.openPage(i)
            val renderWidth = (page.width * renderScale).toInt().coerceAtLeast(100)
            val renderHeight = (page.height * renderScale).toInt().coerceAtLeast(100)

            val pageBitmap = Bitmap.createBitmap(renderWidth, renderHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(pageBitmap)
            canvas.drawColor(Color.WHITE)
            page.render(pageBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            page.close()

            // Compress rendered page to fit perPageBudget
            val compressedPageBytes = compressBitmapToTarget(pageBitmap, perPageBudget)
            pageBitmap.recycle()

            val compressedPageBitmap = BitmapFactory.decodeByteArray(
                compressedPageBytes, 0, compressedPageBytes.size
            )

            val pageInfo = PdfDocument.PageInfo.Builder(
                compressedPageBitmap.width,
                compressedPageBitmap.height,
                i + 1
            ).create()

            val newPage = pdfDocument.startPage(pageInfo)
            newPage.canvas.drawBitmap(compressedPageBitmap, 0f, 0f, paint)
            pdfDocument.finishPage(newPage)
            compressedPageBitmap.recycle()
        }

        FileOutputStream(outputFile).use { out ->
            pdfDocument.writeTo(out)
        }

        pdfDocument.close()
        renderer.close()
        pfd.close()
    }

    /**
     * Saves the compressed cache file directly to the user's public Downloads folder.
     */
    suspend fun saveToDownloads(context: Context, result: CompressionResult): Uri? =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, result.fileName)
                    put(MediaStore.Downloads.MIME_TYPE, result.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SizeSnap")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                uri?.let {
                    context.contentResolver.openOutputStream(it)?.use { out ->
                        result.outputFile.inputStream().copyTo(out)
                    }
                }
                uri
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val destFile = File(downloadsDir, result.fileName)
                result.outputFile.copyTo(destFile, overwrite = true)
                Uri.fromFile(destFile)
            }
        }

    fun getFileName(context: Context, uri: Uri): String {
        var name = "document"
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                name = cursor.getString(nameIndex)
            }
        }
        return name
    }

    fun getFileSize(context: Context, uri: Uri): Long {
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && sizeIndex >= 0) {
                size = cursor.getLong(sizeIndex)
            }
        }
        return size
    }
}