package com.example.narratethis

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Reads text from scanned PDFs and photos with ML Kit's on-device text recognition.
 * Everything happens on the phone: nothing is uploaded, and it works offline.
 */
object Ocr {
    /** Longest side of a rendered page or decoded photo, in pixels. Big enough for small print. */
    private const val MAX_SIDE = 2400

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Reads every page of a PDF. [onProgress] gets (page, pageCount), 1-based. */
    suspend fun pdfToText(file: File, onProgress: (Int, Int) -> Unit = { _, _ -> }): String {
        val pages = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            val fd = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: Exception) {
                throw IOException("Couldn't open this PDF", e)
            }
            val renderer = try {
                PdfRenderer(fd)
            } catch (e: Exception) {
                fd.close()
                throw IOException("This PDF can't be read (it may be password protected or damaged)", e)
            }
            renderer.use {
                for (i in 0 until renderer.pageCount) {
                    coroutineContext.ensureActive()
                    withContext(Dispatchers.Main) { onProgress(i + 1, renderer.pageCount) }
                    val bitmap = renderer.openPage(i).use { page ->
                        // Page sizes are in points (1/72 inch); aim for about 200 dpi.
                        val scale = min(200f / 72f, MAX_SIDE.toFloat() / max(page.width, page.height))
                        val bmp = Bitmap.createBitmap(
                            (page.width * scale).toInt().coerceAtLeast(1),
                            (page.height * scale).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888,
                        )
                        bmp.eraseColor(Color.WHITE) // pages render onto a transparent bitmap
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                    try {
                        pages += recognize(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }
        val text = pages.filter { it.isNotBlank() }.joinToString("\n")
        if (text.isBlank()) throw IOException("No text was found in this PDF")
        return text
    }

    /** Reads a photo or scanned image (JPEG, PNG, WebP, HEIC...), honouring its rotation. */
    suspend fun imageToText(bytes: ByteArray): String = withContext(Dispatchers.Default) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) throw IOException("This image format can't be read")
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw IOException("This image can't be read")

        // Phone cameras save photos sideways and record how to turn them in EXIF.
        val rotation = runCatching {
            when (ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
                else -> 0
            }
        }.getOrDefault(0)
        val bitmap = if (rotation == 0) decoded else Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height,
            Matrix().apply { postRotate(rotation.toFloat()) }, true,
        ).also { decoded.recycle() }

        try {
            recognize(bitmap).ifBlank { throw IOException("No text was found in this image") }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun recognize(bitmap: Bitmap): String {
        val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        return joinOcrBlocks(result.textBlocks.map { block -> block.lines.map { it.text } })
    }
}

/**
 * Turns recognised text blocks (each a list of lines) into paragraphs: the lines of a block
 * are joined into one paragraph, words hyphenated across lines are rejoined, and blocks that
 * are only a page number are dropped.
 */
internal fun joinOcrBlocks(blocks: List<List<String>>): String = blocks.mapNotNull { lines ->
    val paragraph = StringBuilder()
    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val last = paragraph.lastOrNull()
        when {
            paragraph.isEmpty() -> {}
            // "narra-" + "tion" -> "narration", but keep "well-" + "Known" as written.
            last == '-' && paragraph.length > 1 && paragraph[paragraph.length - 2].isLetter() &&
                line.first().isLowerCase() -> paragraph.setLength(paragraph.length - 1)
            else -> paragraph.append(' ')
        }
        paragraph.append(line)
    }
    paragraph.toString().takeUnless { it.isBlank() || PAGE_NUMBER.matches(it) }
}.joinToString("\n")

private val PAGE_NUMBER = Regex("""(?i)^(page\s*)?[-–—\s]*\d{1,3}[-–—\s]*(of\s*\d{1,4})?$""")
