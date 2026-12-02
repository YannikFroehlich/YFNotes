package de.yfserver.notes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderNode
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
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
    var color = Ink.COLORS[0]
    var size = Ink.WIDTHS[1] // pen and ballpoint width in page units

    var onChange: () -> Unit = {}  // undo/redo state or tool changed
    var onEdit: () -> Unit = {}    // the notebook changed (autosave)
    var onNote: (String) -> Unit = {}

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
    private val undo = ArrayList<Op>()
    private val redo = ArrayList<Op>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun undo() { undo.removeLastOrNull()?.let { revert(it); redo.add(it); edited(it) } }
    fun redo() { redo.removeLastOrNull()?.let { perform(it); undo.add(it); edited(it) } }

    private fun perform(op: Op) = when (op) {
        is Add -> op.page.strokes.add(op.stroke)
        is Erase -> op.removed.asReversed().forEach { (i, _) -> op.page.strokes.removeAt(i) }.let { true }
    }

    private fun revert(op: Op) = when (op) {
        is Add -> op.page.strokes.remove(op.stroke)
        is Erase -> op.removed.forEach { (i, s) -> op.page.strokes.add(i, s) }.let { true }
    }

    private fun push(op: Op) {
        undo.add(op)
        redo.clear()
        edited(op)
    }

    private fun edited(op: Op) {
        val page = when (op) { is Add -> op.page; is Erase -> op.page }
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
            else { ink.drawPaper(canvas, nb.paper); ink.drawStrokes(canvas, page.strokes) }
            canvas.restore()
        }
    }

    private fun node(page: Page, paper: Paper): RenderNode {
        val cached = nodes[page.id]
        if (cached != null && cached.second == page.version) return cached.first
        val node = cached?.first ?: RenderNode("page").apply { setPosition(0, 0, PAGE_W.toInt(), PAGE_H.toInt()); clipToBounds = true }
        val c = node.beginRecording()
        ink.drawPaper(c, paper)
        ink.drawStrokes(c, page.strokes)
        node.endRecording()
        nodes[page.id] = node to page.version
        return node
    }

    /** Paper changed for the whole notebook. */
    fun paperChanged() { nodes.clear(); invalidate() }

    // ---- input ----
    private var stylusSeen = false
    private var mode = Mode.NONE
    private enum class Mode { NONE, WRITE, ERASE, PAN, PINCH, IGNORE }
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
                    else -> {
                        pageIndex = pageAt(e.y)
                        pageMatrix(pageIndex).invert(toPage)
                        if (erase) { beforeErase = nb.pages[pageIndex].strokes.toList(); eraseAt(nb, e.x, e.y); Mode.ERASE }
                        else { startStroke(e, pen); Mode.WRITE }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = max(maxPointers, e.pointerCount)
                when (mode) {
                    // A finger that started writing (no pen yet) becomes a pinch; the pen keeps writing.
                    Mode.WRITE, Mode.ERASE -> if (!isPen(e, 0)) { cancelAction(); startPinch(e) }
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

    private fun isPen(e: MotionEvent, i: Int) = e.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }

    private fun pageAt(y: Float): Int {
        val n = notebook?.pages?.size ?: 1
        return ((y - scrollY0) / scale / (PAGE_H + PAGE_GAP)).toInt().coerceIn(0, n - 1)
    }

    private fun startStroke(e: MotionEvent, pen: Boolean) {
        n = 0
        lastP = if (pen) e.pressure else FINGER_PRESSURE
        val w = if (tool == Tool.HIGHLIGHTER) Ink.HIGHLIGHTER_WIDTH else size
        wet.begin(tool, color, w, pageMatrix(pageIndex))
        addPoint(e.x, e.y, lastP)
        wet.add(pts, 1)
    }

    private fun moveStroke(e: MotionEvent) {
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
        if (mode == Mode.WRITE) wet.end()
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
