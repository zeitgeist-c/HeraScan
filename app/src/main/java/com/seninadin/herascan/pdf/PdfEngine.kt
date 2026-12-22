package com.seninadin.herascan.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

data class PdfSourcePage(val text: String, val bitmap: Bitmap?)

/** Text geometry in pixels, measured from the top left of the rendered page. */
data class PdfTextLine(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

enum class PdfQuality(internal val maxImageSide: Int, internal val jpegQuality: Float) {
    ORIGINAL(0, 1f),
    SMALL(1250, 0.65f),
    BALANCED(1900, 0.80f),
    HIGH(2600, 0.90f)
}

data class PdfExportOptions(val searchable: Boolean = false, val quality: PdfQuality = PdfQuality.ORIGINAL)

data class PdfExportResult(
    val failedPages: List<Int>,
    val qualityApplied: Boolean,
    val protectedDocument: Boolean = false
)

class PdfEngine(context: Context) {
    private val app = context.applicationContext

    init {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(app)
    }

    suspend fun inspect(file: File): Int = withContext(Dispatchers.IO) {
        openRenderer(file).use { renderer ->
            val count = renderer.pageCount
            require(count in 1..MAX_PAGES) { "Unsupported PDF page count" }
            renderer.openPage(0).use { require(it.width > 0 && it.height > 0) }
            count
        }
    }

    /** Merges [first] followed by [second] into [destination] and returns the verified total page count. */
    suspend fun mergePdfs(first: File, second: File, destination: File): Int = withContext(Dispatchers.IO) {
        require(first.canonicalFile != destination.canonicalFile && second.canonicalFile != destination.canonicalFile) {
            "Merge destination must differ from sources"
        }
        try {
            val merger = PDFMergerUtility().apply {
                destinationFileName = destination.absolutePath
                addSource(first)
                addSource(second)
            }
            val scratch = MemoryUsageSetting.setupMixed(8L * 1024 * 1024, 512L * 1024 * 1024).setTempDir(app.cacheDir)
            merger.mergeDocuments(scratch)
            inspect(destination)
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    suspend fun thumbnail(file: File, maxDimension: Int = 256): Bitmap = withContext(Dispatchers.IO) {
        openRenderer(file).use { render(it, 0, maxDimension.coerceIn(64, 768)) }
    }

    suspend fun page(file: File, index: Int): PdfSourcePage = withContext(Dispatchers.IO) {
        openDocument(file).use { document ->
            val text = extractPageText(document, index)
            PdfSourcePage(
                text,
                if (text.isBlank()) openRenderer(file).use { render(it, index, OCR_DIMENSION) } else null
            )
        }
    }

    /** Each bitmap belongs to the visitor and is recycled when its callback returns. */
    suspend fun visitPages(
        file: File,
        indexes: List<Int>,
        onPage: suspend (Int, Result<PdfSourcePage>) -> Unit
    ) = withContext(Dispatchers.IO) {
        openDocument(file).use { document ->
            openRenderer(file).use { renderer ->
                for (index in indexes) {
                    ensureActive()
                    val result = try {
                        val text = extractPageText(document, index)
                        Result.success(
                            PdfSourcePage(text, if (text.isBlank()) render(renderer, index, OCR_DIMENSION) else null)
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    try {
                        onPage(index, result)
                    } finally {
                        result.getOrNull()?.bitmap?.recycle()
                    }
                }
            }
        }
    }

    /** Destination is a temporary file owned by the caller and must differ from the source. */
    suspend fun export(
        source: File,
        destination: File,
        options: PdfExportOptions,
        recognize: suspend (Bitmap) -> List<PdfTextLine>,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): PdfExportResult = withContext(Dispatchers.IO) {
        require(source.canonicalFile != destination.canonicalFile)
        try {
            openDocument(source).use { original ->
                val pages = original.numberOfPages
                val protected = original.signatureDictionaries.isNotEmpty() ||
                    original.documentCatalog.acroForm != null || original.isEncrypted
                if (protected || options == PdfExportOptions()) {
                    copyFile(source, destination)
                    onProgress(pages, pages)
                    return@withContext PdfExportResult(emptyList(), false, protected)
                }

                var qualityApplied = false
                val optimized = if (options.quality != PdfQuality.ORIGINAL) newScratchFile() else null
                val steps = pages * if (optimized != null && options.searchable) 2 else 1
                try {
                    if (optimized != null) {
                        val images = IdentityHashMap<COSStream, PDImageXObject?>()
                        var imagesChanged = false
                        original.pages.forEachIndexed { index, page ->
                            ensureActive()
                            if (optimizeImages(original, page, options.quality, images)) imagesChanged = true
                            onProgress(index + 1, steps)
                        }
                        if (imagesChanged) {
                            original.save(optimized)
                            qualityApplied = optimized.length() < source.length()
                        }
                    }
                    val selected = if (qualityApplied) checkNotNull(optimized) else source
                    val failed = if (options.searchable) {
                        val completed = if (optimized != null) pages else 0
                        addTextLayer(source, selected, destination, recognize) { current, _ ->
                            onProgress(completed + current, steps)
                        }
                    } else {
                        copyFile(selected, destination)
                        onProgress(pages, pages)
                        emptyList()
                    }
                    check(inspect(destination) == pages) { "PDF export changed the page count" }
                    PdfExportResult(failed, qualityApplied)
                } finally {
                    optimized?.delete()
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private suspend fun addTextLayer(
        source: File,
        selected: File,
        destination: File,
        recognize: suspend (Bitmap) -> List<PdfTextLine>,
        onProgress: (Int, Int) -> Unit
    ): List<Int> = withContext(Dispatchers.IO) {
        val failed = mutableListOf<Int>()
        var added = false
        openDocument(selected).use { document ->
            val font by lazy {
                app.assets.open(LIBERATION_SANS).use { PDType0Font.load(document, it) }
            }
            openRenderer(source).use { renderer ->
                for (index in 0 until document.numberOfPages) {
                    ensureActive()
                    if (extractPageText(document, index).isBlank()) {
                        val bitmap = render(renderer, index, OCR_DIMENSION)
                        try {
                            val lines = try {
                                recognize(bitmap)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (lines.isEmpty()) {
                                failed.add(index)
                            } else {
                                val amount = appendText(document, document.getPage(index), font, lines, bitmap)
                                if (amount != lines.size) failed.add(index)
                                if (amount > 0) added = true
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    onProgress(index + 1, document.numberOfPages)
                }
            }
            ensureActive()
            if (added) document.save(destination) else copyFile(selected, destination)
        }
        failed
    }

    private fun appendText(
        document: PDDocument,
        page: PDPage,
        font: PDType0Font,
        lines: List<PdfTextLine>,
        bitmap: Bitmap
    ): Int {
        val crop = page.cropBox
        val rotation = ((page.rotation % 360) + 360) % 360
        if (rotation % 90 != 0) return 0
        val turns = rotation / 90
        val angle = turns * PI / 2
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        val swapped = turns % 2 == 1
        val scaleX = (if (swapped) crop.height else crop.width) / bitmap.width
        val scaleY = (if (swapped) crop.width else crop.height) / bitmap.height
        var written = 0
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            for (line in lines) {
                val text = line.text.trim()
                if (text.isEmpty() || !line.left.isFinite() || !line.top.isFinite() ||
                    !line.right.isFinite() || !line.bottom.isFinite()) continue
                val left = line.left.coerceIn(0f, bitmap.width.toFloat())
                val top = line.top.coerceIn(0f, bitmap.height.toFloat())
                val right = line.right.coerceIn(left, bitmap.width.toFloat())
                val bottom = line.bottom.coerceIn(top, bitmap.height.toFloat())
                if (left == right || top == bottom) continue
                val width = try {
                    font.getStringWidth(text) / 1000f
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (width <= 0f) continue
                val fontSize = (bottom - top) * scaleY
                val x = left / bitmap.width
                val y = (top + 0.83f * (bottom - top)) / bitmap.height
                val (pageX, pageY) = when (turns) {
                    1 -> y to x
                    2 -> 1f - x to y
                    3 -> 1f - y to 1f - x
                    else -> x to 1f - y
                }
                stream.beginText()
                stream.setRenderingMode(RenderingMode.NEITHER)
                stream.setFont(font, fontSize)
                stream.setHorizontalScaling(100f * (right - left) * scaleX / (width * fontSize))
                stream.setTextMatrix(Matrix(c, s, -s, c, crop.lowerLeftX + pageX * crop.width, crop.lowerLeftY + pageY * crop.height))
                stream.showText(text)
                stream.endText()
                written++
            }
        }
        return written
    }

    private fun optimizeImages(
        document: PDDocument,
        page: PDPage,
        quality: PdfQuality,
        processed: MutableMap<COSStream, PDImageXObject?>
    ): Boolean {
        val resources = page.resources ?: return false
        var changed = false
        for (name in resources.xObjectNames.toList()) {
            val image = resources.getXObject(name) as? PDImageXObject ?: continue
            val stream = image.cosObject
            if (processed.containsKey(stream)) {
                val replacement = processed[stream]
                if (replacement != null) {
                    resources.put(name, replacement)
                    changed = true
                }
                continue
            }
            processed[stream] = null
            if (stream.getDictionaryObject(COSName.FILTER) != COSName.DCT_DECODE ||
                stream.containsKey(COSName.MASK) || stream.containsKey(COSName.SMASK) ||
                stream.containsKey(COSName.DECODE) || image.isStencil ||
                (image.colorSpace !is PDDeviceRGB && image.colorSpace !is PDDeviceGray) ||
                image.width.toLong() * image.height > MAX_DECODE_PIXELS) continue
            val bitmap = image.image ?: continue
            val resized = try {
                val factor = (quality.maxImageSide.toFloat() / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)
                if (factor < 1f) {
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * factor).roundToInt().coerceAtLeast(1),
                        (bitmap.height * factor).roundToInt().coerceAtLeast(1),
                        true
                    )
                } else bitmap
            } catch (error: Exception) {
                bitmap.recycle()
                throw error
            }
            try {
                val replacement = JPEGFactory.createFromImage(document, resized, quality.jpegQuality)
                if (replacement.cosObject.getInt(COSName.LENGTH) < stream.getInt(COSName.LENGTH)) {
                    resources.put(name, replacement)
                    processed[stream] = replacement
                    processed[replacement.cosObject] = null
                    changed = true
                }
            } finally {
                if (resized !== bitmap) resized.recycle()
                bitmap.recycle()
            }
        }
        return changed
    }

    private fun extractPageText(document: PDDocument, index: Int): String {
        require(index in 0 until document.numberOfPages)
        val text = PDFTextStripper().apply {
            startPage = index + 1
            endPage = index + 1
            sortByPosition = true
        }.getText(document).trim()
        return if (text.any(Char::isLetterOrDigit)) text else ""
    }

    private fun openDocument(file: File): PDDocument {
        require(file.length() in 1..MAX_SOURCE_BYTES) { "Unsupported PDF size" }
        val scratch = MemoryUsageSetting.setupMixed(8L * 1024 * 1024, 512L * 1024 * 1024).setTempDir(app.cacheDir)
        val document = PDDocument.load(file, scratch)
        if (document.numberOfPages in 1..MAX_PAGES) return document
        document.close()
        throw IOException("Unsupported PDF page count")
    }

    private fun openRenderer(file: File): PdfRenderer {
        require(file.length() in 1..MAX_SOURCE_BYTES) { "Unsupported PDF size" }
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            PdfRenderer(descriptor)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
    }

    private fun render(renderer: PdfRenderer, index: Int, maxDimension: Int): Bitmap {
        return renderer.openPage(index).use { page ->
            val scale = (maxDimension.toFloat() / maxOf(page.width, page.height)).coerceAtMost(3f)
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).roundToInt().coerceAtLeast(1),
                (page.height * scale).roundToInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch (error: Exception) {
                bitmap.recycle()
                throw error
            }
        }
    }

    private fun newScratchFile(): File = File.createTempFile("pdf-quality-", ".pdf", app.cacheDir)

    private suspend fun copyFile(source: File, destination: File) = withContext(Dispatchers.IO) {
        source.inputStream().buffered().use { input ->
            destination.outputStream().buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    output.write(buffer, 0, size)
                }
            }
        }
    }

    companion object {
        const val MAX_SOURCE_BYTES = 1024L * 1024 * 1024
        const val MAX_PAGES = 1000
        private const val MAX_DECODE_PIXELS = 16L * 1024 * 1024
        private const val OCR_DIMENSION = 2200
        private const val LIBERATION_SANS = "com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf"
    }
}
