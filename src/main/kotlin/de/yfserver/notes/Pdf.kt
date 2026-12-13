package de.yfserver.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/**
 * PDF pages as page backgrounds, through the platform's PdfRenderer. A PDF page is fitted into the A4 page area
 * (centered, letterboxed if its shape differs), so the page coordinates stay the same for every page.
 * Imported PDFs are untrusted: page count and page sizes are checked, errors become IOExceptions.
 * PdfRenderer is not thread-safe; every call opens its own renderer.
 */
object Pdf {
    const val MAX_PAGES = 500
    const val MAX_BYTES = 100L * 1024 * 1024
    /** Bitmap width for one page background, 2 px per page unit: sharp up to about double zoom. */
    const val RENDER_W = 1680
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun pageCount(file: File): Int = open(file) { it.pageCount }.also {
        if (it <= 0 || it > MAX_PAGES) throw IOException("PDF hat $it Seiten (höchstens $MAX_PAGES)")
    }

    /** Page [index] rendered into a page-shaped bitmap [w] px wide (white, PDF centered). */
    fun render(file: File, index: Int, w: Int = RENDER_W): Bitmap = open(file) { r ->
        if (index !in 0 until r.pageCount) throw IOException("PDF-Seite $index fehlt")
        r.openPage(index).use { page ->
            val h = (w * PAGE_H / PAGE_W).toInt()
            if (page.width <= 0 || page.height <= 0) throw IOException("PDF-Seite ohne Größe")
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val s = minOf(w.toFloat() / page.width, h.toFloat() / page.height)
            val m = Matrix().apply {
                setScale(s, s)
                postTranslate((w - page.width * s) / 2, (h - page.height * s) / 2)
            }
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    /**
     * The part [area] (page units) of page [index], [f] px per page unit: the sharp detail when zoomed in past what
     * [RENDER_W] covers. Same placement as [render] (PDF page fitted and centered in the A4 area).
     */
    fun renderArea(file: File, index: Int, area: RectF, f: Float): Bitmap = open(file) { r ->
        if (index !in 0 until r.pageCount) throw IOException("PDF-Seite $index fehlt")
        r.openPage(index).use { page ->
            if (page.width <= 0 || page.height <= 0) throw IOException("PDF-Seite ohne Größe")
            val bmp = Bitmap.createBitmap(maxOf(1, (area.width() * f).toInt()), maxOf(1, (area.height() * f).toInt()), Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val s = minOf(PAGE_W / page.width, PAGE_H / page.height) // PDF points to page units
            val m = Matrix().apply {
                setScale(s, s)
                postTranslate((PAGE_W - page.width * s) / 2 - area.left, (PAGE_H - page.height * s) / 2 - area.top)
                postScale(f, f)
            }
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    private val pageRect = RectF(0f, 0f, PAGE_W, PAGE_H)

    /** Draws a rendered background over the whole page (page coordinates). */
    fun draw(c: Canvas, bmp: Bitmap) = c.drawBitmap(bmp, null, pageRect, paint)

    // Keep one PdfRenderer open per worker thread (pdfPool / thumbPool are single-threaded) so scrolling through
    // multi-page PDFs does not re-open and re-parse the PDF xref table on every page.
    private class CachedRenderer(val path: String, val mtime: Long, val fd: ParcelFileDescriptor, val renderer: PdfRenderer) {
        fun closeQuietly() {
            runCatching { renderer.close() }
            runCatching { fd.close() }
        }
    }
    private val threadRenderer = ThreadLocal<CachedRenderer?>()

    private fun <T> open(file: File, use: (PdfRenderer) -> T): T = try {
        val path = file.absolutePath
        val mtime = file.lastModified()
        var cached = threadRenderer.get()
        if (cached == null || cached.path != path || cached.mtime != mtime) {
            cached?.closeQuietly()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(fd) } catch (e: Throwable) { runCatching { fd.close() }; throw e }
            cached = CachedRenderer(path, mtime, fd, renderer)
            threadRenderer.set(cached)
        }
        use(cached.renderer)
    } catch (e: IOException) {
        threadRenderer.get()?.closeQuietly()
        threadRenderer.remove()
        throw e
    } catch (e: Exception) { // SecurityException for password-protected files, IllegalStateException, ...
        threadRenderer.get()?.closeQuietly()
        threadRenderer.remove()
        throw IOException("PDF nicht lesbar: ${e.message}", e)
    }
}
