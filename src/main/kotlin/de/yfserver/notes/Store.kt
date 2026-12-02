package de.yfserver.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Executors

/** What the library shows of a notebook without loading its strokes. */
class NotebookInfo(val id: Long, val name: String, val paper: Paper, val modified: Long, val pages: Int, val thumb: File)

/**
 * Notebooks on disk: `filesDir/notebooks/<id>/` with `notebook.json` (name, paper, page ids), `page-<pageId>.bin`
 * (PageFile) and `thumb.png` (first page). Every write goes through one queue thread, via temp file + rename, so a
 * crash never leaves half a file and saves land in order. Reads that must see pending saves go through the queue too.
 */
class Store(context: Context) {
    private val root = File(context.filesDir, "notebooks").apply { mkdirs() }
    private val queue = Executors.newSingleThreadExecutor()
    /** UI thread: page version last handed to the queue, per page id; unchanged pages are not written again. */
    private val saved = HashMap<Long, Int>()
    private val ink = Ink() // queue thread only (thumbnails)

    private fun dir(id: Long) = File(root, id.toString())

    /** Runs on the queue, result back via [done] on the queue thread (callers post to the UI). */
    fun list(done: (List<NotebookInfo>) -> Unit) = queue.execute {
        val out = root.listFiles()?.mapNotNull { d ->
            val id = d.name.toLongOrNull() ?: return@mapNotNull null
            try {
                val j = JSONObject(File(d, "notebook.json").readText())
                NotebookInfo(id, j.getString("name"), paperOf(j), j.optLong("modified"), j.getJSONArray("pages").length(), File(d, "thumb.png"))
            } catch (e: Exception) {
                Log.w("Store", "notebook $id unreadable: $e")
                null
            }
        }.orEmpty().sortedByDescending { it.modified }
        done(out)
    }

    fun create(name: String, paper: Paper): Notebook {
        val id = System.currentTimeMillis()
        val nb = Notebook(id, name, paper, mutableListOf(Page(id)))
        save(nb)
        return nb
    }

    /** Loads on the queue (after pending saves). Errors (out of memory included) give null, nothing is changed. */
    fun load(id: Long, done: (Notebook?) -> Unit) = queue.execute {
        val nb = try {
            val d = dir(id)
            val j = JSONObject(File(d, "notebook.json").readText())
            val ids = j.getJSONArray("pages")
            val pages = MutableList(ids.length()) { i ->
                val pid = ids.getLong(i)
                val f = File(d, "page-$pid.bin")
                Page(pid, if (f.exists()) DataInputStream(BufferedInputStream(f.inputStream())).use { PageFile.read(it) } else ArrayList())
            }
            Notebook(id, j.getString("name"), paperOf(j), pages).also { it.modified = j.optLong("modified") }
        } catch (e: Throwable) {
            Log.w("Store", "load $id failed: $e")
            null
        }
        done(nb)
    }

    /** Call after load on the UI thread: everything as loaded counts as saved. */
    fun loaded(nb: Notebook) = nb.pages.forEach { saved[it.id] = it.version }

    /** UI thread: snapshots what changed and writes it on the queue. Strokes are immutable, a list copy is enough. */
    fun save(nb: Notebook) {
        val meta = JSONObject()
            .put("name", nb.name)
            .put("paper", nb.paper.name)
            .put("modified", nb.modified)
            .put("pages", JSONArray(nb.pages.map { it.id }))
            .toString()
        val changed = nb.pages.filter { saved[it.id] != it.version }.map { it.id to it.strokes.toList() }
        changed.forEach { (pid, _) -> saved[pid] = nb.pages.first { it.id == pid }.version }
        val first = nb.pages.firstOrNull()?.strokes?.toList()
        val firstChanged = changed.any { it.first == nb.pages.firstOrNull()?.id }
        val paper = nb.paper
        val keep = nb.pages.map { "page-${it.id}.bin" }.toSet()
        queue.execute {
            try {
                val d = dir(nb.id).apply { mkdirs() }
                for ((pid, strokes) in changed) writeAtomic(File(d, "page-$pid.bin")) { f ->
                    DataOutputStream(BufferedOutputStream(f.outputStream())).use { PageFile.write(it, strokes) }
                }
                if (firstChanged || !File(d, "thumb.png").exists()) writeAtomic(File(d, "thumb.png")) { f ->
                    f.outputStream().use { thumbnail(first.orEmpty(), paper).compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                writeAtomic(File(d, "notebook.json")) { it.writeText(meta) }
                // Pages that were deleted
                d.listFiles { f -> f.name.startsWith("page-") && f.name !in keep }?.forEach { it.delete() }
            } catch (e: Throwable) {
                Log.e("Store", "save ${nb.id} failed", e)
            }
        }
    }

    fun rename(id: Long, name: String, done: () -> Unit) = editMeta(id, done) { it.put("name", name) }

    fun delete(id: Long, done: () -> Unit) = queue.execute {
        dir(id).deleteRecursively()
        done()
    }

    private fun editMeta(id: Long, done: () -> Unit, edit: (JSONObject) -> Unit) = queue.execute {
        try {
            val f = File(dir(id), "notebook.json")
            val j = JSONObject(f.readText())
            edit(j)
            writeAtomic(f) { it.writeText(j.toString()) }
        } catch (e: Exception) {
            Log.w("Store", "edit $id failed: $e")
        }
        done()
    }

    private fun writeAtomic(target: File, write: (File) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        write(tmp)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException("rename to $target failed")
        }
    }

    private fun paperOf(j: JSONObject) = runCatching { Paper.valueOf(j.optString("paper")) }.getOrDefault(Paper.LINED)

    private fun thumbnail(strokes: List<Stroke>, paper: Paper): Bitmap {
        val w = 300
        val bmp = Bitmap.createBitmap(w, (w * PAGE_H / PAGE_W).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(w / PAGE_W, w / PAGE_W)
        ink.drawPaper(c, paper)
        ink.drawStrokes(c, strokes)
        return bmp
    }
}
