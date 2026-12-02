package de.yfserver.notes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderNode
import android.util.LruCache
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private const val PRESSURE_SMOOTHING = 0.4f // share of the previous pressure; calibrate on the tablet
private const val FINGER_PRESSURE = 0.6f
private const val ERASER_RADIUS_PX = 14f    // on screen
private const val TAP_MS = 250L
private const val TAP_SLOP_PX = 24f
private const val MAX_ZOOM = 6f              // relative to "page fits the width"
private const val MIN_ZOOM = 0.5f
private const val SHAPE_HOLD_MS = 600L       // pen resting this long at the end of a stroke turns it into a shape
private const val HOLD_SLOP_PX = 10f
private const val HANDLE_DP = 22f            // touch radius of the selection's scale handle
private const val ROTATE_DP = 36f            // rotate handle: this far above the selection's top edge
private const val LASSO_INSIDE = 0.6f        // share of a stroke's points inside the lasso to select it
private const val THUMB_W = 240                // px width of a PDF page in the page overview
private const val TILE = 1024f               // endless canvas: tile side in page units
private const val CANVAS_MIN_ZOOM = 0.25f    // canvas zooms out further than pages (about 15 tiles in view)
private const val CANVAS_LIMIT = 200_000f    // canvas extent in each direction (50 m), keeps floats precise

/**
 * The notebook: A4 pages below each other (or one endless canvas, see drawCanvas), scrolled and zoomed with fingers,
 * written on with the pen.
 *
 * Coordinates: each page has its own page coordinates (0..PAGE_W, 0..PAGE_H); in the scroll view page i starts at
 * y = i * (PAGE_H + PAGE_GAP). [scale], [scrollX0], [scrollY0] map that to the screen (no rotation).
 * Pages are drawn through one RenderNode each, recorded in page coordinates: drawing it scaled re-rasterizes the
 * display list, so writing stays sharp at every zoom without re-recording. A page records again only when its
 * version changes.
 *
 * Input: once a stylus was seen, fingers only navigate (palm rejection); before that a finger writes. The pen's
 * side button or eraser end erases. Two fingers pan and zoom; a quick tap with two fingers undoes, three redo.
 */
@SuppressLint("ViewConstructor")
class NoteView(context: Context, private val wet: WetInk) : View(context) {
    var notebook: Notebook? = null
        set(v) { field = v; nodes.clear(); tiles.clear(); undo.clear(); redo.clear(); fitWidth(); invalidate(); onChange() }

    var tool = Tool.PEN
    var eraser = false
    var partialErase = false // eraser rubs out the part under it instead of whole strokes
    var lasso = false
    var textTool = false // tap: new text; drag an item: move it, its corner: resize; tap an item: edit
    /** Text tool tapped: on an item (edit it) or on free space (item null: new text at x, y in page units). */
    var onItemTap: (page: Int, item: Item?, x: Float, y: Float) -> Unit = { _, _, _, _ -> }
    var onSelection: (Boolean) -> Unit = {} // a lasso selection appeared or went away (action bar)
    var color = Ink.COLORS[0]
    var size = Ink.WIDTHS[1] // pen and ballpoint width in page units

    var onChange: () -> Unit = {}  // undo/redo state or tool changed
    var onEdit: () -> Unit = {}    // the notebook changed (autosave)
    var onNote: (String) -> Unit = {}
    /** Where a page's PDF background lives (set by the activity: the notebook's pdf/ folder). */
    var pdfFile: (String) -> File = { File(it) }
    /** Where a picture lives (the notebook's img/ folder). */
    var imgFile: (String) -> File = { File(it) }
    // ponytail: pictures decode on the UI thread when a page records (≤2048 px, a few ms each); async like PDFs if it stutters.
    private val imageCache = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }


    private var scale = 1f
    private var scrollX0 = 0f // screen x of page x = 0
    private var scrollY0 = 0f // screen y of the top of page 0
    private val ink = Ink().also { ink ->
        ink.images = { name -> imageCache.get(name) ?: android.graphics.BitmapFactory.decodeFile(imgFile(name).path)?.also { imageCache.put(name, it) } }
    }
    private val nodes = HashMap<Long, Pair<RenderNode, Int>>()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22000000 }

    // ---- undo ----
    private sealed interface Op { val page: Page }
    private class Add(override val page: Page, val stroke: Stroke) : Op
    private class Replace(override val page: Page, val before: List<Stroke>, val after: List<Stroke>) : Op // erase, lasso edits
    private class Items(override val page: Page, val before: List<Item>, val after: List<Item>) : Op // text and pictures
    private val undo = ArrayList<Op>()
    private val redo = ArrayList<Op>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun undo() { undo.removeLastOrNull()?.let { clearSelection(); revert(it); redo.add(it); edited(it) } }
    fun redo() { redo.removeLastOrNull()?.let { clearSelection(); perform(it); undo.add(it); edited(it) } }

    private fun perform(op: Op) = when (op) {
        is Add -> op.page.strokes.add(op.stroke)
        is Replace -> op.page.strokes.run { clear(); addAll(op.after) }
        is Items -> op.page.items.run { clear(); addAll(op.after) }
    }

    private fun revert(op: Op) = when (op) {
        is Add -> op.page.strokes.remove(op.stroke)
        is Replace -> op.page.strokes.run { clear(); addAll(op.before) }
        is Items -> op.page.items.run { clear(); addAll(op.before) }
    }

    private fun push(op: Op) {
        undo.add(op)
        redo.clear()
        edited(op)
    }

    private fun edited(op: Op) {
        op.page.version++
        notebook?.modified = System.currentTimeMillis()
        invalidate()
        onEdit()
        onChange()
    }

    fun addPage() {
        val nb = notebook ?: return
        insertPage(nb.pages.size)
        // Scroll so the new page is in view
        scrollY0 = min(scrollY0, height - pageTop(nb.pages.size - 1) * scale - (PAGE_H * scale).coerceAtMost(height * 0.8f))
        clampScroll()
        invalidate()
        onNote("Seite ${nb.pages.size} hinzugefügt")
    }

    // Page changes are not undo steps (the overview asks before deleting). Ops keep their Page, not an index, so
    // undo still works after pages moved; a deleted page's ops are dropped.
    fun insertPage(at: Int) {
        val nb = notebook ?: return
        val id = max(System.currentTimeMillis(), (nb.pages.maxOfOrNull { it.id } ?: 0) + 1) // unique even when fast
        nb.pages.add(at, Page(id))
        nb.pages[0].version++ // the first page may be another one now: new library thumbnail
        pagesChanged(nb)
    }

    fun movePage(from: Int, to: Int) {
        val nb = notebook ?: return
        if (to !in nb.pages.indices || from == to) return
        nb.pages.add(to, nb.pages.removeAt(from))
        nb.pages[0].version++
        pagesChanged(nb)
    }

    fun deletePage(i: Int) {
        val nb = notebook ?: return
        if (nb.pages.size <= 1) return
        val page = nb.pages.removeAt(i)
        undo.removeAll { it.page === page }; redo.removeAll { it.page === page }
        nodes.remove(page.id)
        nb.pages[0].version++
        pagesChanged(nb)
    }

    private fun pagesChanged(nb: Notebook) {
        clearSelection()
        nb.modified = System.currentTimeMillis()
        clampScroll()
        invalidate()
        onEdit()
        onChange()
    }

    /** Scrolls so page i's top is just below the toolbar. */
    fun showPage(i: Int) {
        scroller.forceFinished(true)
        scrollY0 = resources.displayMetrics.density * 72 - pageTop(i) * scale
        clampScroll()
        invalidate()
    }

    /**
     * Draws page i into a canvas already scaled to page units. Plain pages share their render node; PDF pages use a
     * small render of their own (a 300-page PDF would otherwise render every page at full size), and [v] is
     * invalidated once it is there.
     */
    fun drawThumb(c: Canvas, i: Int, v: View) {
        val nb = notebook ?: return
        val page = nb.pages.getOrNull(i) ?: return
        if (page.pdf == null) {
            if (c.isHardwareAccelerated) c.drawRenderNode(node(page, nb.paper)) else drawPage(c, page, nb.paper)
            return
        }
        ink.drawPaper(c, Paper.BLANK)
        pdfBitmap(page, THUMB_W, thumbCache, thumbPool) { v.invalidate() }?.let { Pdf.draw(c, it) }
        ink.drawStrokes(c, page.strokes)
    }

    // ---- layout ----
    private val endless get() = notebook?.canvas == true
    private fun pageTop(i: Int) = if (endless) 0f else i * (PAGE_H + PAGE_GAP)
    private fun fitScale() = if (width > 0) width * 0.92f / PAGE_W else 1f
    private fun contentHeight() = (notebook?.pages?.size ?: 1) * (PAGE_H + PAGE_GAP) - PAGE_GAP

    fun fitWidth() {
        if (width == 0) return
        scale = fitScale()
        scrollX0 = (width - PAGE_W * scale) / 2
        scrollY0 = PAGE_GAP * scale
        clampScroll()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (ow == 0) fitWidth() else {
            // Keep the zoom relative to the width (rotation, split screen), anchored at the top.
            val rel = scale / (ow * 0.92f / PAGE_W)
            val docY = -scrollY0 / scale
            scale = fitScale() * rel
            scrollY0 = -docY * scale
            scrollX0 = (w - PAGE_W * scale) / 2
            clampScroll()
        }
    }

    private fun clampScroll() {
        if (endless) {
            scrollX0 = scrollX0.coerceIn(width - CANVAS_LIMIT * scale, CANVAS_LIMIT * scale)
            scrollY0 = scrollY0.coerceIn(height - CANVAS_LIMIT * scale, CANVAS_LIMIT * scale)
            return
        }
        val cw = PAGE_W * scale
        val ch = contentHeight() * scale
        val pad = PAGE_GAP * scale
        scrollX0 = if (cw + 2 * pad <= width) (width - cw) / 2 else scrollX0.coerceIn(width - cw - pad, pad)
        scrollY0 = if (ch + 2 * pad <= height) pad else scrollY0.coerceIn(height - ch - pad, pad)
    }

    /** Matrix from page i's coordinates to the screen. */
    private fun pageMatrix(i: Int, out: Matrix = Matrix()) = out.apply {
        setScale(scale, scale)
        postTranslate(scrollX0, scrollY0 + pageTop(i) * scale)
    }

    // ---- drawing ----
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(context.getColor(R.color.bg))
        val nb = notebook ?: return
        if (nb.canvas) { drawCanvas(canvas, nb); return }
        for ((i, page) in nb.pages.withIndex()) {
            val top = scrollY0 + pageTop(i) * scale
            if (top > height || top + PAGE_H * scale < 0) continue
            canvas.save()
            canvas.translate(scrollX0, top)
            canvas.scale(scale, scale)
            canvas.drawRect(-1f / scale, 2f / scale, PAGE_W + 1f / scale, PAGE_H + 3f / scale, shadow)
            if (canvas.isHardwareAccelerated) canvas.drawRenderNode(node(page, nb.paper))
            else drawPage(canvas, page, nb.paper)
            if (i == selPage) drawSelection(canvas)
            drawItemFrames(canvas, page)
            canvas.restore()
            seenPages += page.id
        }
        if (nodes.size > 8) nodes.keys.retainAll(seenPages)
        seenPages.clear()
    }
    private val seenPages = HashSet<Long>()

    private fun node(page: Page, paper: Paper): RenderNode {
        val cached = nodes[page.id]
        if (cached != null && cached.second == page.version) return cached.first
        val node = cached?.first ?: RenderNode("page").apply { setPosition(0, 0, PAGE_W.toInt(), PAGE_H.toInt()); clipToBounds = true }
        val c = node.beginRecording()
        drawPage(c, page, paper)
        node.endRecording()
        nodes[page.id] = node to page.version
        return node
    }

    private fun drawPage(c: Canvas, page: Page, paper: Paper) {
        if (page.pdf != null) {
            ink.drawPaper(c, Paper.BLANK)
            background(page)?.let { Pdf.draw(c, it) }
        } else ink.drawPaper(c, paper)
        ink.drawContent(c, page.strokes, page.items)
    }

    // ---- text and pictures ----

    /** Replaces [old] by [new] on page i (old null: add, new null: delete) as one undo step. */
    fun putItem(i: Int, old: Item?, new: Item?) {
        val page = notebook?.pages?.getOrNull(i) ?: return
        val before = page.items.toList()
        val at = if (old != null) page.items.indexOf(old) else -1
        if (at >= 0) { if (new != null) page.items[at] = new else page.items.removeAt(at) } else if (new != null) page.items += new
        if (page.items != before) push(Items(page, before, page.items.toList()))
    }

    /** A new picture (w x h px) in the middle of the screen, a third of a page wide at most. */
    fun addImage(file: String, w: Int, h: Int) {
        val i = pageAt(height / 2f)
        pageMatrix(i).invert(toPage)
        tmp[0] = width / 2f; tmp[1] = height / 2f; toPage.mapPoints(tmp)
        val iw = minOf(PAGE_W / 3, w.toFloat()); val ih = iw * h / maxOf(w, 1)
        putItem(i, null, ImageItem(tmp[0] - iw / 2, tmp[1] - ih / 2, tmp[0] + iw / 2, tmp[1] + ih / 2, file))
    }

    private fun itemAt(page: Page, x: Float, y: Float): Item? = page.items.lastOrNull { it.bounds.contains(x, y) }

    private fun onItemHandle(item: Item, x: Float, y: Float): Boolean {
        val b = item.bounds
        return hypot(x - b.right, y - b.bottom) <= HANDLE_DP * resources.displayMetrics.density / scale
    }

    private var dragItem: Item? = null
    private var itemsBefore: List<Item> = emptyList()

    private fun dragItemTo(x: Float, y: Float) {
        val page = notebook!!.pages[pageIndex]
        val item = dragItem ?: return
        tmp[0] = x; tmp[1] = y; toPage.mapPoints(tmp)
        val dx = tmp[0] - dragStartX; val dy = tmp[1] - dragStartY
        val b = item.bounds
        val moved = if (mode == Mode.ITEM_SCALE) item.moved(0f, 0f, ((b.width() + dx) / maxOf(b.width(), 1f)).coerceIn(0.1f, 10f))
            else item.moved(dx, dy, 1f)
        val at = page.items.indexOfFirst { it === item || it === lastMoved }
        if (at >= 0) { page.items[at] = moved; lastMoved = moved }
        page.version++
        invalidate()
    }
    private var lastMoved: Item? = null

    private fun drawItemFrames(c: Canvas, page: Page) {
        if (!textTool || page.items.isEmpty()) return
        dash.strokeWidth = 2f / scale
        dash.pathEffect = DashPathEffect(floatArrayOf(10f / scale, 8f / scale), 0f)
        for (i in page.items) {
            val b = i.bounds
            c.drawRect(b, dash)
            c.drawCircle(b.right, b.bottom, 9f / scale, handlePaint)
        }
    }

    // PDF backgrounds: rendered on a background thread at a fixed resolution and kept in a memory cache; a page
    // records again once its background is there.
    // ponytail: one fixed resolution (Pdf.RENDER_W), soft beyond ~2x zoom; render per zoom level if that bothers.
    private val pdfCache = object : LruCache<String, Bitmap>(96 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pdfPool = Executors.newSingleThreadExecutor()
    private val pdfPending = HashSet<String>()

    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val thumbPool = Executors.newSingleThreadExecutor() // own queue: thumbnails never hold up the page

    private fun background(page: Page) = pdfBitmap(page, Pdf.RENDER_W, pdfCache, pdfPool) { nodes.remove(page.id); invalidate() }

    /** Page's PDF background at width w from cache, or null while it renders on pool (then ready() runs). */
    private fun pdfBitmap(page: Page, w: Int, cache: LruCache<String, Bitmap>, pool: java.util.concurrent.Executor, ready: () -> Unit): Bitmap? {
        val name = page.pdf ?: return null
        val key = "$name#${page.pdfPage}@$w"
        cache.get(key)?.let { return it }
        if (pdfPending.add(key)) {
            val file = pdfFile(name)
            val index = page.pdfPage
            pool.execute {
                val bmp = try { Pdf.render(file, index, w) } catch (e: Throwable) { null }
                post {
                    pdfPending.remove(key)
                    if (bmp != null) { cache.put(key, bmp); ready() }
                }
            }
        }
        return null
    }

    /** Paper changed for the whole notebook. */
    fun paperChanged() { nodes.clear(); tiles.clear(); invalidate() }

    // ---- endless canvas ----
    // Square tiles of TILE page units, each a render node of the strokes touching it, clipped to the tile: every
    // pixel comes from one tile, so a stroke over a border looks whole and highlighters stay under the ink. After
    // a change a tile records again only if its own stroke list changed. Tiles out of view are dropped.
    private class Tile(val node: RenderNode, var version: Int, var strokes: List<Stroke>, var items: List<Item>)
    private val tiles = HashMap<Long, Tile>()

    private fun drawCanvas(canvas: Canvas, nb: Notebook) {
        val page = nb.pages[0]
        canvas.drawColor(Ink.PAPER)
        val l = -scrollX0 / scale; val t = -scrollY0 / scale
        val seen = HashSet<Long>()
        canvas.save()
        canvas.translate(scrollX0, scrollY0)
        canvas.scale(scale, scale)
        for (ty in floor(t / TILE).toInt()..floor((t + height / scale) / TILE).toInt())
            for (tx in floor(l / TILE).toInt()..floor((l + width / scale) / TILE).toInt()) {
                val key = (tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)
                seen += key
                canvas.save()
                canvas.translate(tx * TILE, ty * TILE)
                if (canvas.isHardwareAccelerated) canvas.drawRenderNode(tile(key, tx, ty, page, nb.paper))
                else { canvas.clipRect(0f, 0f, TILE, TILE); recordTile(canvas, tx, ty, tileStrokes(tx, ty, page), tileItems(tx, ty, page), nb.paper) }
                canvas.restore()
            }
        if (selPage == 0) drawSelection(canvas)
        drawItemFrames(canvas, page)
        canvas.restore()
        if (tiles.size > 64) tiles.keys.retainAll(seen)
    }

    private fun tileStrokes(tx: Int, ty: Int, page: Page): List<Stroke> {
        val l = tx * TILE; val t = ty * TILE
        return page.strokes.filter { it.bounds[0] <= l + TILE && it.bounds[2] >= l && it.bounds[1] <= t + TILE && it.bounds[3] >= t }
    }

    private fun tileItems(tx: Int, ty: Int, page: Page): List<Item> {
        val r = RectF(tx * TILE, ty * TILE, tx * TILE + TILE, ty * TILE + TILE)
        return page.items.filter { RectF.intersects(it.bounds, r) }
    }

    private fun recordTile(c: Canvas, tx: Int, ty: Int, strokes: List<Stroke>, items: List<Item>, paper: Paper) {
        val l = tx * TILE; val t = ty * TILE
        c.translate(-l, -t)
        ink.drawPattern(c, paper, l, t, l + TILE, t + TILE)
        ink.drawContent(c, strokes, items)
    }

    private fun tile(key: Long, tx: Int, ty: Int, page: Page, paper: Paper): RenderNode {
        val cached = tiles[key]
        if (cached != null && cached.version == page.version) return cached.node
        val strokes = tileStrokes(tx, ty, page)
        val items = tileItems(tx, ty, page)
        if (cached != null && cached.strokes == strokes && cached.items == items) { cached.version = page.version; return cached.node } // same objects
        val node = cached?.node ?: RenderNode("tile").apply { setPosition(0, 0, TILE.toInt(), TILE.toInt()); clipToBounds = true }
        recordTile(node.beginRecording(), tx, ty, strokes, items, paper)
        node.endRecording()
        tiles[key] = Tile(node, page.version, strokes, items)
        return node
    }

    // ---- lasso selection ----
    // The selected strokes stay in the page; while they are dragged they are taken out of it and drawn here with
    // the drag matrix, and on release one Replace op swaps the page's list (undo puts the old list back).
    private var selPage = -1
    private var sel: List<Stroke> = emptyList()
    private val selBounds = RectF()       // page coordinates
    private val selDrag = Matrix()        // while moving/scaling/rotating
    private var dragBefore: List<Stroke> = emptyList()
    private var dragStartX = 0f
    private var dragStartY = 0f
    private val lassoPath = Path()
    private val lassoXY = ArrayList<Float>()
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF29B6F6.toInt() }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF29B6F6.toInt() }
    val hasSelection get() = sel.isNotEmpty()

    private fun drawSelection(c: Canvas) {
        dash.strokeWidth = 2f / scale
        dash.pathEffect = DashPathEffect(floatArrayOf(10f / scale, 8f / scale), 0f)
        if (mode == Mode.LASSO) c.drawPath(lassoPath, dash)
        if (sel.isEmpty()) return
        val dragging = mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE || mode == Mode.SEL_ROTATE
        if (dragging) { c.save(); c.concat(selDrag); ink.drawStrokes(c, sel); c.restore() }
        // Frame and handles follow the drag matrix, so the frame turns along while rotating.
        val b = selBounds
        val lift = ROTATE_DP * resources.displayMetrics.density / scale
        val h = floatArrayOf(b.right, b.bottom, b.centerX(), b.top, b.centerX(), b.top - lift)
        val frame = Path().apply { addRect(b, Path.Direction.CW); moveTo(h[2], h[3]); lineTo(h[4], h[5]) }
        if (dragging) { frame.transform(selDrag); selDrag.mapPoints(h) }
        c.drawPath(frame, dash)
        c.drawCircle(h[0], h[1], 9f / scale, handlePaint)
        c.drawCircle(h[4], h[5], 9f / scale, handlePaint)
    }

    fun clearSelection() {
        if (sel.isEmpty() && selPage < 0) return
        sel = emptyList(); selPage = -1
        invalidate()
        onSelection(false)
    }

    private fun boundsOf(list: List<Stroke>) = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE).apply {
        for (s in list) union(s.bounds[0], s.bounds[1], s.bounds[2], s.bounds[3])
    }

    /** Strokes with most of their points inside the lasso polygon. */
    private fun selectInLasso(page: Page) {
        val poly = lassoXY.toFloatArray()
        sel = if (poly.size < 6) emptyList() else page.strokes.filter { s ->
            var inside = 0
            for (i in 0 until s.count) if (insidePolygon(poly, s.pts[3 * i], s.pts[3 * i + 1])) inside++
            inside >= LASSO_INSIDE * s.count
        }
        if (sel.isEmpty()) { selPage = -1; onSelection(false) } else { selBounds.set(boundsOf(sel)); onSelection(true) }
        lassoPath.rewind(); lassoXY.clear()
        invalidate()
    }

    private fun insidePolygon(xy: FloatArray, x: Float, y: Float): Boolean {
        var inside = false
        var j = xy.size / 2 - 1
        for (i in 0 until xy.size / 2) {
            val xi = xy[2 * i]; val yi = xy[2 * i + 1]; val xj = xy[2 * j]; val yj = xy[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }

    /** Replaces each selected stroke with change(it) (null = delete), as one undo step. */
    private fun editSelection(change: (Stroke) -> Stroke?) {
        val page = notebook?.pages?.getOrNull(selPage) ?: return
        val before = page.strokes.toList()
        val selected = sel.toHashSet()
        val next = ArrayList<Stroke>()
        val after = before.mapNotNull { s -> if (s in selected) change(s)?.also { next += it } else s }
        page.strokes.clear(); page.strokes.addAll(after)
        sel = next
        if (sel.isEmpty()) { selPage = -1; onSelection(false) } else selBounds.set(boundsOf(sel))
        push(Replace(page, before, after))
    }

    fun deleteSelection() = editSelection { null }
    fun recolorSelection(color: Int) = editSelection { Stroke(it.tool, color, it.width, it.pts) }

    fun duplicateSelection() {
        val page = notebook?.pages?.getOrNull(selPage) ?: return
        val before = page.strokes.toList()
        val copies = sel.map { transformed(it, Matrix().apply { setTranslate(24f, 24f) }, 1f) }
        page.strokes.addAll(copies)
        sel = copies; selBounds.set(boundsOf(sel))
        push(Replace(page, before, page.strokes.toList()))
    }

    private fun transformed(s: Stroke, m: Matrix, widthScale: Float): Stroke {
        val xy = FloatArray(s.count * 2) { s.pts[3 * (it / 2) + it % 2] }
        m.mapPoints(xy)
        val pts = FloatArray(s.pts.size) { j -> if (j % 3 == 2) s.pts[j] else xy[2 * (j / 3) + j % 3] }
        return Stroke(s.tool, s.color, s.width * widthScale, pts)
    }

    private fun startDrag(how: Mode) {
        val page = notebook!!.pages[selPage]
        dragBefore = page.strokes.toList()
        val selected = sel.toHashSet()
        page.strokes.removeAll { it in selected }
        page.version++
        selDrag.reset()
        mode = how
    }

    private fun dragTo(x: Float, y: Float) {
        tmp[0] = x; tmp[1] = y; toPage.mapPoints(tmp)
        val dx = tmp[0] - dragStartX; val dy = tmp[1] - dragStartY
        selDrag.reset()
        if (mode == Mode.SEL_MOVE) selDrag.setTranslate(dx, dy)
        else if (mode == Mode.SEL_ROTATE) {
            val cx = selBounds.centerX(); val cy = selBounds.centerY()
            val a = atan2(tmp[1] - cy, tmp[0] - cx) - atan2(dragStartY - cy, dragStartX - cx)
            selDrag.setRotate(Math.toDegrees(a.toDouble()).toFloat(), cx, cy)
        } else {
            val w = max(selBounds.width(), 1f); val h = max(selBounds.height(), 1f)
            val f = max((w + dx) / w, (h + dy) / h).coerceIn(0.1f, 10f)
            selDrag.setScale(f, f, selBounds.left, selBounds.top)
        }
        invalidate()
    }

    private fun endDrag(cancel: Boolean) {
        val page = notebook!!.pages[selPage]
        page.strokes.clear(); page.strokes.addAll(dragBefore); page.version++
        if (cancel || selDrag.isIdentity) { invalidate(); return }
        val m = Matrix(selDrag)
        val f = m.mapRadius(1f) // width factor: 1 for move and rotate
        mode = Mode.NONE // editSelection draws the result without the drag matrix
        editSelection { transformed(it, m, f) }
    }

    // ---- input ----
    private var stylusSeen = false
    private var mode = Mode.NONE
    private enum class Mode { NONE, WRITE, ERASE, PAN, PINCH, IGNORE, LASSO, SEL_MOVE, SEL_SCALE, SEL_ROTATE, ITEM_TAP, ITEM_MOVE, ITEM_SCALE }
    private var pageIndex = -1
    private var pts = FloatArray(3 * 512)
    private var n = 0
    private var lastP = 0f
    private val toPage = Matrix()
    private val tmp = FloatArray(2)
    private var beforeErase: List<Stroke> = emptyList() // the page's strokes when the erase gesture started
    private var lastX = 0f
    private var lastY = 0f
    private var pinchDist = 0f
    private var pinchX = 0f
    private var pinchY = 0f
    private var maxPointers = 0
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var pinched = false // this gesture had a two-finger part (only then a tap undoes)
    private var velocity: VelocityTracker? = null
    private val scroller = OverScroller(context)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val nb = notebook ?: return false
        val type = e.getToolType(e.actionIndex)
        val pen = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
        if (pen) stylusSeen = true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                requestUnbufferedDispatch(e)
                maxPointers = 1; downTime = e.eventTime; downX = e.x; downY = e.y; moved = false; pinched = false
                lastX = e.x; lastY = e.y
                val writes = pen || !stylusSeen
                val erase = eraser || type == MotionEvent.TOOL_TYPE_ERASER ||
                    (pen && e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY) != 0)
                mode = when {
                    !writes -> Mode.PAN.also { velocity = VelocityTracker.obtain().apply { addMovement(e) } }
                    selectionHit(e.x, e.y) != null -> {
                        val how = selectionHit(e.x, e.y)!!
                        pageIndex = selPage
                        pageMatrix(pageIndex).invert(toPage)
                        tmp[0] = e.x; tmp[1] = e.y; toPage.mapPoints(tmp)
                        dragStartX = tmp[0]; dragStartY = tmp[1]
                        startDrag(how)
                        mode
                    }
                    else -> {
                        clearSelection()
                        pageIndex = pageAt(e.y)
                        pageMatrix(pageIndex).invert(toPage)
                        when {
                            erase -> { beforeErase = nb.pages[pageIndex].strokes.toList(); eraseAt(nb, e.x, e.y); Mode.ERASE }
                            lasso -> { selPage = pageIndex; mode = Mode.LASSO; lassoTo(e.x, e.y); Mode.LASSO }
                            textTool -> {
                                tmp[0] = e.x; tmp[1] = e.y; toPage.mapPoints(tmp)
                                dragStartX = tmp[0]; dragStartY = tmp[1]
                                val page = nb.pages[pageIndex]
                                // A corner handle sits on the item's edge, half outside: look for handles first.
                                val handle = page.items.lastOrNull { onItemHandle(it, tmp[0], tmp[1]) }
                                dragItem = handle ?: itemAt(page, tmp[0], tmp[1]); lastMoved = null
                                itemsBefore = page.items.toList()
                                if (handle != null) Mode.ITEM_SCALE else Mode.ITEM_TAP // ITEM_TAP becomes ITEM_MOVE once it moves
                            }
                            else -> { startStroke(e, pen); Mode.WRITE }
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = max(maxPointers, e.pointerCount)
                when (mode) {
                    // A finger that started writing (no pen yet) becomes a pinch; the pen keeps writing.
                    Mode.WRITE, Mode.ERASE, Mode.LASSO, Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE,
                    Mode.ITEM_TAP, Mode.ITEM_MOVE, Mode.ITEM_SCALE -> if (!isPen(e, 0)) { cancelAction(); startPinch(e) }
                    Mode.PAN, Mode.NONE -> startPinch(e)
                    Mode.PINCH -> startPinch(e)
                    Mode.IGNORE -> {}
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(e.x - downX, e.y - downY) > TAP_SLOP_PX) moved = true
                when (mode) {
                    Mode.WRITE -> moveStroke(e)
                    Mode.ERASE -> {
                        for (h in 0 until e.historySize) eraseAt(nb, e.getHistoricalX(0, h), e.getHistoricalY(0, h))
                        eraseAt(nb, e.x, e.y)
                    }
                    Mode.PAN -> {
                        velocity?.addMovement(e)
                        scrollX0 += e.x - lastX; scrollY0 += e.y - lastY
                        lastX = e.x; lastY = e.y
                        clampScroll(); invalidate()
                    }
                    Mode.PINCH -> if (e.pointerCount >= 2) movePinch(e)
                    Mode.LASSO -> { for (h in 0 until e.historySize) lassoTo(e.getHistoricalX(0, h), e.getHistoricalY(0, h)); lassoTo(e.x, e.y) }
                    Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE -> dragTo(e.x, e.y)
                    Mode.ITEM_TAP -> if (moved && dragItem != null) { mode = Mode.ITEM_MOVE; dragItemTo(e.x, e.y) }
                    Mode.ITEM_MOVE, Mode.ITEM_SCALE -> dragItemTo(e.x, e.y)
                    else -> {}
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.PINCH) {
                    // Rest of the gesture is ignored, so lifting fingers one by one does not pan or write.
                    mode = Mode.IGNORE
                }
            }
            MotionEvent.ACTION_UP -> {
                when (mode) {
                    Mode.WRITE -> if (e.flags and MotionEvent.FLAG_CANCELED == 0) finishStroke(nb, e) else cancelAction()
                    Mode.ERASE -> {
                        val page = nb.pages[pageIndex]
                        if (page.strokes != beforeErase) push(Replace(page, beforeErase, page.strokes.toList()))
                    }
                    Mode.LASSO -> selectInLasso(nb.pages[pageIndex])
                    Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE -> endDrag(cancel = false)
                    Mode.ITEM_TAP -> if (!moved) onItemTap(pageIndex, dragItem, dragStartX, dragStartY)
                    Mode.ITEM_MOVE, Mode.ITEM_SCALE -> {
                        val page = nb.pages[pageIndex]
                        if (page.items != itemsBefore) push(Items(page, itemsBefore, page.items.toList()))
                    }
                    Mode.PAN -> velocity?.let { v ->
                        v.addMovement(e); v.computeCurrentVelocity(1000)
                        fling(v.xVelocity, v.yVelocity)
                    }
                    else -> {}
                }
                // Quick tap with two or three fingers: undo / redo
                if (pinched && !moved && maxPointers in 2..3 && e.eventTime - downTime < TAP_MS) {
                    if (maxPointers == 2) undo() else redo()
                    onNote(if (maxPointers == 2) "Rückgängig" else "Wiederholt")
                }
                velocity?.recycle(); velocity = null
                mode = Mode.NONE
            }
            MotionEvent.ACTION_CANCEL -> { cancelAction(); mode = Mode.NONE }
        }
        return true
    }

    /** What a touch at (x, y) does to the selection: scale/rotate handle, move (inside), or null (outside). */
    private fun selectionHit(x: Float, y: Float): Mode? {
        if (sel.isEmpty()) return null
        val r = RectF(selBounds); pageMatrix(selPage).mapRect(r)
        val d = resources.displayMetrics.density
        return when {
            hypot(x - r.right, y - r.bottom) <= HANDLE_DP * d -> Mode.SEL_SCALE
            hypot(x - r.centerX(), y - (r.top - ROTATE_DP * d)) <= HANDLE_DP * d -> Mode.SEL_ROTATE
            r.contains(x, y) -> Mode.SEL_MOVE
            else -> null
        }
    }

    private fun lassoTo(x: Float, y: Float) {
        tmp[0] = x; tmp[1] = y; toPage.mapPoints(tmp)
        if (lassoXY.isEmpty()) lassoPath.moveTo(tmp[0], tmp[1]) else lassoPath.lineTo(tmp[0], tmp[1])
        lassoXY += tmp[0]; lassoXY += tmp[1]
        invalidate()
    }

    private fun isPen(e: MotionEvent, i: Int) = e.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }

    private fun pageAt(y: Float): Int {
        val n = notebook?.pages?.size ?: 1
        return ((y - scrollY0) / scale / (PAGE_H + PAGE_GAP)).toInt().coerceIn(0, n - 1)
    }

    private fun startStroke(e: MotionEvent, pen: Boolean) {
        n = 0
        shaped = false
        holdX = e.x; holdY = e.y
        postDelayed(holdToShape, SHAPE_HOLD_MS)
        lastP = if (pen) e.pressure else FINGER_PRESSURE
        val w = if (tool == Tool.HIGHLIGHTER) Ink.HIGHLIGHTER_WIDTH else size
        wet.begin(tool, color, w, pageMatrix(pageIndex), bounded = !endless)
        addPoint(e.x, e.y, lastP)
        wet.add(pts, 1)
    }

    private var shaped = false
    private var holdX = 0f
    private var holdY = 0f
    private val holdToShape = Runnable {
        if (mode != Mode.WRITE || shaped) return@Runnable
        val shape = Shapes.recognize(pts, n) ?: return@Runnable
        shaped = true
        n = shape.size / 3
        if (pts.size < shape.size) pts = pts.copyOf(shape.size)
        System.arraycopy(shape, 0, pts, 0, shape.size)
        wet.replace(pts, n)
    }

    private fun moveStroke(e: MotionEvent) {
        if (shaped) return // the shape stays as recognized until the pen lifts
        if (hypot(e.x - holdX, e.y - holdY) > HOLD_SLOP_PX) {
            holdX = e.x; holdY = e.y
            removeCallbacks(holdToShape)
            postDelayed(holdToShape, SHAPE_HOLD_MS)
        }
        val pen = isPen(e, 0)
        val start = n
        for (h in 0 until e.historySize) addPoint(e.getHistoricalX(0, h), e.getHistoricalY(0, h), if (pen) e.getHistoricalPressure(0, h) else FINGER_PRESSURE)
        addPoint(e.x, e.y, if (pen) e.pressure else FINGER_PRESSURE)
        if (n > start) wet.add(pts.copyOfRange(start * 3, n * 3), n - start)
    }

    private fun addPoint(x: Float, y: Float, pressure: Float) {
        tmp[0] = x; tmp[1] = y
        toPage.mapPoints(tmp)
        // Skip points closer than ~a quarter screen pixel: they add nothing but file size.
        if (n > 0 && hypot(tmp[0] - pts[3 * n - 3], tmp[1] - pts[3 * n - 2]) < 0.25f / scale) return
        val p = PRESSURE_SMOOTHING * lastP + (1 - PRESSURE_SMOOTHING) * pressure
        lastP = p
        if (pts.size < (n + 1) * 3) pts = pts.copyOf(pts.size * 2)
        pts[3 * n] = tmp[0]; pts[3 * n + 1] = tmp[1]; pts[3 * n + 2] = p
        n++
    }

    private fun finishStroke(nb: Notebook, e: MotionEvent) {
        removeCallbacks(holdToShape)
        moveStroke(e)
        val w = if (tool == Tool.HIGHLIGHTER) Ink.HIGHLIGHTER_WIDTH else size
        val s = Stroke(tool, color, w, pts.copyOf(n * 3))
        val page = nb.pages[pageIndex]
        page.strokes.add(s)
        push(Add(page, s)) // invalidates: the page shows the stroke in the same frame the overlay leaves
        wet.end()
    }

    private fun eraseAt(nb: Notebook, x: Float, y: Float) {
        tmp[0] = x; tmp[1] = y
        toPage.mapPoints(tmp)
        val page = nb.pages[pageIndex]
        val r = ERASER_RADIUS_PX / scale
        var hit = false
        var i = page.strokes.size - 1
        while (i >= 0) {
            val s = page.strokes[i]
            if (s.hits(tmp[0], tmp[1], r)) {
                page.strokes.removeAt(i)
                if (partialErase) page.strokes.addAll(i, s.cut(tmp[0], tmp[1], r))
                hit = true
            }
            i--
        }
        if (hit) { page.version++; invalidate() }
    }

    /** Drops the running stroke or erase (palm, second finger). */
    private fun cancelAction() {
        removeCallbacks(holdToShape)
        if (mode == Mode.WRITE) wet.end()
        if (mode == Mode.LASSO) { lassoPath.rewind(); lassoXY.clear(); selPage = -1; invalidate() }
        if (mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE || mode == Mode.SEL_ROTATE) endDrag(cancel = true)
        if (mode == Mode.ITEM_MOVE || mode == Mode.ITEM_SCALE) notebook!!.pages[pageIndex].run {
            items.clear(); items.addAll(itemsBefore); version++; invalidate()
        }
        if (mode == Mode.ERASE) {
            val page = notebook!!.pages[pageIndex]
            if (page.strokes != beforeErase) {
                page.strokes.clear(); page.strokes.addAll(beforeErase)
                page.version++
                invalidate()
            }
        }
        mode = Mode.NONE
    }

    private fun startPinch(e: MotionEvent) {
        if (e.pointerCount < 2) return
        mode = Mode.PINCH
        pinched = true
        pinchDist = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        pinchX = (e.getX(0) + e.getX(1)) / 2
        pinchY = (e.getY(0) + e.getY(1)) / 2
    }

    private fun movePinch(e: MotionEvent) {
        val d = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        val cx = (e.getX(0) + e.getX(1)) / 2
        val cy = (e.getY(0) + e.getY(1)) / 2
        if (abs(d - pinchDist) > 2f || hypot(cx - pinchX, cy - pinchY) > 2f) moved = true
        val fit = fitScale()
        val newScale = (scale * d / max(pinchDist, 1f)).coerceIn(fit * (if (endless) CANVAS_MIN_ZOOM else MIN_ZOOM), fit * MAX_ZOOM)
        val f = newScale / scale
        // Zoom around the old center, then follow the center's movement
        scrollX0 = pinchX - (pinchX - scrollX0) * f + (cx - pinchX)
        scrollY0 = pinchY - (pinchY - scrollY0) * f + (cy - pinchY)
        scale = newScale
        pinchDist = d; pinchX = cx; pinchY = cy
        clampScroll()
        invalidate()
    }

    private fun fling(vx: Float, vy: Float) {
        if (endless) {
            val lim = (CANVAS_LIMIT * scale).toInt()
            scroller.fling(scrollX0.toInt(), scrollY0.toInt(), vx.toInt(), vy.toInt(), width - lim, lim, height - lim, lim)
            postInvalidateOnAnimation()
            return
        }
        val cw = PAGE_W * scale; val ch = contentHeight() * scale; val pad = PAGE_GAP * scale
        scroller.fling(scrollX0.toInt(), scrollY0.toInt(), vx.toInt(), vy.toInt(),
            min(width - cw - pad, pad).toInt(), max(width - cw - pad, pad).toInt(),
            min(height - ch - pad, pad).toInt(), pad.toInt())
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollX0 = scroller.currX.toFloat(); scrollY0 = scroller.currY.toFloat()
            clampScroll()
            postInvalidateOnAnimation()
        }
    }

    /** Page number (1-based) at the middle of the screen, for the title. */
    fun currentPage(): Int = pageAt(height / 2f) + 1

}
