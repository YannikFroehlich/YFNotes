package de.yfserver.notes

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.ceil

/** What the library shows of a notebook without loading its strokes. */
class NotebookInfo(val id: Long, val name: String, val paper: Paper, val modified: Long, val pages: Int, val thumb: File, val canvas: Boolean)

/**
 * Notebooks on disk: `filesDir/notebooks/<id>/` with `notebook.json` (name, paper, page ids, PDF backgrounds),
 * `page-<pageId>.bin` (PageFile), `thumb.png` (first page) and `pdf/` (imported PDFs). Every write goes through one
 * queue thread, via temp file + rename, so a crash never leaves half a file and saves land in order. Reads that must
 * see pending saves go through the queue too. Callbacks run on the queue thread; callers post to the UI.
 */
class Store(context: Context) {
    private val root = File(context.filesDir, "notebooks").apply { mkdirs() }
    private val exportDir = File(context.cacheDir, "export")
    private val queue = Executors.newSingleThreadExecutor()
    /** UI thread: page version last handed to the queue, per page id; unchanged pages are not written again. */
    private val saved = HashMap<Long, Int>()
    private val ink = Ink() // queue thread only

    fun dir(id: Long) = File(root, id.toString())
    fun pdfFile(id: Long, name: String) = File(dir(id), "pdf/$name")

    fun list(done: (List<NotebookInfo>) -> Unit) = queue.execute {
        val out = root.listFiles()?.mapNotNull { d ->
            val id = d.name.toLongOrNull() ?: return@mapNotNull null
            try {
                val j = JSONObject(File(d, "notebook.json").readText())
                NotebookInfo(id, j.getString("name"), paperOf(j), j.optLong("modified"), j.getJSONArray("pages").length(), File(d, "thumb.png"), j.optBoolean("canvas"))
            } catch (e: Exception) {
                Log.w("Store", "notebook $id unreadable: $e")
                null
            }
        }.orEmpty().sortedByDescending { it.modified }
        done(out)
    }

    fun create(name: String, paper: Paper, canvas: Boolean): Notebook {
        val id = System.currentTimeMillis()
        val nb = Notebook(id, name, paper, mutableListOf(Page(id)), canvas)
        save(nb)
        return nb
    }

    /** Loads on the queue (after pending saves). Errors (out of memory included) give null, nothing is changed. */
    fun load(id: Long, done: (Notebook?) -> Unit) = queue.execute {
        done(try { read(id) } catch (e: Throwable) { Log.w("Store", "load $id failed: $e"); null })
    }

    private fun read(id: Long): Notebook {
        val d = dir(id)
        val j = JSONObject(File(d, "notebook.json").readText())
        val ids = j.getJSONArray("pages")
        val pdf = j.optJSONObject("pdf")
        val pages = MutableList(ids.length()) { i ->
            val pid = ids.getLong(i)
            val f = File(d, "page-$pid.bin")
            Page(pid, if (f.exists()) DataInputStream(BufferedInputStream(f.inputStream())).use { PageFile.read(it) } else ArrayList()).also { p ->
                pdf?.optJSONObject(pid.toString())?.let { ref ->
                    // Only a plain file name inside pdf/: the JSON may come from a restored backup.
                    p.pdf = ref.getString("file").takeIf { SAFE_NAME.matches(it) }
                    p.pdfPage = ref.optInt("page")
                }
            }
        }
        return Notebook(id, j.getString("name"), paperOf(j), pages, j.optBoolean("canvas")).also { it.modified = j.optLong("modified") }
    }

    /** Call after load on the UI thread: everything as loaded counts as saved. */
    fun loaded(nb: Notebook) = nb.pages.forEach { saved[it.id] = it.version }

    /** What a save writes, taken on the UI thread. Strokes are immutable, list copies are enough. */
    private class Snapshot(
        val id: Long, val meta: String, val paper: Paper, val canvas: Boolean,
        val changed: List<Pair<Long, List<Stroke>>>, val keep: Set<String>,
        val first: Page?, val firstStrokes: List<Stroke>, val firstChanged: Boolean,
    )

    private fun snapshot(nb: Notebook, onlyChanged: Boolean): Snapshot {
        val pdf = JSONObject()
        for (p in nb.pages) p.pdf?.let { pdf.put(p.id.toString(), JSONObject().put("file", it).put("page", p.pdfPage)) }
        val meta = JSONObject()
            .put("name", nb.name)
            .put("paper", nb.paper.name)
            .put("canvas", nb.canvas)
            .put("modified", nb.modified)
            .put("pages", JSONArray(nb.pages.map { it.id }))
            .put("pdf", pdf)
            .toString()
        val changed = nb.pages.filter { !onlyChanged || saved[it.id] != it.version }.map { it.id to it.strokes.toList() }
        val first = nb.pages.firstOrNull()
        return Snapshot(nb.id, meta, nb.paper, nb.canvas, changed, nb.pages.map { "page-${it.id}.bin" }.toSet(),
            first, first?.strokes?.toList().orEmpty(), changed.any { it.first == first?.id })
    }

    /** UI thread: snapshots what changed and writes it on the queue. */
    fun save(nb: Notebook) {
        val snap = snapshot(nb, onlyChanged = true)
        nb.pages.forEach { saved[it.id] = it.version }
        queue.execute {
            try { write(snap) } catch (e: Throwable) { Log.e("Store", "save ${nb.id} failed", e) }
        }
    }

    private fun write(s: Snapshot) {
        val d = dir(s.id).apply { mkdirs() }
        for ((pid, strokes) in s.changed) writeAtomic(File(d, "page-$pid.bin")) { f ->
            DataOutputStream(BufferedOutputStream(f.outputStream())).use { PageFile.write(it, strokes) }
        }
        if (s.firstChanged || !File(d, "thumb.png").exists()) writeAtomic(File(d, "thumb.png")) { f ->
            f.outputStream().use { thumbnail(s).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        writeAtomic(File(d, "notebook.json")) { it.writeText(s.meta) }
        d.listFiles { f -> f.name.startsWith("page-") && f.name !in s.keep }?.forEach { it.delete() } // deleted pages
    }

    fun rename(id: Long, name: String, done: () -> Unit) = queue.execute {
        try {
            val f = File(dir(id), "notebook.json")
            val j = JSONObject(f.readText()).put("name", name)
            writeAtomic(f) { it.writeText(j.toString()) }
        } catch (e: Exception) {
            Log.w("Store", "rename $id failed: $e")
        }
        done()
    }

    fun delete(id: Long, done: () -> Unit) = queue.execute {
        dir(id).deleteRecursively()
        done()
    }

    // ---- PDF ----

    /** New notebook with one page per PDF page, the PDF copied into it. done(null, message) on failure. */
    fun importPdf(resolver: ContentResolver, uri: Uri, name: String, done: (Notebook?, String?) -> Unit) = queue.execute {
        val id = System.currentTimeMillis()
        try {
            val file = pdfFile(id, "$id.pdf").apply { parentFile!!.mkdirs() }
            resolver.openInputStream(uri)?.use { copyLimited(it, file, Pdf.MAX_BYTES) } ?: throw IOException("Datei nicht lesbar")
            val n = Pdf.pageCount(file)
            val pages = MutableList(n) { i -> Page(id + i).apply { pdf = file.name; pdfPage = i } }
            val nb = Notebook(id, name, Paper.BLANK, pages)
            write(snapshot(nb, onlyChanged = false))
            done(nb, null)
        } catch (e: Throwable) {
            Log.w("Store", "import failed: $e")
            dir(id).deleteRecursively()
            done(null, e.message ?: e.toString())
        }
    }

    /** Whole notebook as a PDF (A4, strokes as vector paths) in the cache, for sharing. */
    fun exportPdf(nb: Notebook, done: (File?) -> Unit) {
        val pages = nb.pages.map { Triple(it.strokes.toList(), it.pdf, it.pdfPage) }
        val paper = nb.paper
        val canvas = nb.canvas
        val id = nb.id
        val name = nb.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").take(60).ifBlank { "Notizen" }
        queue.execute {
            val doc = PdfDocument()
            try {
                val pw = 595; val ph = 842 // A4 in points
                if (canvas) {
                    val strokes = pages[0].first
                    val a = canvasArea(strokes)
                    val f = minOf(pw / PAGE_W, MAX_PDF_PT / a.width(), MAX_PDF_PT / a.height()) // A4 scale, PDF size limit
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(ceil(a.width() * f).toInt(), ceil(a.height() * f).toInt(), 1).create())
                    drawCanvasArea(page.canvas, f, a, paper, strokes)
                    doc.finishPage(page)
                } else for ((i, p) in pages.withIndex()) {
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, i + 1).create())
                    val c = page.canvas
                    c.scale(pw / PAGE_W, pw / PAGE_W)
                    val (strokes, pdf, pdfPage) = p
                    if (pdf != null) { ink.drawPaper(c, Paper.BLANK); Pdf.draw(c, Pdf.render(pdfFile(id, pdf), pdfPage)) }
                    else ink.drawPaper(c, paper)
                    ink.drawStrokes(c, strokes)
                    doc.finishPage(page)
                }
                exportDir.mkdirs()
                exportDir.listFiles()?.forEach { it.delete() } // only the newest export is kept
                val out = File(exportDir, "$name.pdf")
                out.outputStream().use { doc.writeTo(it) }
                done(out)
            } catch (e: Throwable) {
                Log.e("Store", "export failed", e)
                done(null)
            } finally {
                doc.close()
            }
        }
    }

    // ---- backup ----

    /** All notebooks into one ZIP (entries `<id>/<file>`). done(count) or done(-1) on failure. */
    fun backup(resolver: ContentResolver, uri: Uri, done: (Int) -> Unit) = queue.execute {
        try {
            var count = 0
            resolver.openOutputStream(uri)?.use { raw ->
                ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                    for (d in root.listFiles().orEmpty().filter { it.name.toLongOrNull() != null }) {
                        count++
                        d.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.forEach { f ->
                            zip.putNextEntry(ZipEntry(f.relativeTo(root).invariantSeparatorsPath))
                            f.inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            } ?: throw IOException("Ziel nicht schreibbar")
            done(count)
        } catch (e: Throwable) {
            Log.e("Store", "backup failed", e)
            done(-1)
        }
    }

    /**
     * Restores a backup ZIP. Untrusted: only entry names of the backup's own shape, a size cap per file, and every
     * notebook is unpacked into a temp folder first and moved in only if its notebook.json reads. Notebooks whose id
     * already exists are skipped, so a restore never overwrites. done(restored, skipped) or done(-1, 0).
     */
    fun restore(resolver: ContentResolver, uri: Uri, done: (Int, Int) -> Unit) = queue.execute {
        val tmp = File(root.parentFile, "restore-tmp").apply { deleteRecursively(); mkdirs() }
        try {
            resolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    while (true) {
                        val e = zip.nextEntry ?: break
                        if (e.isDirectory || !BACKUP_ENTRY.matches(e.name)) continue
                        val f = File(tmp, e.name).apply { parentFile!!.mkdirs() }
                        copyLimited(zip, f, Pdf.MAX_BYTES)
                    }
                }
            } ?: throw IOException("Datei nicht lesbar")
            var restored = 0; var skipped = 0
            for (d in tmp.listFiles().orEmpty()) {
                val id = d.name.toLongOrNull() ?: continue
                if (dir(id).exists()) { skipped++; continue }
                try { read(id = id, from = d) } catch (e: Throwable) { skipped++; continue }
                if (d.renameTo(dir(id))) restored++ else skipped++
            }
            done(restored, skipped)
        } catch (e: Throwable) {
            Log.e("Store", "restore failed", e)
            done(-1, 0)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Checks that a restored folder reads as a notebook (throws if not). */
    private fun read(id: Long, from: File) {
        val j = JSONObject(File(from, "notebook.json").readText())
        j.getString("name"); j.getJSONArray("pages")
        from.listFiles { f -> f.name.startsWith("page-") }?.forEach { f ->
            DataInputStream(BufferedInputStream(f.inputStream())).use { PageFile.read(it) }
        }
        if (id <= 0) throw IOException("bad id")
    }

    // ---- helpers ----

    private fun copyLimited(input: InputStream, target: File, max: Long) {
        var total = 0L
        target.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > max) throw IOException("Datei größer als ${max / 1024 / 1024} MB")
                out.write(buf, 0, n)
            }
        }
    }

    private fun writeAtomic(target: File, write: (File) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        write(tmp)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("rename to $target failed")
        }
    }

    private fun paperOf(j: JSONObject) = runCatching { Paper.valueOf(j.optString("paper")) }.getOrDefault(Paper.LINED)

    /** Canvas content in area [a] at f output units per page unit, from (0, 0) of [c]. */
    private fun drawCanvasArea(c: Canvas, f: Float, a: RectF, paper: Paper, strokes: List<Stroke>) {
        c.drawColor(Ink.PAPER)
        c.scale(f, f)
        c.translate(-a.left, -a.top)
        ink.drawPattern(c, paper, a.left, a.top, a.right, a.bottom)
        ink.drawStrokes(c, strokes)
    }

    private fun thumbnail(s: Snapshot): Bitmap {
        val w = 300
        val bmp = Bitmap.createBitmap(w, (w * PAGE_H / PAGE_W).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (s.canvas) { // the whole content, centered
            val a = canvasArea(s.firstStrokes)
            val f = minOf(w / a.width(), bmp.height / a.height())
            c.drawColor(Ink.PAPER)
            c.translate((w - a.width() * f) / 2, (bmp.height - a.height() * f) / 2)
            drawCanvasArea(c, f, a, s.paper, s.firstStrokes)
            return bmp
        }
        c.scale(w / PAGE_W, w / PAGE_W)
        val pdf = s.first?.pdf
        if (pdf != null) {
            ink.drawPaper(c, Paper.BLANK)
            runCatching { Pdf.draw(c, Pdf.render(pdfFile(s.id, pdf), s.first.pdfPage, 600)) }
        } else ink.drawPaper(c, s.paper)
        ink.drawStrokes(c, s.firstStrokes)
        return bmp
    }

    private companion object {
        const val MAX_PDF_PT = 14400f // largest PDF page side
        val SAFE_NAME = Regex("[0-9]{1,20}\\.pdf")
        val BACKUP_ENTRY = Regex("[0-9]{1,20}/(notebook\\.json|thumb\\.png|page-[0-9]{1,20}\\.bin|pdf/[0-9]{1,20}\\.pdf)")
    }
}
