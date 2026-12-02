package de.yfserver.notes

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Pen kinds. The ordinal is stored in the page files: only append. */
enum class Tool { PEN, BALLPOINT, HIGHLIGHTER, PENCIL }

/** Page backgrounds. The name is stored in notebook.json. */
enum class Paper { BLANK, LINED, GRID, DOTS }

/**
 * One stroke in page coordinates (A4 page = [PAGE_W] x [PAGE_H] units, 4 units per mm).
 * [pts] holds x, y, pressure (0..1) per point. Immutable once finished: undo and the autosave snapshot share it.
 */
class Stroke(val tool: Tool, val color: Int, val width: Float, val pts: FloatArray) {
    val count get() = pts.size / 3
    /** Bounding box incl. half the width: [left, top, right, bottom]. */
    val bounds: FloatArray = FloatArray(4).also { b ->
        b[0] = Float.MAX_VALUE; b[1] = Float.MAX_VALUE; b[2] = -Float.MAX_VALUE; b[3] = -Float.MAX_VALUE
        for (i in 0 until count) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            if (x < b[0]) b[0] = x; if (y < b[1]) b[1] = y; if (x > b[2]) b[2] = x; if (y > b[3]) b[3] = y
        }
        val r = width
        b[0] -= r; b[1] -= r; b[2] += r; b[3] += r
    }

    /** Whether a circle of radius r around (x, y) touches the stroke's center line. */
    fun hits(x: Float, y: Float, r: Float): Boolean {
        val reach = r + width / 2
        if (x < bounds[0] - r || x > bounds[2] + r || y < bounds[1] - r || y > bounds[3] + r) return false
        if (count == 1) return dist2(x, y, pts[0], pts[1]) <= reach * reach
        for (i in 1 until count) {
            if (segDist2(x, y, pts[3 * i - 3], pts[3 * i - 2], pts[3 * i], pts[3 * i + 1]) <= reach * reach) return true
        }
        return false
    }

    /**
     * The pieces left when a circle of radius r around (x, y) is rubbed out: points inside it go, and the line is
     * also cut where a segment passes through the circle between two points outside it. Single leftover points are
     * dropped (crumbs). Only call when [hits] is true.
     */
    fun cut(x: Float, y: Float, r: Float): List<Stroke> {
        val reach = r + width / 2
        val out = ArrayList<Stroke>()
        var start = -1 // first point of the running piece
        fun close(end: Int) { // piece = points [start, end)
            if (start >= 0 && end - start >= 2) out += Stroke(tool, color, width, pts.copyOfRange(3 * start, 3 * end))
            start = -1
        }
        for (i in 0 until count) {
            val px = pts[3 * i]; val py = pts[3 * i + 1]
            if (dist2(x, y, px, py) <= reach * reach) { close(i); continue }
            if (start >= 0 && segDist2(x, y, pts[3 * i - 3], pts[3 * i - 2], px, py) <= reach * reach) close(i)
            if (start < 0) start = i
        }
        close(count)
        return out
    }

    companion object {
        private fun dist2(ax: Float, ay: Float, bx: Float, by: Float) = (ax - bx) * (ax - bx) + (ay - by) * (ay - by)
        private fun segDist2(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
            val dx = bx - ax; val dy = by - ay
            val len = dx * dx + dy * dy
            val t = if (len == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / len).coerceIn(0f, 1f)
            return dist2(px, py, ax + t * dx, ay + t * dy)
        }
    }
}

/** A page: its strokes in drawing order. The list is only changed on the UI thread. */
class Page(val id: Long, val strokes: MutableList<Stroke> = ArrayList()) {
    /** Bumped on every change, so caches (render node, thumbnail) know they are stale. */
    var version = 0
    /** Background from an imported PDF: file name in the notebook's pdf/ folder and page index, or null. */
    var pdf: String? = null
    var pdfPage = 0
}

/** [canvas]: endless canvas (one unbounded page) instead of A4 pages; fixed when the notebook is made. */
class Notebook(val id: Long, var name: String, var paper: Paper, val pages: MutableList<Page>, val canvas: Boolean = false) {
    var modified = System.currentTimeMillis()
}

const val PAGE_W = 840f  // A4 portrait, 4 units per mm
const val PAGE_H = 1188f
const val PAGE_GAP = 32f // between pages in the scroll view

/** Endless canvas: the area worth showing (thumbnail, PDF): the strokes plus the start page, with a margin. */
fun canvasArea(strokes: List<Stroke>) = android.graphics.RectF(0f, 0f, PAGE_W, PAGE_H).apply {
    for (s in strokes) union(s.bounds[0], s.bounds[1], s.bounds[2], s.bounds[3])
    inset(-PAGE_GAP, -PAGE_GAP)
}

/** Binary page format: magic, version, stroke count, then per stroke tool, color, width, point count, points. */
object PageFile {
    private const val MAGIC = 0x59464E50 // "YFNP"
    private const val VERSION = 1
    private const val MAX_POINTS = 1_000_000 // per stroke; a file claiming more is broken

    fun write(out: DataOutputStream, strokes: List<Stroke>) {
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeInt(strokes.size)
        for (s in strokes) {
            out.writeByte(s.tool.ordinal)
            out.writeInt(s.color)
            out.writeFloat(s.width)
            out.writeInt(s.count)
            for (v in s.pts) out.writeFloat(v)
        }
    }

    /** Treats the file as untrusted: checks magic, version and sizes before allocating. */
    fun read(inp: DataInputStream): MutableList<Stroke> {
        if (inp.readInt() != MAGIC) throw IOException("not a YFNotes page")
        val version = inp.readInt()
        if (version > VERSION) throw IOException("page from a newer YFNotes ($version)")
        val n = inp.readInt()
        if (n < 0 || n > MAX_POINTS) throw IOException("bad stroke count $n")
        val tools = Tool.entries
        val out = ArrayList<Stroke>(n)
        repeat(n) {
            val tool = tools.getOrNull(inp.readUnsignedByte()) ?: Tool.PEN
            val color = inp.readInt()
            val width = inp.readFloat()
            val count = inp.readInt()
            if (count <= 0 || count > MAX_POINTS) throw IOException("bad point count $count")
            val pts = FloatArray(count * 3) { inp.readFloat() }
            out.add(Stroke(tool, color, width, pts))
        }
        return out
    }
}
