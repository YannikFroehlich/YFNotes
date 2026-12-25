package de.yfserver.notes

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Pen kinds. The ordinal is stored in the page files: only append. */
enum class Tool { PEN, BALLPOINT, HIGHLIGHTER, PENCIL }

/**
 * Page backgrounds. The name is stored in notebook.json (an older app reads unknown names as LINED).
 * The first [PATTERNS] repeat endlessly (canvas too); the rest are page templates for A4 pages only.
 */
enum class Paper { BLANK, LINED, GRID, DOTS, CORNELL, TODO, MUSIC, WEEK;
    companion object { const val PATTERNS = 4 }
}

/**
 * One stroke in page coordinates (A4 page = [PAGE_W] x [PAGE_H] units, 4 units per mm).
 * [pts] holds x, y, pressure (0..1) per point. [tilts] optionally holds normalized stylus tilt (0..1, pencil shading).
 * Immutable once finished: undo and the autosave snapshot share it.
 */
class Stroke(val tool: Tool, val color: Int, val width: Float, val pts: FloatArray, val tilts: FloatArray? = null) {
    val count get() = pts.size / 3
    /** Bounding box incl. half the width: [left, top, right, bottom]. */
    val bounds: FloatArray = FloatArray(4).also { b ->
        b[0] = Float.MAX_VALUE; b[1] = Float.MAX_VALUE; b[2] = -Float.MAX_VALUE; b[3] = -Float.MAX_VALUE
        for (i in 0 until count) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            if (x < b[0]) b[0] = x; if (y < b[1]) b[1] = y; if (x > b[2]) b[2] = x; if (y > b[3]) b[3] = y
        }
        val r = if (tool == Tool.PENCIL && tilts != null) width * 2.5f else width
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
            if (start >= 0 && end - start >= 2) out += Stroke(
                tool, color, width,
                pts.copyOfRange(3 * start, 3 * end),
                tilts?.copyOfRange(start, end),
            )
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

/** Typed text or a picture on a page, drawn under the ink. Immutable like strokes: an edit replaces the item. */
sealed class Item {
    abstract val bounds: android.graphics.RectF
    /** Moved by (dx, dy) and grown by f around its top left corner. */
    abstract fun moved(dx: Float, dy: Float, f: Float): Item
}

/** Text from the keyboard, top left at (x, y), wrapped at [width], [size] = text size in page units. */
class TextItem(val x: Float, val y: Float, val width: Float, val size: Float, val color: Int, val text: String) : Item() {
    val layout: android.text.StaticLayout by lazy { layoutIn(color) }
    /** The same text for dark paper. Its own layout, because the store's thread may draw [layout] at the same time. */
    val darkLayout: android.text.StaticLayout by lazy { layoutIn(Ink.onDark(color)) }
    private fun layoutIn(c: Int): android.text.StaticLayout {
        val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = c; textSize = size }
        return android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width.toInt())).build()
    }
    override val bounds: android.graphics.RectF by lazy { android.graphics.RectF(x, y, x + width, y + layout.height) }
    override fun moved(dx: Float, dy: Float, f: Float) = TextItem(x + dx, y + dy, width * f, size * f, color, text)
}

/** A picture (notebook's img/ folder) stretched over left..bottom (its own aspect, kept when resized), optional [rotation] in degrees. */
class ImageItem(val left: Float, val top: Float, val right: Float, val bottom: Float, val file: String, val rotation: Float = 0f) : Item() {
    override val bounds: android.graphics.RectF = android.graphics.RectF(left, top, right, bottom)
    override fun moved(dx: Float, dy: Float, f: Float) =
        ImageItem(left + dx, top + dy, left + dx + (right - left) * f, top + dy + (bottom - top) * f, file, rotation)
    fun rotated(deg: Float) = ImageItem(left, top, right, bottom, file, ((deg % 360f) + 360f) % 360f)
}

/** Page paper tint: stored by name in notebook.json ("paperColor" / "paperColors"). */
enum class PaperColor(val label: String, val bg: Int, val line: Int, val frame: Int, val dark: Boolean) {
    WHITE("Reinweiß", 0xFFFFFFFF.toInt(), 0x33607D8B, 0x77607D8B, false),
    CREAM("Warmweiß", 0xFFFDFDFB.toInt(), 0x33607D8B, 0x77607D8B, false),
    VINTAGE("Altpapier", 0xFFF4E7C8.toInt(), 0x448A6F4E, 0x888A6F4E.toInt(), false),
    DARK("Dunkel", 0xFF1F2024.toInt(), 0x389AA4B2, 0x779AA4B2, true);

    /** The tint to draw with: [DARK] in place of every light one when [dark]. The stored color stays as it is. */
    fun shown(dark: Boolean) = if (dark) DARK else this
}

/** A page: its items and strokes in drawing order. The lists are only changed on the UI thread. */
class Page(val id: Long, val strokes: MutableList<Stroke> = ArrayList(), val items: MutableList<Item> = ArrayList()) {
    /** Bumped on every change, so caches (render node, thumbnail) know they are stale. */
    var version = 0
    /** Background from an imported PDF: file name in the notebook's pdf/ folder and page index, or null. */
    var pdf: String? = null
    var pdfPage = 0
    /** Own template for this page, or null: the notebook's [Notebook.paper]. */
    var paper: Paper? = null
    /** Own paper color for this page, or null: the notebook's [Notebook.paperColor]. */
    var paperColor: PaperColor? = null
    /** Bookmark title (table of contents), or null. */
    var bookmark: String? = null
}

/** [canvas]: endless canvas (one unbounded page) instead of A4 pages; fixed when the notebook is made. */
class Notebook(val id: Long, var name: String, var paper: Paper, val pages: MutableList<Page>, val canvas: Boolean = false) {
    var modified = System.currentTimeMillis()
    var paperColor: PaperColor = PaperColor.CREAM
    /** Library order: folder ("" = none), tags, pinned to the top. Only changed from the library, kept by every save. */
    var folder = ""
    var tags: List<String> = emptyList()
    var pinned = false
    fun paperOf(p: Page) = p.paper ?: paper
    fun paperColorOf(p: Page) = p.paperColor ?: paperColor
}

const val PAGE_W = 840f  // A4 portrait, 4 units per mm
const val PAGE_H = 1188f
const val PAGE_GAP = 32f // between pages in the scroll view

/** Endless canvas: the area worth showing (thumbnail, PDF): the strokes plus the start page, with a margin. */
fun canvasArea(strokes: List<Stroke>, items: List<Item> = emptyList()) = android.graphics.RectF(0f, 0f, PAGE_W, PAGE_H).apply {
    for (s in strokes) union(s.bounds[0], s.bounds[1], s.bounds[2], s.bounds[3])
    for (i in items) union(i.bounds)
    inset(-PAGE_GAP, -PAGE_GAP)
}

/**
 * Binary page format: magic, version, stroke count, then per stroke tool, color, width, point count, points.
 * Version 2 adds the items after the strokes: count, then per item a type byte (0 text: x, y, width, size, color,
 * text; 1 image: left, top, right, bottom, file name).
 * Version 3 adds optional per-point tilt flag (byte 0/1 + floats) on strokes when present, and item type 2 (image with rotation).
 */
class PageData(val strokes: MutableList<Stroke>, val items: MutableList<Item>)

object PageFile {
    private const val MAGIC = 0x59464E50 // "YFNP"
    private const val VERSION = 3
    private const val MAX_ITEMS = 10_000
    val IMAGE_NAME = Regex("[0-9]{1,20}\\.jpg")
    private const val MAX_POINTS = 1_000_000 // per stroke; a file claiming more is broken

    fun write(out: DataOutputStream, strokes: List<Stroke>, items: List<Item>) {
        val v3 = strokes.any { it.tilts != null } || items.any { it is ImageItem && it.rotation != 0f }
        out.writeInt(MAGIC)
        out.writeInt(if (v3) 3 else 2)
        out.writeInt(strokes.size)
        for (s in strokes) {
            out.writeByte(s.tool.ordinal)
            out.writeInt(s.color)
            out.writeFloat(s.width)
            out.writeInt(s.count)
            for (v in s.pts) out.writeFloat(v)
            if (v3) {
                val t = s.tilts
                if (t != null && t.size == s.count) {
                    out.writeByte(1)
                    for (v in t) out.writeFloat(v)
                } else out.writeByte(0)
            }
        }
        out.writeInt(items.size)
        for (i in items) when (i) {
            is TextItem -> {
                out.writeByte(0)
                out.writeFloat(i.x); out.writeFloat(i.y); out.writeFloat(i.width); out.writeFloat(i.size)
                out.writeInt(i.color); out.writeUTF(i.text)
            }
            is ImageItem -> {
                if (v3 && i.rotation != 0f) {
                    out.writeByte(2)
                    out.writeFloat(i.left); out.writeFloat(i.top); out.writeFloat(i.right); out.writeFloat(i.bottom)
                    out.writeFloat(i.rotation)
                    out.writeUTF(i.file)
                } else {
                    out.writeByte(1)
                    out.writeFloat(i.left); out.writeFloat(i.top); out.writeFloat(i.right); out.writeFloat(i.bottom)
                    out.writeUTF(i.file)
                }
            }
        }
    }

    /** Treats the file as untrusted: checks magic, version and sizes before allocating. */
    fun read(inp: DataInputStream): PageData {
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
            val tilts = if (version >= 3 && inp.readUnsignedByte() == 1) FloatArray(count) { inp.readFloat() } else null
            out.add(Stroke(tool, color, width, pts, tilts))
        }
        val items = ArrayList<Item>()
        if (version >= 2) {
            val m = inp.readInt()
            if (m < 0 || m > MAX_ITEMS) throw IOException("bad item count $m")
            repeat(m) {
                when (inp.readUnsignedByte()) {
                    0 -> items += TextItem(inp.readFloat(), inp.readFloat(), inp.readFloat(), inp.readFloat(), inp.readInt(), inp.readUTF())
                    1 -> {
                        val l = inp.readFloat(); val t = inp.readFloat(); val r = inp.readFloat(); val b = inp.readFloat()
                        val file = inp.readUTF()
                        if (IMAGE_NAME.matches(file)) items += ImageItem(l, t, r, b, file) // a backup may carry anything
                    }
                    2 -> {
                        val l = inp.readFloat(); val t = inp.readFloat(); val r = inp.readFloat(); val b = inp.readFloat()
                        val rot = inp.readFloat()
                        val file = inp.readUTF()
                        if (IMAGE_NAME.matches(file)) items += ImageItem(l, t, r, b, file, rot)
                    }
                    else -> throw IOException("bad item type")
                }
            }
        }
        return PageData(out, items)
    }
}
