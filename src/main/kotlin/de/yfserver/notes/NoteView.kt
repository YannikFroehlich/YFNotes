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
private const val LASSO_INSIDE = 0.6f        // share of a stroke's points inside the lasso to select it

/**
 * The notebook in pages mode: A4 pages below each other, scrolled and zoomed with fingers, written on with the pen.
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
        set(v) { field = v; nodes.clear(); undo.clear(); redo.clear(); fitWidth(); invalidate(); onChange() }

    var tool = Tool.PEN
    var eraser = false
    var lasso = false
    var onSelection: (Boolean) -> Unit = {} // a lasso selection appeared or went away (action bar)
    var color = Ink.COLORS[0]
    var size = Ink.WIDTHS[1] // pen and ballpoint width in page units

    var onChange: () -> Unit = {}  // undo/redo state or tool changed
    var onEdit: () -> Unit = {}    // the notebook changed (autosave)
    var onNote: (String) -> Unit = {}
    /** Where a page's PDF background lives (set by the activity: the notebook's pdf/ folder). */
    var pdfFile: (String) -> File = { File(it) }

    private var scale = 1f
    private var scrollX0 = 0f // screen x of page x = 0
    private var scrollY0 = 0f // screen y of the top of page 0
    private val ink = Ink()
    private val nodes = HashMap<Long, Pair<RenderNode, Int>>()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22000000 }

    // ---- undo ----
    private sealed interface Op
    private class Add(val page: Page, val stroke: Stroke) : Op
    private class Erase(val page: Page, val removed: List<Pair<Int, Stroke>>) : Op // index in the list before
    private class Replace(val page: Page, val before: List<Stroke>, val after: List<Stroke>) : Op // lasso edits
    private val undo = ArrayList<Op>()
    private val redo = ArrayList<Op>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun undo() { undo.removeLastOrNull()?.let { clearSelection(); revert(it); redo.add(it); edited(it) } }
    fun redo() { redo.removeLastOrNull()?.let { clearSelection(); perform(it); undo.add(it); edited(it) } }

    private fun perform(op: Op) = when (op) {
        is Add -> op.page.strokes.add(op.stroke)
        is Erase -> op.removed.asReversed().forEach { (i, _) -> op.page.strokes.removeAt(i) }.let { true }
        is Replace -> op.page.strokes.run { clear(); addAll(op.after) }
    }

    private fun revert(op: Op) = when (op) {
        is Add -> op.page.strokes.remove(op.stroke)
        is Erase -> op.removed.forEach { (i, s) -> op.page.strokes.add(i, s) }.let { true }
        is Replace -> op.page.strokes.run { clear(); addAll(op.before) }
    }

    private fun push(op: Op) {
        undo.add(op)
        redo.clear()
        edited(op)
    }

    private fun edited(op: Op) {
        val page = when (op) { is Add -> op.page; is Erase -> op.page; is Replace -> op.page }
        page.version++
        notebook?.modified = System.currentTimeMillis()
        invalidate()
        onEdit()
        onChange()
    }

    fun addPage() {
        val nb = notebook ?: return
        nb.pages.add(Page(System.currentTimeMillis()))
        nb.modified = System.currentTimeMillis()
        onEdit()
        // Scroll so the new page is in view
        scrollY0 = min(scrollY0, height - pageTop(nb.pages.size - 1) * scale - (PAGE_H * scale).coerceAtMost(height * 0.8f))
        clampScroll()
        invalidate()
        onNote("Seite ${nb.pages.size} hinzugefügt")
    }

    // ---- layout ----
    private fun pageTop(i: Int) = i * (PAGE_H + PAGE_GAP)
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
            canvas.restore()
        }
    }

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
        ink.drawStrokes(c, page.strokes)
    }

    // PDF backgrounds: rendered on a background thread at a fixed resolution and kept in a memory cache; a page
    // records again once its background is there.
    // ponytail: one fixed resolution (Pdf.RENDER_W), soft beyond ~2x zoom; render per zoom level if that bothers.
    private val pdfCache = object : LruCache<String, Bitmap>(96 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pdfPool = Executors.newSingleThreadExecutor()
    private val pdfPending = HashSet<String>()

    private fun background(page: Page): Bitmap? {
        val name = page.pdf ?: return null
        val key = "$name#${page.pdfPage}"
        pdfCache.get(key)?.let { return it }
        if (pdfPending.add(key)) {
            val file = pdfFile(name)
            val index = page.pdfPage
            pdfPool.execute {
                val bmp = try { Pdf.render(file, index) } catch (e: Throwable) { null }
                post {
                    pdfPending.remove(key)
                    if (bmp != null) { pdfCache.put(key, bmp); nodes.remove(page.id); invalidate() }
                }
            }
        }
        return null
    }

    /** Paper changed for the whole notebook. */
    fun paperChanged() { nodes.clear(); invalidate() }

    // ---- lasso selection ----
    // The selected strokes stay in the page; while they are dragged they are taken out of it and drawn here with
    // the drag matrix, and on release one Replace op swaps the page's list (undo puts the old list back).
    private var selPage = -1
    private var sel: List<Stroke> = emptyList()
    private val selBounds = RectF()       // page coordinates
    private val selDrag = Matrix()        // while moving/scaling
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
        val dragging = mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE
        if (dragging) { c.save(); c.concat(selDrag); ink.drawStrokes(c, sel); c.restore() }
        val r = RectF(selBounds)
        if (dragging) selDrag.mapRect(r)
        c.drawRect(r, dash)
        c.drawCircle(r.right, r.bottom, 9f / scale, handlePaint)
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

    private fun startDrag(scaling: Boolean) {
        val page = notebook!!.pages[selPage]
        dragBefore = page.strokes.toList()
        val selected = sel.toHashSet()
        page.strokes.removeAll { it in selected }
        page.version++
        selDrag.reset()
        mode = if (scaling) Mode.SEL_SCALE else Mode.SEL_MOVE
    }

    private fun dragTo(x: Float, y: Float) {
        tmp[0] = x; tmp[1] = y; toPage.mapPoints(tmp)
        val dx = tmp[0] - dragStartX; val dy = tmp[1] - dragStartY
        selDrag.reset()
        if (mode == Mode.SEL_MOVE) selDrag.setTranslate(dx, dy)
        else {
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
        val v = FloatArray(9); selDrag.getValues(v)
        val m = Matrix(selDrag)
        val f = v[Matrix.MSCALE_X]
        mode = Mode.NONE // editSelection draws the result without the drag matrix
        editSelection { transformed(it, m, f) }
    }

    // ---- input ----
    private var stylusSeen = false
    private var mode = Mode.NONE
    private enum class Mode { NONE, WRITE, ERASE, PAN, PINCH, IGNORE, LASSO, SEL_MOVE, SEL_SCALE }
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
                        val scaling = selectionHit(e.x, e.y) == true
                        pageIndex = selPage
                        pageMatrix(pageIndex).invert(toPage)
                        tmp[0] = e.x; tmp[1] = e.y; toPage.mapPoints(tmp)
                        dragStartX = tmp[0]; dragStartY = tmp[1]
                        startDrag(scaling)
                        mode
                    }
                    else -> {
                        clearSelection()
                        pageIndex = pageAt(e.y)
                        pageMatrix(pageIndex).invert(toPage)
                        when {
                            erase -> { beforeErase = nb.pages[pageIndex].strokes.toList(); eraseAt(nb, e.x, e.y); Mode.ERASE }
                            lasso -> { selPage = pageIndex; mode = Mode.LASSO; lassoTo(e.x, e.y); Mode.LASSO }
                            else -> { startStroke(e, pen); Mode.WRITE }
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = max(maxPointers, e.pointerCount)
                when (mode) {
                    // A finger that started writing (no pen yet) becomes a pinch; the pen keeps writing.
                    Mode.WRITE, Mode.ERASE, Mode.LASSO, Mode.SEL_MOVE, Mode.SEL_SCALE -> if (!isPen(e, 0)) { cancelAction(); startPinch(e) }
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
                    Mode.SEL_MOVE, Mode.SEL_SCALE -> dragTo(e.x, e.y)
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
                        val left = nb.pages[pageIndex].strokes.toHashSet()
                        val removed = beforeErase.withIndex().filter { it.value !in left }.map { it.index to it.value }
                        if (removed.isNotEmpty()) push(Erase(nb.pages[pageIndex], removed))
                    }
                    Mode.LASSO -> selectInLasso(nb.pages[pageIndex])
                    Mode.SEL_MOVE, Mode.SEL_SCALE -> endDrag(cancel = false)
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

    /** null = not on the selection, true = on the scale handle, false = inside (move). */
    private fun selectionHit(x: Float, y: Float): Boolean? {
        if (sel.isEmpty()) return null
        val r = RectF(selBounds); pageMatrix(selPage).mapRect(r)
        if (hypot(x - r.right, y - r.bottom) <= HANDLE_DP * resources.displayMetrics.density) return true
        return if (r.contains(x, y)) false else null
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
        wet.begin(tool, color, w, pageMatrix(pageIndex))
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
        if (mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE) endDrag(cancel = true)
        if (mode == Mode.ERASE) {
            val page = notebook!!.pages[pageIndex]
            if (page.strokes.size != beforeErase.size) {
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
        val newScale = (scale * d / max(pinchDist, 1f)).coerceIn(fit * MIN_ZOOM, fit * MAX_ZOOM)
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
