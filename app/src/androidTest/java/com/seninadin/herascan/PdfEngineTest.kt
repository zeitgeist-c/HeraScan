package com.seninadin.herascan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.seninadin.herascan.pdf.PdfEngine
import com.seninadin.herascan.pdf.PdfExportOptions
import com.seninadin.herascan.pdf.PdfQuality
import com.seninadin.herascan.pdf.PdfTextLine
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class PdfEngineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun qualityAndSearchKeepOriginalAndExistingText() = runBlocking {
        val source = File.createTempFile("pdf-source-", ".pdf", context.cacheDir)
        val output = File.createTempFile("pdf-output-", ".pdf", context.cacheDir)
        try {
            val engine = PdfEngine(context)
            createFixture(source)
            val original = source.readBytes()
            var ocrCalls = 0
            val result = engine.export(source, output, PdfExportOptions(true, PdfQuality.SMALL), recognize = { bitmap ->
                ocrCalls++
                listOf(PdfTextLine("İstanbul şığ", 40f, 60f, bitmap.width / 2f, 100f))
            })

            val imageDetails = PDDocument.load(source).use { document ->
                val resources = document.getPage(0).resources
                resources.xObjectNames.joinToString { name ->
                    val image = resources.getXObject(name) as PDImageXObject
                    "${image.colorSpace.javaClass.simpleName}, ${image.width}x${image.height}, ${image.cosObject}"
                }
            }
            assertTrue("Original ${source.length()} bytes, output ${output.length()} bytes, first page $imageDetails", result.qualityApplied)
            assertTrue(result.failedPages.isEmpty())
            assertFalse(result.protectedDocument)
            assertEquals(1, ocrCalls)
            assertEquals(2, engine.inspect(output))
            assertTrue(engine.page(output, 0).text.contains("İstanbul şığ"))
            assertTrue(engine.page(output, 1).text.contains("Existing text"))
            assertTrue(output.length() < source.length())
            assertArrayEquals(original, source.readBytes())
            if (InstrumentationRegistry.getArguments().getString("retainPdfEvidence") == "true") {
                output.copyTo(File(context.cacheDir, "herascan-test-searchable.pdf"), overwrite = true)
            }
        } finally {
            source.delete()
            output.delete()
        }
        Unit
    }

    @Test
    fun sourcePageBitmapRemainsValidDuringCallbackAndIsRecycledAfterwards() = runBlocking {
        val source = File.createTempFile("pdf-pages-", ".pdf", context.cacheDir)
        try {
            val engine = PdfEngine(context)
            createFixture(source)
            val seen = mutableListOf<Int>()
            var processed: Bitmap? = null
            engine.visitPages(source, listOf(0, 1)) { index, result ->
                val page = result.getOrThrow()
                seen.add(index)
                if (index == 0) {
                    processed = checkNotNull(page.bitmap)
                    assertFalse(checkNotNull(processed).isRecycled)
                } else {
                    assertTrue(page.text.contains("Existing text"))
                    assertEquals(null, page.bitmap)
                }
            }
            assertEquals(listOf(0, 1), seen)
            assertTrue(checkNotNull(processed).isRecycled)
        } finally {
            source.delete()
        }
        Unit
    }

    @Test
    fun fiftyPageProfileReportsProgressAndCancellationLeavesNoOutput() = runBlocking {
        val source = File.createTempFile("pdf-many-", ".pdf", context.cacheDir)
        val output = File.createTempFile("pdf-cancel-", ".pdf", context.cacheDir)
        try {
            val engine = PdfEngine(context)
            PDDocument().use { document ->
                repeat(50) { document.addPage(PDPage(PDRectangle.A4)) }
                document.save(source)
            }
            val original = source.readBytes()
            val steps = mutableListOf<Int>()
            val result = runCatching {
                engine.export(
                    source, output, PdfExportOptions(quality = PdfQuality.BALANCED),
                    recognize = { error("Quality-only export must not run OCR") }
                ) { current, total ->
                    assertEquals(50, total)
                    steps.add(current)
                    if (current == 15) throw kotlinx.coroutines.CancellationException("Test cancellation")
                }
            }
            assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals((1..15).toList(), steps)
            assertFalse(output.exists())
            assertArrayEquals(original, source.readBytes())
        } finally {
            source.delete()
            output.delete()
        }
        Unit
    }

    @Test
    fun qualityProfilesReduceSizeAndKeepSmallInvoiceTextReadable() = runBlocking {
        val source = File.createTempFile("invoice-", ".pdf", context.cacheDir)
        val output = File.createTempFile("profile-", ".pdf", context.cacheDir)
        val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val reference = "TOTAL 48273"
        try {
            val engine = PdfEngine(context)
            createInvoiceFixture(source, reference)
            val sizes = mutableListOf<Long>()
            for (quality in listOf(PdfQuality.SMALL, PdfQuality.BALANCED, PdfQuality.HIGH)) {
                val result = engine.export(source, output, PdfExportOptions(quality = quality), recognize = {
                    error("Compression must not run OCR")
                })
                assertTrue(result.qualityApplied)
                sizes.add(output.length())
                engine.visitPages(output, listOf(0)) { _, page ->
                    val bitmap = checkNotNull(page.getOrThrow().bitmap)
                    val text = withTimeout(20_000) { reader.process(InputImage.fromBitmap(bitmap, 0)).await().text }
                    assertTrue("$quality lost the invoice reference: $text", text.contains(reference))
                }
            }
            assertTrue("Profile sizes: $sizes, original ${source.length()}", sizes == sizes.sorted() && sizes.last() < source.length())
            android.util.Log.i("HeraScanPdfTest", "Invoice sizes: original=${source.length()}, small/balanced/high=$sizes")
        } finally {
            reader.close()
            source.delete()
            output.delete()
        }
        Unit
    }

    private fun createInvoiceFixture(file: File, reference: String) {
        val imageWidth = 1550
        val imageHeight = 2200
        val pattern = Random(13)
        val pixels = IntArray(imageWidth * imageHeight) { index ->
            val x = index % imageWidth
            val y = index / imageWidth
            if (x in 60..1200 && y in 480..1750) {
                Color.rgb(pattern.nextInt(256), pattern.nextInt(256), pattern.nextInt(256))
            } else Color.WHITE
        }
        val bitmap = Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, imageWidth, 0, 0, imageWidth, imageHeight)
        bitmap.setHasAlpha(false)
        try {
            Canvas(bitmap).drawText(reference, 60f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 32f
                color = Color.BLACK
            })
            PDDocument().use { document ->
                val page = PDPage(PDRectangle.A4)
                document.addPage(page)
                PDPageContentStream(document, page).use {
                    it.drawImage(JPEGFactory.createFromImage(document, bitmap, 1f), 0f, 0f, page.mediaBox.width, page.mediaBox.height)
                }
                document.save(file)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun createFixture(file: File) {
        PDDocument().use { document ->
            val imagePage = PDPage(PDRectangle.A4)
            document.addPage(imagePage)
            val pixels = IntArray(1500 * 1800) {
                Color.rgb(Random.nextInt(256), Random.nextInt(256), Random.nextInt(256))
            }
            val bitmap = Bitmap.createBitmap(pixels, 1500, 1800, Bitmap.Config.ARGB_8888)
            bitmap.setHasAlpha(false)
            try {
                PDPageContentStream(document, imagePage).use { stream ->
                    stream.drawImage(
                        JPEGFactory.createFromImage(document, bitmap, 1f),
                        0f, 0f, imagePage.mediaBox.width, imagePage.mediaBox.height
                    )
                }
            } finally {
                bitmap.recycle()
            }

            val textPage = PDPage(PDRectangle.A4)
            document.addPage(textPage)
            PDPageContentStream(document, textPage).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 16f)
                stream.newLineAtOffset(30f, 700f)
                stream.showText("Existing text")
                stream.endText()
            }
            document.save(file)
        }
    }
}
