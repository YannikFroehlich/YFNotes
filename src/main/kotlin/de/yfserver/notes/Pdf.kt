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

    /** Draws a rendered background over the whole page (page coordinates). */
    fun draw(c: Canvas, bmp: Bitmap) = c.drawBitmap(bmp, null, RectF(0f, 0f, PAGE_W, PAGE_H), paint)

    private fun <T> open(file: File, use: (PdfRenderer) -> T): T = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use(use) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) { // SecurityException for password-protected files, IllegalStateException, ...
        throw IOException("PDF nicht lesbar: ${e.message}", e)
    }
}
