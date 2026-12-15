const express = require('express');
const path = require('path');
const multer = require('multer');
const sharp = require('sharp');
const { PDFDocument } = require('pdf-lib');
const { createCanvas } = require('@napi-rs/canvas');
const cors = require('cors');

const app = express();
app.use(cors());

const publicDir = path.join(__dirname, 'public');
app.use(express.static(publicDir));

app.get('/', (req, res) => {
    res.sendFile(path.join(publicDir, 'index.html'));
});

const upload = multer({
    storage: multer.memoryStorage(),
    limits: { fileSize: 25 * 1024 * 1024 } // 25 MB max
});

/**
 * Iterative image compression to hit exact target KB
 */
async function compressImageToTarget(buffer, targetBytes) {
    const metadata = await sharp(buffer).metadata();
    let currentWidth = metadata.width || 1200;

    for (let scalePass = 0; scalePass < 12; scalePass++) {
        for (let quality = 80; quality >= 10; quality -= 15) {
            const outBuffer = await sharp(buffer)
                .flatten({ background: '#ffffff' })
                .resize({ width: Math.max(currentWidth, 24), withoutEnlargement: true })
                .jpeg({ quality, mozjpeg: true })
                .toBuffer();

            if (outBuffer.length <= targetBytes) {
                return outBuffer;
            }
        }
        currentWidth = Math.floor(currentWidth * 0.70);
    }

    return sharp(buffer)
        .resize({ width: 48 })
        .jpeg({ quality: 10 })
        .toBuffer();
}

/**
 * Render PDF pages using pdfjs-dist + @napi-rs/canvas, compress each page, and rebuild PDF
 */
async function compressPdfToTarget(pdfBuffer, targetBytes) {
    const pdfjsLib = await import('pdfjs-dist/legacy/build/pdf.mjs');
    const loadingTask = pdfjsLib.getDocument({
        data: new Uint8Array(pdfBuffer),
        useSystemFonts: true
    });
    const pdfDoc = await loadingTask.promise;
    const numPages = pdfDoc.numPages;

    const newPdf = await PDFDocument.create();
    const overhead = 2000;
    const perPageBudget = Math.max(Math.floor((targetBytes - overhead) / numPages), 600);

    const baseScale = targetBytes <= 15 * 1024 ? 0.45 : targetBytes <= 60 * 1024 ? 0.70 : 1.0;
    const pagePenalty = numPages > 5 ? Math.max(5 / numPages, 0.25) : 1.0;
    const renderScale = Math.max(baseScale * pagePenalty, 0.20);

    for (let pageNum = 1; pageNum <= numPages; pageNum++) {
        const page = await pdfDoc.getPage(pageNum);
        const viewport = page.getViewport({ scale: renderScale });

        const canvas = createCanvas(Math.floor(viewport.width), Math.floor(viewport.height));
        const context = canvas.getContext('2d');

        // Fill white background
        context.fillStyle = '#ffffff';
        context.fillRect(0, 0, canvas.width, canvas.height);

        await page.render({ canvasContext: context, viewport }).promise;

        const rawPngBuffer = canvas.toBuffer('image/png');
        const compressedJpgBuffer = await compressImageToTarget(rawPngBuffer, perPageBudget);

        const embeddedImg = await newPdf.embedJpg(compressedJpgBuffer);
        const newPage = newPdf.addPage([embeddedImg.width, embeddedImg.height]);
        newPage.drawImage(embeddedImg, {
            x: 0,
            y: 0,
            width: embeddedImg.width,
            height: embeddedImg.height
        });
    }

    const savedBytes = await newPdf.save();
    return Buffer.from(savedBytes);
}

app.post('/api/compress', upload.single('file'), async (req, res) => {
    try {
        if (!req.file) {
            console.log('[ERROR] Request received with NO file');
            return res.status(400).json({ error: 'No file uploaded' });
        }

        const targetKb = parseInt(req.body.targetKb || '50', 10);
        const safeTargetBytes = Math.floor(targetKb * 1024 * 0.96);
        const mimeType = req.file.mimetype;

        console.log(`[INCOMING] ${req.file.originalname} (${mimeType}) | Original: ${(req.file.size / 1024).toFixed(1)} KB | Target: ${targetKb} KB`);

        if (mimeType.startsWith('image/')) {
            const compressedBuffer = await compressImageToTarget(req.file.buffer, safeTargetBytes);
            console.log(`[SUCCESS] Compressed JPEG: ${(compressedBuffer.length / 1024).toFixed(1)} KB`);
            res.set({
                'Content-Type': 'image/jpeg',
                'Content-Disposition': `attachment; filename="compressed_${targetKb}kb.jpg"`,
                'X-Compressed-Size': compressedBuffer.length
            });
            return res.send(compressedBuffer);
        }

        if (mimeType === 'application/pdf') {
            const compressedPdfBuffer = await compressPdfToTarget(req.file.buffer, safeTargetBytes);
            console.log(`[SUCCESS] Compressed PDF: ${(compressedPdfBuffer.length / 1024).toFixed(1)} KB`);
            res.set({
                'Content-Type': 'application/pdf',
                'Content-Disposition': `attachment; filename="compressed_${targetKb}kb.pdf"`,
                'X-Compressed-Size': compressedPdfBuffer.length
            });
            return res.send(compressedPdfBuffer);
        }

        return res.status(400).json({ error: `Unsupported file type: ${mimeType}` });
    } catch (err) {
        console.error('[ERROR] Compression failed:', err);
        res.status(500).json({ error: err.message || 'Compression failed on server' });
    }
});

// Handle Multer file-size limit errors cleanly
app.use((err, req, res, next) => {
    if (err instanceof multer.MulterError && err.code === 'LIMIT_FILE_SIZE') {
        return res.status(413).json({ error: 'File exceeds the 25 MB maximum limit.' });
    }
    next(err);
});

const PORT = process.env.PORT || 3000;
app.listen(PORT, '0.0.0.0', () => {
    console.log(`Compression server running on port ${PORT}`);
});