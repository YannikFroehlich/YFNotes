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
class NotebookInfo(
    val id: Long, val name: String, val paper: Paper, val modified: Long, val pages: Int, val thumb: File, val canvas: Boolean,
    val folder: String = "", val tags: List<String> = emptyList(), val pinned: Boolean = false,
)

/**
 * Notebooks on disk: `filesDir/notebooks/<id>/` with `notebook.json` (name, paper, page ids, PDF backgrounds),
 * `page-<pageId>.bin` (PageFile), `thumb.png` (first page) and `pdf/` (imported PDFs). Every write goes through one
 * queue thread, via temp file + rename, so a crash never leaves half a file and saves land in order. Reads that must
 * see pending saves go through the queue too. Callbacks run on the queue thread; callers post to the UI.
 */
class Store(context: Context) {
    private val root = File(context.filesDir, "notebooks").apply { mkdirs() }
    /** Deleted notebooks: `trash/<id>/` (the whole folder plus a `deleted` file with the time), kept [TRASH_DAYS]. */
    private val trash = File(context.filesDir, "trash")
    private val exportDir = File(context.cacheDir, "export")
    private val queue = Executors.newSingleThreadExecutor()
    /** UI thread: page version last handed to the queue, per page id; unchanged pages are not written again. */
    private val saved = HashMap<Long, Int>()
    private val ink = Ink() // queue thread only

    fun dir(id: Long) = File(root, id.toString())
    fun pdfFile(id: Long, name: String) = File(dir(id), "pdf/$name")
    fun imgFile(id: Long, name: String) = File(dir(id), "img/$name")

    /** Picture decoded at most [max] px wide (queue thread: thumbnails, PDF export). */
    private fun loadImage(id: Long, name: String, max: Int): Bitmap? = runCatching {
        val f = imgFile(id, name)
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (o.outWidth / (s * 2) >= max) s *= 2
        android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
    }.getOrNull()

    /**
     * Copies a picture into the notebook's img/ folder as JPEG, at most 2048 px on its long side (the platform
     * decoder also applies the EXIF rotation). The file is untrusted: decoding errors become done(null, 0, 0, message).
     */
    fun importImage(resolver: ContentResolver, uri: Uri, id: Long, done: (String?, Int, Int, String?) -> Unit) = queue.execute {
        try {
            val bmp = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(resolver, uri)) { d, info, _ ->
                val w = info.size.width; val h = info.size.height
                if (w <= 0 || h <= 0) throw IOException("Bild ohne Größe")
                val f = minOf(1f, 2048f / maxOf(w, h))
                d.setTargetSize(maxOf(1, (w * f).toInt()), maxOf(1, (h * f).toInt()))
                d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val name = "${System.currentTimeMillis()}.jpg"
            val file = imgFile(id, name).apply { parentFile!!.mkdirs() }
            writeAtomic(file) { f -> f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
            done(name, bmp.width, bmp.height, null)
        } catch (e: Throwable) {
            Log.w("Store", "image import failed: $e")
            done(null, 0, 0, e.message ?: e.toString())
        }
    }

    fun list(done: (List<NotebookInfo>) -> Unit) = queue.execute {
        val out = root.listFiles()?.mapNotNull { d ->
            val id = d.name.toLongOrNull() ?: return@mapNotNull null
            try {
                val j = JSONObject(File(d, "notebook.json").readText())
                NotebookInfo(id, j.getString("name"), paperOf(j), j.optLong("modified"), j.getJSONArray("pages").length(), File(d, "thumb.png"), j.optBoolean("canvas"),
                    folderOf(j), tagsOf(j), j.optBoolean("pinned"))
            } catch (e: Exception) {
                Log.w("Store", "notebook $id unreadable: $e")
                null
            }
        }.orEmpty().sortedWith(compareByDescending<NotebookInfo> { it.pinned }.thenByDescending { it.modified })
        done(out)
    }

    fun create(name: String, paper: Paper, canvas: Boolean, folder: String = "", tags: List<String> = emptyList()): Notebook {
        val id = System.currentTimeMillis()
        val nb = Notebook(id, name, paper, mutableListOf(Page(id)), canvas).also { it.folder = folder; it.tags = tags }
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
        val papers = j.optJSONObject("papers")
        val paperColors = j.optJSONObject("paperColors")
        val marks = j.optJSONObject("bookmarks")
        val pages = MutableList(ids.length()) { i ->
            val pid = ids.getLong(i)
            val f = File(d, "page-$pid.bin")
            val data = if (f.exists()) DataInputStream(BufferedInputStream(f.inputStream())).use { PageFile.read(it) } else PageData(ArrayList(), ArrayList())
            Page(pid, data.strokes, data.items).also { p ->
                pdf?.optJSONObject(pid.toString())?.let { ref ->
                    // Only a plain file name inside pdf/: the JSON may come from a restored backup.
                    p.pdf = ref.getString("file").takeIf { SAFE_NAME.matches(it) }
                    p.pdfPage = ref.optInt("page")
                }
                p.paper = papers?.optString(pid.toString())?.let { n -> Paper.entries.firstOrNull { it.name == n } }
                p.paperColor = paperColors?.optString(pid.toString())?.let { n -> PaperColor.entries.firstOrNull { it.name == n } }
                p.bookmark = marks?.optString(pid.toString(), "")?.trim()?.take(MAX_BOOKMARK)?.ifEmpty { null }
            }
        }
        return Notebook(id, j.getString("name"), paperOf(j), pages, j.optBoolean("canvas")).also {
            it.modified = j.optLong("modified"); it.folder = folderOf(j); it.tags = tagsOf(j); it.pinned = j.optBoolean("pinned")
            it.paperColor = PaperColor.entries.firstOrNull { c -> c.name == j.optString("paperColor") } ?: PaperColor.CREAM
        }
    }

    /** Call after load on the UI thread: everything as loaded counts as saved. */
    fun loaded(nb: Notebook) = nb.pages.forEach { saved[it.id] = it.version }

    /** What a save writes, taken on the UI thread. Strokes are immutable, list copies are enough. */
    private class Snapshot(
        val id: Long, val meta: String, val paper: Paper, val paperColor: PaperColor, val canvas: Boolean,
        val changed: List<Triple<Long, List<Stroke>, List<Item>>>, val keep: Set<String>,
        val first: Page?, val firstStrokes: List<Stroke>, val firstItems: List<Item>, val firstChanged: Boolean,
    )

    private fun snapshot(nb: Notebook, onlyChanged: Boolean): Snapshot {
        val pdf = JSONObject()
        for (p in nb.pages) p.pdf?.let { pdf.put(p.id.toString(), JSONObject().put("file", it).put("page", p.pdfPage)) }
        val papers = JSONObject().also { j -> for (p in nb.pages) p.paper?.let { j.put(p.id.toString(), it.name) } }
        val paperColors = JSONObject().also { j -> for (p in nb.pages) p.paperColor?.let { j.put(p.id.toString(), it.name) } }
        val marks = JSONObject().also { j -> for (p in nb.pages) p.bookmark?.let { j.put(p.id.toString(), it) } }
        val meta = JSONObject()
            .put("name", nb.name)
            .put("paper", nb.paper.name)
            .put("paperColor", nb.paperColor.name)
            .put("canvas", nb.canvas)
            .put("modified", nb.modified)
            .put("folder", nb.folder)
            .put("tags", JSONArray(nb.tags))
            .put("pinned", nb.pinned)
            .put("pages", JSONArray(nb.pages.map { it.id }))
            .put("pdf", pdf)
            .put("papers", papers)
            .put("paperColors", paperColors)
            .put("bookmarks", marks)
            .toString()
        val changed = nb.pages.filter { !onlyChanged || saved[it.id] != it.version }.map { Triple(it.id, it.strokes.toList(), it.items.toList()) }
        val first = nb.pages.firstOrNull()
        return Snapshot(nb.id, meta, first?.let { nb.paperOf(it) } ?: nb.paper, first?.let { nb.paperColorOf(it) } ?: nb.paperColor, nb.canvas, changed, nb.pages.map { "page-${it.id}.bin" }.toSet(),
            first, first?.strokes?.toList().orEmpty(), first?.items?.toList().orEmpty(), changed.any { it.first == first?.id })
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
        for ((pid, strokes, items) in s.changed) writeAtomic(File(d, "page-$pid.bin")) { f ->
            DataOutputStream(BufferedOutputStream(f.outputStream())).use { PageFile.write(it, strokes, items) }
        }
        ink.images = { loadImage(s.id, it, 600) }
        if (s.firstChanged || !File(d, "thumb.png").exists()) writeAtomic(File(d, "thumb.png")) { f ->
            f.outputStream().use { thumbnail(s).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        writeAtomic(File(d, "notebook.json")) { it.writeText(s.meta) }
        d.listFiles { f -> f.name.startsWith("page-") && f.name !in s.keep }?.forEach { it.delete() } // deleted pages
    }

    fun rename(id: Long, name: String, done: () -> Unit) = editMeta(id, done) { it.put("name", name) }
    fun setFolder(id: Long, folder: String, done: () -> Unit) = editMeta(id, done) { it.put("folder", cleanLabel(folder)) }
    fun setTags(id: Long, tags: List<String>, done: () -> Unit) = editMeta(id, done) { it.put("tags", JSONArray(tags.map(::cleanLabel).filter { t -> t.isNotEmpty() }.distinct().take(MAX_TAGS))) }
    fun setPinned(id: Long, pinned: Boolean, done: () -> Unit) = editMeta(id, done) { it.put("pinned", pinned) }

    /** Library-side change of a closed notebook's notebook.json; bumps modified so sync carries it. */
    private fun editMeta(id: Long, done: () -> Unit, change: (JSONObject) -> Unit) = queue.execute {
        try {
            val f = File(dir(id), "notebook.json")
            val j = JSONObject(f.readText()).also(change).put("modified", System.currentTimeMillis())
            writeAtomic(f) { it.writeText(j.toString()) }
        } catch (e: Exception) {
            Log.w("Store", "edit $id failed: $e")
        }
        done()
    }

    /**
     * Copy of a notebook under a new id. keepContent = false: the same pages, papers, PDF backgrounds and bookmarks,
     * but no writing, text or pictures (a weekly planner used again). done(null) on failure.
     */
    fun duplicate(id: Long, name: String, keepContent: Boolean, done: (Long?) -> Unit) = queue.execute {
        val newId = System.currentTimeMillis()
        val to = dir(newId)
        try {
            dir(id).copyRecursively(to)
            if (!keepContent) File(to, "img").deleteRecursively()
            val nb = read(newId)
            nb.name = name
            nb.modified = System.currentTimeMillis()
            nb.pinned = false
            if (!keepContent) nb.pages.forEach { it.strokes.clear(); it.items.clear() }
            write(snapshot(nb, onlyChanged = false))
            done(newId)
        } catch (e: Throwable) {
            Log.w("Store", "duplicate $id failed: $e")
            to.deleteRecursively()
            done(null)
        }
    }

    /** Moves the notebook to the trash (sync sees it as deleted, as before). */
    fun delete(id: Long, done: () -> Unit) = queue.execute {
        val t = File(trash, "$id")
        t.deleteRecursively()
        trash.mkdirs()
        if (dir(id).renameTo(t)) File(t, "deleted").writeText(System.currentTimeMillis().toString())
        else dir(id).deleteRecursively()
        done()
    }

    class Trashed(val id: Long, val name: String, val pages: Int, val deleted: Long)

    /** The trash, newest first; entries older than [TRASH_DAYS] are removed for good on the way. */
    fun trashList(done: (List<Trashed>) -> Unit) = queue.execute {
        val limit = System.currentTimeMillis() - TRASH_DAYS * 24 * 3600 * 1000L
        val out = trash.listFiles().orEmpty().mapNotNull { d ->
            val id = d.name.toLongOrNull() ?: return@mapNotNull null
            val at = runCatching { File(d, "deleted").readText().trim().toLong() }.getOrDefault(0L)
            if (at < limit) { d.deleteRecursively(); return@mapNotNull null }
            val j = runCatching { JSONObject(File(d, "notebook.json").readText()) }.getOrNull() ?: return@mapNotNull null
            Trashed(id, j.optString("name"), j.optJSONArray("pages")?.length() ?: 0, at)
        }.sortedByDescending { it.deleted }
        done(out)
    }

    /** Back from the trash, under a new id if one was taken meanwhile (never overwrites). done(false) on failure. */
    fun untrash(id: Long, done: (Boolean) -> Unit) = queue.execute {
        val t = File(trash, "$id")
        File(t, "deleted").delete()
        val target = if (dir(id).exists()) dir(newId()) else dir(id)
        done(t.exists() && t.renameTo(target))
    }

    /** Removes from the trash for good; null = all. */
    fun purge(id: Long?, done: () -> Unit) = queue.execute {
        if (id == null) trash.deleteRecursively() else File(trash, "$id").deleteRecursively()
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

    /** Copies a PDF into notebook [id] for new pages behind the last one. done(file name, page count, error). */
    fun addPdf(resolver: ContentResolver, uri: Uri, id: Long, done: (String?, Int, String?) -> Unit) = queue.execute {
        var file: File? = null
        try {
            var n = System.currentTimeMillis()
            while (pdfFile(id, "$n.pdf").exists()) n++
            file = pdfFile(id, "$n.pdf").apply { parentFile!!.mkdirs() }
            resolver.openInputStream(uri)?.use { copyLimited(it, file, Pdf.MAX_BYTES) } ?: throw IOException("Datei nicht lesbar")
            done(file.name, Pdf.pageCount(file), null)
        } catch (e: Throwable) {
            Log.w("Store", "add pdf failed: $e")
            file?.delete()
            done(null, 0, e.message ?: e.toString())
        }
    }

    /** Whole notebook as a PDF (A4, strokes as vector paths) in the cache, for sharing. [dark]: on dark paper. */
    fun exportPdf(nb: Notebook, dark: Boolean, done: (File?) -> Unit) {
        val pages = nb.pages.map { Triple(it.strokes.toList(), it.pdf, it.pdfPage) }
        val items = nb.pages.map { it.items.toList() }
        val paper = nb.paper
        val papers = nb.pages.map { nb.paperOf(it) }
        val paperColor = nb.paperColor.shown(dark)
        val paperColors = nb.pages.map { nb.paperColorOf(it).shown(dark) }
        val canvas = nb.canvas
        val id = nb.id
        val name = nb.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").take(60).ifBlank { "Notizen" }
        queue.execute {
            val doc = PdfDocument()
            ink.images = { loadImage(id, it, 2048) }
            try {
                val pw = 595; val ph = 842 // A4 in points
                if (canvas) {
                    val strokes = pages[0].first
                    val a = canvasArea(strokes, items[0])
                    val f = minOf(pw / PAGE_W, MAX_PDF_PT / a.width(), MAX_PDF_PT / a.height()) // A4 scale, PDF size limit
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(ceil(a.width() * f).toInt(), ceil(a.height() * f).toInt(), 1).create())
                    drawCanvasArea(page.canvas, f, a, paper, paperColor, strokes, items[0])
                    doc.finishPage(page)
                } else for ((i, p) in pages.withIndex()) {
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, i + 1).create())
                    val c = page.canvas
                    c.scale(pw / PAGE_W, pw / PAGE_W)
                    val (strokes, pdf, pdfPage) = p
                    val pc = paperColors[i]
                    if (pdf != null) { ink.drawPaper(c, Paper.BLANK); Pdf.draw(c, Pdf.render(pdfFile(id, pdf), pdfPage)) }
                    else ink.drawPaper(c, papers[i], pc)
                    ink.drawContent(c, strokes, items[i], darkPaper = pdf == null && pc.dark)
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

    /** One page (or the endless canvas) rendered as a sharp PNG in the cache, for sharing. */
    fun exportPng(nb: Notebook, pageIndex: Int, dark: Boolean, done: (File?) -> Unit) {
        val page = nb.pages.getOrNull(pageIndex) ?: return done(null)
        val strokes = page.strokes.toList()
        val items = page.items.toList()
        val pdf = page.pdf
        val pdfPage = page.pdfPage
        val paper = nb.paperOf(page)
        val paperColor = nb.paperColorOf(page).shown(dark)
        val canvas = nb.canvas
        val id = nb.id
        val name = nb.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").take(60).ifBlank { "Notizen" }
        queue.execute {
            ink.images = { loadImage(id, it, 2048) }
            try {
                val bmp = if (canvas) {
                    val a = canvasArea(strokes, items)
                    val f = minOf(2f, 4096f / maxOf(a.width(), 1f), 4096f / maxOf(a.height(), 1f))
                    val w = maxOf(1, ceil(a.width() * f).toInt())
                    val h = maxOf(1, ceil(a.height() * f).toInt())
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                        drawCanvasArea(Canvas(b), f, a, paper, paperColor, strokes, items)
                    }
                } else {
                    val scale = 2f
                    val w = (PAGE_W * scale).toInt()
                    val h = (PAGE_H * scale).toInt()
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                        val c = Canvas(b)
                        c.scale(scale, scale)
                        if (pdf != null) { ink.drawPaper(c, Paper.BLANK); Pdf.draw(c, Pdf.render(pdfFile(id, pdf), pdfPage)) }
                        else ink.drawPaper(c, paper, paperColor)
                        ink.drawContent(c, strokes, items, darkPaper = pdf == null && paperColor.dark)
                    }
                }
                exportDir.mkdirs()
                exportDir.listFiles()?.forEach { it.delete() }
                val suffix = if (canvas) "" else "-S${pageIndex + 1}"
                val out = File(exportDir, "$name$suffix.png")
                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
                done(out)
            } catch (e: Throwable) {
                Log.e("Store", "png export failed", e)
                done(null)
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

    // ---- sync ----
    // The server (yfsrv1, nginx, LAN only) holds the same layout as filesDir/notebooks under <base>/notes/<id>/.
    // sync.json remembers each notebook's "modified" at the last sync (the base). Per notebook:
    // only local changed -> upload; only remote changed -> download; both -> the remote one is kept as a copy
    // "(Konflikt)" and the local one uploaded. A deletion on one side is repeated on the other while the other side
    // is unchanged; deleted notebooks go to <base>/trash/ on the server, never away. An empty server while the base
    // knows notebooks counts as a reset server: nothing is deleted locally, everything is uploaded again.
    // Runs on the queue, so it never overlaps a save; the notebook open in the editor (skip) waits for the next sync.

    private val syncState = File(root.parentFile, "sync.json")

    /** done(message or null when nothing happened, error) */
    fun sync(base: String, skip: Long?, done: (String?, Boolean) -> Unit) = queue.execute {
        try {
            val url = base.trimEnd('/')
            val state = if (syncState.exists()) JSONObject(syncState.readText()) else JSONObject()
            val remote = HashMap<Long, Long>() // id -> modified
            for (e in listRemote("$url/notes/")) {
                val id = e.optString("name").toLongOrNull() ?: continue
                if (e.optString("type") != "directory") continue
                val j = runCatching { JSONObject(String(get("$url/notes/$id/notebook.json"), Charsets.UTF_8)) }.getOrNull() ?: continue
                remote[id] = j.optLong("modified")
            }
            val local = HashMap<Long, Long>()
            for (d in root.listFiles().orEmpty()) {
                val id = d.name.toLongOrNull() ?: continue
                val j = runCatching { JSONObject(File(d, "notebook.json").readText()) }.getOrNull() ?: continue
                local[id] = j.optLong("modified")
            }
            val known = state.keys().asSequence().mapNotNull { it.toLongOrNull() }.toSet()
            val reset = remote.isEmpty() && known.isNotEmpty()
            var up = 0; var down = 0; var gone = 0; var copies = 0
            val onServer = if (reset) HashSet() else HashSet(remote.keys) // what the server holds after this run
            for (id in known + local.keys + remote.keys) {
                if (id == skip) continue
                val b = if (state.has("$id")) state.getLong("$id") else null
                val l = local[id]; val r = if (reset) null else remote[id]
                val lChanged = l != b; val rChanged = r != b
                when {
                    l == r -> {}
                    l == null && !rChanged -> { trashRemote(url, id); onServer -= id; gone++ } // deleted here
                    r == null && !lChanged && !reset -> { dir(id).deleteRecursively(); gone++ } // deleted there
                    r == null -> { upload(url, id); onServer += id; up++ }
                    l == null || !lChanged -> { download(url, id, id); down++ }
                    !rChanged -> { upload(url, id); up++ }
                    else -> { // both changed: keep theirs as a copy, then ours wins
                        download(url, id, newId()); copies++
                        upload(url, id); up++
                    }
                }
            }
            // New base: what both sides hold now. A conflict copy is only here yet: no base, so it is uploaded next time.
            val next = JSONObject()
            for (d in root.listFiles().orEmpty()) {
                val id = d.name.toLongOrNull() ?: continue
                if (id == skip) { if (state.has("$id")) next.put("$id", state.getLong("$id")); continue }
                if (id !in onServer) continue
                val j = runCatching { JSONObject(File(d, "notebook.json").readText()) }.getOrNull() ?: continue
                next.put("$id", j.optLong("modified"))
            }
            writeAtomic(syncState) { it.writeText(next.toString()) }
            val parts = listOfNotNull(
                if (up > 0) "$up hochgeladen" else null, if (down > 0) "$down geholt" else null,
                if (gone > 0) "$gone gelöscht" else null, if (copies > 0) "$copies Konflikt-Kopie" else null,
            )
            done(if (parts.isEmpty()) null else "Sync: " + parts.joinToString(", "), false)
        } catch (e: Throwable) {
            Log.w("Store", "sync failed: $e")
            done("Sync fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}", true)
        }
    }

    private fun newId(): Long {
        var id = System.currentTimeMillis()
        while (dir(id).exists()) id++
        return id
    }

    /** All files of a local notebook folder, relative ("notebook.json", "pdf/1.pdf"), only the backup's own names. */
    private fun localFiles(id: Long) = dir(id).walkTopDown().filter { it.isFile }
        .map { it.relativeTo(dir(id)).invariantSeparatorsPath }.filter { BACKUP_ENTRY.matches("$id/$it") }.toList()

    private fun remoteFiles(url: String, id: Long): Map<String, Long> { // relative name -> size
        val out = HashMap<String, Long>()
        for (e in listRemote("$url/notes/$id/")) {
            val name = e.optString("name")
            if (e.optString("type") == "file") out[name] = e.optLong("size")
            else if (name == "pdf" || name == "img") for (p in listRemote("$url/notes/$id/$name/")) if (p.optString("type") == "file") out["$name/" + p.optString("name")] = p.optLong("size")
        }
        return out.filterKeys { BACKUP_ENTRY.matches("$id/$it") }
    }

    private fun upload(url: String, id: Long) {
        val have = remoteFiles(url, id)
        val files = localFiles(id)
        // Pages and PDFs first, notebook.json last: an upload that breaks off leaves the old notebook.json in charge.
        for (f in files.sortedBy { it == "notebook.json" }) {
            val file = File(dir(id), f)
            if ((f.startsWith("pdf/") || f.startsWith("img/")) && have[f] == file.length()) continue // never change under their name
            request("PUT", "$url/notes/$id/$f", file)
        }
        for (f in have.keys - files.toSet()) request("DELETE", "$url/notes/$id/$f")
    }

    /** Remote notebook [id] into the local folder of [as], checked like a restored backup before it replaces it. */
    private fun download(url: String, id: Long, `as`: Long) {
        val tmp = File(root.parentFile, "sync-tmp").apply { deleteRecursively(); mkdirs() }
        try {
            for (f in remoteFiles(url, id).keys) {
                val target = File(tmp, f).apply { parentFile!!.mkdirs() }
                open("GET", "$url/notes/$id/$f").run { inputStream.use { copyLimited(it, target, Pdf.MAX_BYTES) }; disconnect() }
            }
            if (`as` != id) { // a conflict copy: own id and a name that says so
                val j = JSONObject(File(tmp, "notebook.json").readText())
                j.put("name", j.getString("name") + " (Konflikt)")
                File(tmp, "notebook.json").writeText(j.toString())
            }
            read(id = `as`, from = tmp)
            val old = File(root.parentFile, "sync-old").apply { deleteRecursively() }
            if (dir(`as`).exists() && !dir(`as`).renameTo(old)) throw IOException("cannot replace ${`as`}")
            if (!tmp.renameTo(dir(`as`))) { old.renameTo(dir(`as`)); throw IOException("cannot move ${`as`} in") }
            old.deleteRecursively()
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Copies the notebook to <base>/trash/<id>-<time>/, then deletes it (HttpURLConnection has no MOVE). */
    private fun trashRemote(url: String, id: Long) {
        val trash = "$url/trash/$id-${System.currentTimeMillis()}"
        val tmp = File(root.parentFile, "sync-trash.tmp")
        try {
            for (f in remoteFiles(url, id).keys) {
                open("GET", "$url/notes/$id/$f").run { inputStream.use { copyLimited(it, tmp, Pdf.MAX_BYTES) }; disconnect() }
                request("PUT", "$trash/$f", tmp)
            }
        } finally {
            tmp.delete()
        }
        request("DELETE", "$url/notes/$id/")
    }

    private fun listRemote(u: String): List<JSONObject> {
        val c = open("GET", u)
        if (c.responseCode == 404) { c.disconnect(); return emptyList() }
        val a = JSONArray(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }); c.disconnect()
        return List(a.length()) { a.getJSONObject(it) }
    }

    private fun get(u: String): ByteArray = open("GET", u).run { val b = inputStream.use { it.readBytes() }; disconnect(); b }

    private fun request(method: String, u: String, body: File? = null) {
        val c = open(method, u)
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.length())
            c.outputStream.use { out -> body.inputStream().use { it.copyTo(out) } }
        }
        val code = c.responseCode; c.disconnect()
        if (code !in 200..299 && !(method == "DELETE" && code == 404)) throw IOException("$method ${u.substringAfterLast("/notes/")}: HTTP $code")
    }

    private fun open(method: String, u: String) = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 5000
        readTimeout = 30000
        if (method == "GET") { connect(); if (responseCode !in 200..299 && responseCode != 404) throw IOException("GET ${u.substringAfterLast("/notes/")}: HTTP $responseCode") }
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
    // notebook.json may come from a backup or the server: labels are cut to size, not trusted.
    private fun folderOf(j: JSONObject) = cleanLabel(j.optString("folder"))
    private fun tagsOf(j: JSONObject) = j.optJSONArray("tags")?.let { a -> List(minOf(a.length(), MAX_TAGS)) { cleanLabel(a.optString(it)) } }
        ?.filter { it.isNotEmpty() }?.distinct().orEmpty()

    /** Canvas content in area [a] at f output units per page unit, from (0, 0) of [c]. */
    private fun drawCanvasArea(c: Canvas, f: Float, a: RectF, paper: Paper, paperColor: PaperColor, strokes: List<Stroke>, items: List<Item>) {
        c.drawColor(paperColor.bg)
        c.scale(f, f)
        c.translate(-a.left, -a.top)
        ink.drawPattern(c, paper, a.left, a.top, a.right, a.bottom, paperColor)
        ink.drawContent(c, strokes, items, darkPaper = paperColor.dark)
    }

    private fun thumbnail(s: Snapshot): Bitmap {
        val w = 300
        val bmp = Bitmap.createBitmap(w, (w * PAGE_H / PAGE_W).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (s.canvas) { // the whole content, centered
            val a = canvasArea(s.firstStrokes, s.firstItems)
            val f = minOf(w / a.width(), bmp.height / a.height())
            c.drawColor(s.paperColor.bg)
            c.translate((w - a.width() * f) / 2, (bmp.height - a.height() * f) / 2)
            drawCanvasArea(c, f, a, s.paper, s.paperColor, s.firstStrokes, s.firstItems)
            return bmp
        }
        c.scale(w / PAGE_W, w / PAGE_W)
        val pdf = s.first?.pdf
        if (pdf != null) {
            ink.drawPaper(c, Paper.BLANK)
            runCatching { Pdf.draw(c, Pdf.render(pdfFile(s.id, pdf), s.first.pdfPage, 600)) }
        } else ink.drawPaper(c, s.paper, s.paperColor)
        ink.drawContent(c, s.firstStrokes, s.firstItems, darkPaper = pdf == null && s.paperColor.dark)
        return bmp
    }

    private companion object {
        const val MAX_TAGS = 10
        const val MAX_BOOKMARK = 60
        const val TRASH_DAYS = 30
        fun cleanLabel(s: String) = s.trim().trimStart('#').trim().take(40)
        const val MAX_PDF_PT = 14400f // largest PDF page side
        val SAFE_NAME = Regex("[0-9]{1,20}\\.pdf")
        val BACKUP_ENTRY = Regex("[0-9]{1,20}/(notebook\\.json|thumb\\.png|page-[0-9]{1,20}\\.bin|pdf/[0-9]{1,20}\\.pdf|img/[0-9]{1,20}\\.jpg)")
    }
}
