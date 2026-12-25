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
import androidx.input.motionprediction.MotionEventPredictor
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
private const val ERASER_RADIUS_DP = 14f      // on screen (dp)
private const val TAP_MS = 250L
private const val TAP_SLOP_PX = 24f
private const val MAX_ZOOM = 6f              // relative to "page fits the width"
private const val MIN_ZOOM = 0.5f
private const val SHAPE_HOLD_MS = 600L       // pen resting this long at the end of a stroke turns it into a shape
private const val HOLD_SLOP_PX = 10f
private const val HANDLE_DP = 22f            // touch radius of the selection's scale handle
private const val ROTATE_DP = 36f            // rotate handle: this far above the selection's top edge
private const val LASER_FADE_MS = 1000L          // laser trail fades out this long after the pen lifts
private const val LASER_COLOR = 0xFFFF1744.toInt()
private const val LASSO_INSIDE = 0.6f        // share of a stroke's points inside the lasso to select it
private const val THUMB_W = 240                // px width of a PDF page in the page overview
private const val TILE = 1024f               // endless canvas: tile side in page units
private const val CANVAS_MIN_ZOOM = 0.25f    // canvas zooms out further than pages (about 15 tiles in view)
private const val CANVAS_LIMIT = 200_000f    // canvas extent in each direction (50 m), keeps floats precise
// Samsung One UI sends custom MotionEvent actions when the S Pen side button is held while touching the screen.
private const val RULER_DP = 72f             // ruler thickness on screen
private const val RULER_SNAP_DP = 28f        // pen down this close to a ruler edge draws along it
private const val RULER_SNAP_DEG = 2f        // ruler angle snaps to multiples of 45 degrees within this
private const val DETAIL_DELAY_MS = 150L      // zoom/scroll rest before a PDF page is rendered sharp for the screen
private const val SAMSUNG_PEN_DOWN = 211
private const val SAMSUNG_PEN_UP = 212
private const val SAMSUNG_PEN_MOVE = 213
private const val SAMSUNG_PEN_CANCEL = 214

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
    /** Laser pointer: the pen draws a glowing line on the screen that fades out, nothing is saved. */
    var laser = false
    var textTool = false // tap: new text; drag an item: move it, its corner: resize; tap an item: edit
    /** Text tool tapped: on an item (edit it) or on free space (item null: new text at x, y in page units). */
    var onItemTap: (page: Int, item: Item?, x: Float, y: Float) -> Unit = { _, _, _, _ -> }
    var onSelection: (Boolean) -> Unit = {} // a lasso selection appeared or went away (action bar)
    var color = Ink.COLORS[0]
    var size = Ink.WIDTHS[1] // pen and ballpoint width in page units

    var onChange: () -> Unit = {}  // undo/redo state or tool changed
    var onEdit: () -> Unit = {}    // the notebook changed (autosave)
    var onNote: (String) -> Unit = {}
    var onViewport: () -> Unit = {} // visible page or zoom level changed
    var onPenButtonTap: () -> Unit = {} // short click on S Pen side button while hovering (without erasing)
    /** Ruler on the screen (not the page): fingers on it move and turn it, the pen draws straight along its edges. */
    /** Fingers only scroll and zoom, even before a pen was seen (phones without a stylus: switch to write). */
    var fingerScrolls = false
    var motionPrediction = true
    var pressureSmoothing = PRESSURE_SMOOTHING
    var fingerTapUndo = true
    var shapeRecognition = true
    var shapeHoldMs = SHAPE_HOLD_MS
    var eraserRadiusDp = ERASER_RADIUS_DP
    var showEraserCursor = true
    var rulerSnap = true
    var smoothLevel = SmoothLevel.MEDIUM

    /** Pages are shown on dark paper whatever their own color (setting, only while the system is dark). */
    private var darkMode = false
    private fun colorOf(nb: Notebook, page: Page) = nb.paperColorOf(page).shown(darkMode)
    /** Whether ink on [page] is drawn for dark paper. PDF backgrounds keep their own light paper. */
    private fun isDark(nb: Notebook, page: Page) = page.pdf == null && colorOf(nb, page).dark

    fun applySettings(s: Settings, darkMode: Boolean, resetEraserMode: Boolean = false) {
        fingerScrolls = s.fingerScrolls
        motionPrediction = s.motionPrediction
        pressureSmoothing = s.pressureSmoothing
        fingerTapUndo = s.fingerTapUndo
        shapeRecognition = s.shapeRecognition
        shapeHoldMs = s.shapeHoldMs
        if (resetEraserMode) partialErase = s.defaultPartialErase
        eraserRadiusDp = s.eraserRadiusDp
        showEraserCursor = s.showEraserCursor
        rulerSnap = s.rulerSnap
        smoothLevel = s.smoothLevel
        val renderChanged = ink.antiAliasing != s.antiAliasing || ink.strokeSmoothing != s.smoothLevel.curves || this.darkMode != darkMode
        this.darkMode = darkMode
        ink.antiAliasing = s.antiAliasing
        ink.strokeSmoothing = s.smoothLevel.curves
        wet.setRendering(s.antiAliasing, s.smoothLevel.curves)
        if (renderChanged) { nodes.clear(); tiles.clear() }
        invalidate()
    }
    var ruler = false
        set(v) {
            if (v && !field) { rulerX = width / 2f; rulerY = height / 2f; rulerRaw = 0f; rulerDeg = 0f }
            field = v; invalidate()
        }
    /** Where a page's PDF background lives (set by the activity: the notebook's pdf/ folder). */
    var pdfFile: (String) -> File = { File(it) }
    /** Where a picture lives (the notebook's img/ folder). */
    var imgFile: (String) -> File = { File(it) }
    private val imageCache = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val imgPool = Executors.newSingleThreadExecutor()
    private val imgPending = HashSet<String>()

    private fun cachedImage(name: String): Bitmap? {
        imageCache.get(name)?.let { return it }
        if (imgPending.add(name)) {
            val path = imgFile(name).path
            imgPool.execute {
                val bmp = try { android.graphics.BitmapFactory.decodeFile(path) } catch (_: Throwable) { null }
                post {
                    imgPending.remove(name)
                    if (bmp != null) {
                        imageCache.put(name, bmp)
                        nodes.clear()
                        tiles.clear()
                        invalidate()
                    }
                }
            }
        }
        return null
    }

    private var scale = 1f
    private var scrollX0 = 0f // screen x of page x = 0
    private var scrollY0 = 0f // screen y of the top of page 0
    private val ink = Ink().also { ink ->
        ink.images = ::cachedImage
    }
    private val nodes = HashMap<Long, Pair<RenderNode, Int>>()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22000000 }

    // ---- undo ----
    private sealed interface Op { val page: Page; val otherPage: Page? get() = null }
    private class Add(override val page: Page, val stroke: Stroke) : Op
    private class Replace(override val page: Page, val before: List<Stroke>, val after: List<Stroke>) : Op // erase, lasso edits
    private class Items(override val page: Page, val before: List<Item>, val after: List<Item>) : Op // text and pictures
    private class ReplaceBoth(
        override val page: Page,
        val strokesBefore: List<Stroke>, val strokesAfter: List<Stroke>,
        val itemsBefore: List<Item>, val itemsAfter: List<Item>,
    ) : Op
    private class MoveToPage(
        override val page: Page, override val otherPage: Page,
        val srcStrokesBefore: List<Stroke>, val srcStrokesAfter: List<Stroke>,
        val srcItemsBefore: List<Item>, val srcItemsAfter: List<Item>,
        val dstStrokesBefore: List<Stroke>, val dstStrokesAfter: List<Stroke>,
        val dstItemsBefore: List<Item>, val dstItemsAfter: List<Item>,
    ) : Op
    /** Pages inserted, moved or deleted: the whole page order before and after ([page] is just for [Op]). */
    private class Pages(override val page: Page, val before: List<Page>, val after: List<Page>) : Op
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
        is ReplaceBoth -> {
            op.page.strokes.run { clear(); addAll(op.strokesAfter) }
            op.page.items.run { clear(); addAll(op.itemsAfter) }
        }
        is MoveToPage -> {
            op.page.strokes.run { clear(); addAll(op.srcStrokesAfter) }
            op.page.items.run { clear(); addAll(op.srcItemsAfter) }
            op.otherPage.strokes.run { clear(); addAll(op.dstStrokesAfter) }
            op.otherPage.items.run { clear(); addAll(op.dstItemsAfter) }
        }
        is Pages -> setPages(op.after)
    }

    private fun revert(op: Op) = when (op) {
        is Add -> op.page.strokes.remove(op.stroke)
        is Replace -> op.page.strokes.run { clear(); addAll(op.before) }
        is Items -> op.page.items.run { clear(); addAll(op.before) }
        is ReplaceBoth -> {
            op.page.strokes.run { clear(); addAll(op.strokesBefore) }
            op.page.items.run { clear(); addAll(op.itemsBefore) }
        }
        is MoveToPage -> {
            op.page.strokes.run { clear(); addAll(op.srcStrokesBefore) }
            op.page.items.run { clear(); addAll(op.srcItemsBefore) }
            op.otherPage.strokes.run { clear(); addAll(op.dstStrokesBefore) }
            op.otherPage.items.run { clear(); addAll(op.dstItemsBefore) }
        }
        is Pages -> setPages(op.before)
    }

    /** Undo/redo of a page change. A page that comes back gets a new version, so the store writes its file again. */
    private fun setPages(list: List<Page>) {
        val nb = notebook ?: return
        val had = nb.pages.toHashSet()
        nb.pages.clear(); nb.pages.addAll(list)
        for (p in list) if (p !in had) p.version++
        nb.pages[0].version++ // the first page may be another one now: new library thumbnail
        clampScroll()
    }

    private fun push(op: Op) {
        undo.add(op)
        redo.clear()
        edited(op)
    }

    private fun edited(op: Op) {
        op.page.version++
        op.otherPage?.let { it.version++ }
        notebook?.modified = System.currentTimeMillis()
        invalidate()
        onEdit()
        onChange()
    }

    fun addPage() {
        val nb = notebook ?: return
        insertPage(nb.pages.size)
        // Scroll so the new page is in view above the bottom toolbar
        val free = (height - insetTop - insetBottom).coerceAtLeast(1f)
        scrollY0 = min(scrollY0, height - insetBottom - pageTop(nb.pages.size - 1) * scale - (PAGE_H * scale).coerceAtMost(free * 0.8f))
        clampScroll()
        invalidate()
        onNote("Seite ${nb.pages.size} hinzugefügt")
    }

    // Page changes are undo steps that swap the whole page list. Ops keep their Page, not an index, so undo still
    // works after pages moved, and a deleted page keeps its ops for when its deletion is undone.
    fun insertPage(at: Int) = changePages { pages ->
        val id = max(System.currentTimeMillis(), (pages.maxOfOrNull { it.id } ?: 0) + 1) // unique even when fast
        pages.add(at, Page(id))
    }

    fun movePage(from: Int, to: Int) = changePages { pages ->
        if (to in pages.indices && from != to) pages.add(to, pages.removeAt(from))
    }

    /** [count] new pages at the end with the pages of [file] (notebook's pdf/ folder) as background; one undo step. */
    fun appendPdfPages(file: String, count: Int) = changePages { pages ->
        var id = max(System.currentTimeMillis(), (pages.maxOfOrNull { it.id } ?: 0) + 1)
        for (i in 0 until count) pages += Page(id++).apply { pdf = file; pdfPage = i }
    }

    fun deletePage(i: Int) = changePages { pages -> if (pages.size > 1 && i in pages.indices) pages.removeAt(i) }

    private fun changePages(change: (MutableList<Page>) -> Unit) {
        val nb = notebook ?: return
        val before = nb.pages.toList()
        change(nb.pages)
        if (nb.pages == before) return
        clearSelection()
        nb.pages[0].version++
        clampScroll()
        push(Pages(nb.pages[0], before, nb.pages.toList()))
    }

    /** Scrolls so page i's top is just below the toolbar. */
    fun showPage(i: Int) {
        scroller.forceFinished(true)
        scrollY0 = insetTop + PAGE_GAP * scale - pageTop(i) * scale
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
            val pc = colorOf(nb, page)
            if (c.isHardwareAccelerated) {
                val n = node(page, nb.paperOf(page), pc)
                if (n.hasDisplayList()) c.drawRenderNode(n) else drawPage(c, page, nb.paperOf(page), pc)
            } else drawPage(c, page, nb.paperOf(page), pc)
            return
        }
        ink.drawPaper(c, Paper.BLANK)
        pdfBitmap(page, THUMB_W, thumbCache, thumbPool) { v.invalidate() }?.let { Pdf.draw(c, it) }
        ink.drawStrokes(c, page.strokes)
    }

    // ---- layout ----
    private val endless get() = notebook?.canvas == true
    private fun pageTop(i: Int) = if (endless) 0f else i * (PAGE_H + PAGE_GAP)
    private fun fitRatio(w: Int) = if (w / resources.displayMetrics.density < 520f) 0.96f else 0.92f
    private fun fitScale() = if (width > 0) width * fitRatio(width) / PAGE_W else 1f
    private fun contentHeight() = (notebook?.pages?.size ?: 1) * (PAGE_H + PAGE_GAP) - PAGE_GAP

    // Screen space covered by the floating bars (px): pages are laid out and centered between them.
    private var insetTop = 0f
    private var insetBottom = 0f

    /** The bars moved or changed size: keep the content where it was relative to the free area. */
    fun setInsets(top: Float, bottom: Float) {
        if (top == insetTop && bottom == insetBottom) return
        scrollY0 += top - insetTop
        insetTop = top; insetBottom = bottom
        clampScroll()
        invalidate()
    }

    fun fitWidth() {
        if (width == 0) return
        scale = fitScale()
        scrollX0 = (width - PAGE_W * scale) / 2
        scrollY0 = insetTop + PAGE_GAP * scale
        clampScroll()
    }

    /** Resets zoom back to 100% (page fits width) while keeping the current vertical reading position. */
    fun resetZoom() {
        if (width == 0) return
        scroller.forceFinished(true)
        val centerDocY = (height / 2f - scrollY0) / scale
        scale = fitScale()
        scrollX0 = (width - PAGE_W * scale) / 2
        scrollY0 = height / 2f - centerDocY * scale
        clampScroll()
        invalidate()
    }

    /** Zoom percentage relative to "page fits the screen width" (100 = fitWidth). */
    fun zoomPercent(): Int {
        val fit = fitScale()
        return if (fit > 0f) Math.round(scale / fit * 100f) else 100
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (ow == 0) fitWidth() else {
            // Keep the zoom relative to the width (rotation, split screen), anchored at the top.
            val rel = scale / (ow * fitRatio(ow) / PAGE_W)
            val docY = -scrollY0 / scale
            scale = fitScale() * rel
            scrollY0 = -docY * scale
            scrollX0 = (w - PAGE_W * scale) / 2
            clampScroll()
        }
    }

    private var lastReportedPage = -1
    private var lastReportedPages = -1
    private var lastReportedZoom = -1

    private fun notifyViewport() {
        val p = currentPage()
        val n = notebook?.pages?.size ?: 0
        val z = zoomPercent()
        if (p != lastReportedPage || n != lastReportedPages || z != lastReportedZoom) {
            lastReportedPage = p; lastReportedPages = n; lastReportedZoom = z
            onViewport()
        }
    }

    private fun clampScroll() {
        if (endless) {
            scrollX0 = scrollX0.coerceIn(width - CANVAS_LIMIT * scale, CANVAS_LIMIT * scale)
            scrollY0 = scrollY0.coerceIn(height - CANVAS_LIMIT * scale, CANVAS_LIMIT * scale)
            notifyViewport()
            return
        }
        val cw = PAGE_W * scale
        val ch = contentHeight() * scale
        val pad = PAGE_GAP * scale
        scrollX0 = if (cw + 2 * pad <= width) (width - cw) / 2 else scrollX0.coerceIn(width - cw - pad, pad)
        // Vertically between the bars: centered while everything fits, else scrolls from below the top bar to above the bottom one.
        val free = height - insetTop - insetBottom
        scrollY0 = if (ch + 2 * pad <= free) insetTop + (free - ch) / 2
            else scrollY0.coerceIn(height - insetBottom - ch - pad, insetTop + pad)
        notifyViewport()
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
        if (nb.canvas) { drawCanvas(canvas, nb); drawRuler(canvas); drawLaser(canvas); return }
        for ((i, page) in nb.pages.withIndex()) {
            val top = scrollY0 + pageTop(i) * scale
            if (top > height || top + PAGE_H * scale < 0) continue
            canvas.save()
            canvas.translate(scrollX0, top)
            canvas.scale(scale, scale)
            canvas.drawRect(-1f / scale, 2f / scale, PAGE_W + 1f / scale, PAGE_H + 3f / scale, shadow)
            val pc = colorOf(nb, page)
            if (canvas.isHardwareAccelerated) {
                if (page.pdf != null) drawPdf(canvas, page)
                val n = node(page, nb.paperOf(page), pc)
                if (n.hasDisplayList()) canvas.drawRenderNode(n) else drawPage(canvas, page, nb.paperOf(page), pc, pdf = false)
            } else drawPage(canvas, page, nb.paperOf(page), pc)
            if (i == selPage) drawSelection(canvas)
            drawItemFrames(canvas, page)
            canvas.restore()
            seenPages += page.id
        }
        if (nodes.size > 8) nodes.keys.retainAll(seenPages)
        seenPages.clear()
        drawEraserCursor(canvas)
        drawRuler(canvas)
        drawLaser(canvas)
    }
    private val seenPages = HashSet<Long>()

    // ---- laser pointer ----
    // Trails live in screen coordinates (presenting means not scrolling); each fades out after the pen lifts.
    private class Trail(val path: Path, var end: Long = 0L) // end: uptime when the pen lifted, 0 while drawing
    private val trails = ArrayList<Trail>()
    private val laserCore = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = LASER_COLOR
    }
    private val laserGlow = Paint(laserCore).apply { maskFilter = android.graphics.BlurMaskFilter(10f, android.graphics.BlurMaskFilter.Blur.NORMAL) }

    private fun drawLaser(c: Canvas) {
        if (trails.isEmpty()) return
        val now = android.os.SystemClock.uptimeMillis()
        trails.removeAll { it.end != 0L && now - it.end > LASER_FADE_MS }
        val d = resources.displayMetrics.density
        laserCore.strokeWidth = 3f * d; laserGlow.strokeWidth = 10f * d
        for (t in trails) {
            val a = if (t.end == 0L) 1f else 1f - (now - t.end).toFloat() / LASER_FADE_MS
            laserGlow.alpha = (140 * a).toInt(); laserCore.alpha = (255 * a).toInt()
            c.drawPath(t.path, laserGlow); c.drawPath(t.path, laserCore)
        }
        if (trails.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun laserTo(e: MotionEvent) {
        val p = trails.lastOrNull()?.path ?: return
        for (h in 0 until e.historySize) p.lineTo(e.getHistoricalX(0, h), e.getHistoricalY(0, h))
        p.lineTo(e.x, e.y)
        invalidate()
    }

    private fun endLaser() { trails.lastOrNull()?.let { if (it.end == 0L) it.end = android.os.SystemClock.uptimeMillis() }; invalidate() }

    // ---- ruler ----
    private var rulerX = 0f
    private var rulerY = 0f
    private var rulerRaw = 0f // angle as the fingers turned it
    private var rulerDeg = 0f // shown and used: rulerRaw, snapped to 45 degree steps
    private var rulerEdge = Float.NaN // the stroke being drawn follows this edge (offset from the center line), NaN: free
    private val rulerFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rulerTick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f }
    private val rulerText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /** Offset of (x, y) from the ruler's center line, across the ruler (positive: below it at 0 degrees). */
    private fun rulerAcross(x: Float, y: Float): Float {
        val a = Math.toRadians(rulerDeg.toDouble())
        return (-(x - rulerX) * kotlin.math.sin(a) + (y - rulerY) * kotlin.math.cos(a)).toFloat()
    }
    private fun onRuler(x: Float, y: Float) = ruler && abs(rulerAcross(x, y)) <= RULER_DP * resources.displayMetrics.density / 2

    /** The point on the chosen edge nearest to (x, y), into [tmp]. */
    private fun snapToRuler(x: Float, y: Float) {
        val a = Math.toRadians(rulerDeg.toDouble())
        val ux = kotlin.math.cos(a).toFloat(); val uy = kotlin.math.sin(a).toFloat()
        val along = (x - rulerX) * ux + (y - rulerY) * uy
        tmp[0] = rulerX + ux * along - uy * rulerEdge
        tmp[1] = rulerY + uy * along + ux * rulerEdge
    }

    private fun drawRuler(c: Canvas) {
        if (!ruler) return
        val d = resources.displayMetrics.density
        val half = RULER_DP * d / 2
        val len = 2f * hypot(width.toFloat(), height.toFloat()) // reaches past the screen at any angle
        c.save()
        c.translate(rulerX, rulerY)
        c.rotate(rulerDeg)
        rulerFill.color = (context.getColor(R.color.surface) and 0xFFFFFF) or 0xD0000000.toInt()
        c.drawRect(-len, -half, len, half, rulerFill)
        rulerTick.color = context.getColor(R.color.muted)
        rulerText.color = context.getColor(R.color.text)
        // Ticks in real page millimeters at the current zoom, mirrored on both edges.
        val mm = 4f * scale
        val every = if (mm >= 4f * d) 1 else if (mm * 5 >= 4f * d) 5 else 10
        val n = (len / mm).toInt() / every * every
        var k = -n
        while (k <= n) {
            val h = d * when { k % 10 == 0 -> 16f; k % 5 == 0 -> 11f; else -> 7f }
            val x = k * mm
            c.drawLine(x, -half, x, -half + h, rulerTick)
            c.drawLine(x, half, x, half - h, rulerTick)
            k += every
        }
        rulerText.textSize = 14f * d
        c.drawText("${((rulerDeg % 360f + 360f) % 360f).toInt()}°", 0f, rulerText.textSize / 3, rulerText)
        c.restore()
    }

    private var rulerLastX = 0f
    private var rulerLastY = 0f
    private var rulerLastAngle = 0f
    private var rulerPointers = 0

    private fun moveRuler(e: MotionEvent) {
        val two = e.pointerCount >= 2
        val cx = if (two) (e.getX(0) + e.getX(1)) / 2 else e.x
        val cy = if (two) (e.getY(0) + e.getY(1)) / 2 else e.y
        val ang = if (two) Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat() else 0f
        // Finger count changed: start over from here, so nothing jumps.
        if (e.pointerCount != rulerPointers) { rulerPointers = e.pointerCount; rulerLastX = cx; rulerLastY = cy; rulerLastAngle = ang; return }
        rulerX += cx - rulerLastX; rulerY += cy - rulerLastY
        if (two) {
            var da = ang - rulerLastAngle
            if (da > 180f) da -= 360f; if (da < -180f) da += 360f
            // Turn around the fingers' center, not the ruler's.
            val a = Math.toRadians(da.toDouble())
            val dx = rulerX - cx; val dy = rulerY - cy
            rulerX = cx + (dx * kotlin.math.cos(a) - dy * kotlin.math.sin(a)).toFloat()
            rulerY = cy + (dx * kotlin.math.sin(a) + dy * kotlin.math.cos(a)).toFloat()
            rulerRaw += da
            val near = Math.round(rulerRaw / 45f) * 45f
            rulerDeg = if (rulerSnap && abs(rulerRaw - near) <= RULER_SNAP_DEG) near else rulerRaw
        }
        rulerLastX = cx; rulerLastY = cy; rulerLastAngle = ang
        invalidate()
    }
    private var eraserX = -1f
    private var eraserY = -1f
    private val eraserCursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x9929B6F6.toInt()
    }

    private fun drawEraserCursor(c: Canvas) {
        if (!showEraserCursor || mode != Mode.ERASE || eraserX < 0f) return
        val r = eraserRadiusDp * resources.displayMetrics.density
        eraserCursorPaint.strokeWidth = 2f * resources.displayMetrics.density
        c.drawCircle(eraserX, eraserY, r, eraserCursorPaint)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) invalidate()
    }

    private fun node(page: Page, paper: Paper, paperColor: PaperColor = PaperColor.CREAM): RenderNode {
        val cached = nodes[page.id]
        if (cached != null && cached.second == page.version && cached.first.hasDisplayList()) return cached.first
        val node = cached?.first ?: RenderNode("page").apply { setPosition(0, 0, PAGE_W.toInt(), PAGE_H.toInt()); clipToBounds = true }
        val c = node.beginRecording()
        drawPage(c, page, paper, paperColor, pdf = false) // the PDF is drawn under the node per frame (sharp detail when zoomed)
        node.endRecording()
        nodes[page.id] = node to page.version
        return node
    }

    private fun drawPage(c: Canvas, page: Page, paper: Paper, paperColor: PaperColor = PaperColor.CREAM, pdf: Boolean = true) {
        if (page.pdf != null) { if (pdf) drawPdf(c, page) } else ink.drawPaper(c, paper, paperColor)
        ink.drawContent(c, page.strokes, page.items, darkPaper = page.pdf == null && paperColor.dark)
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

    /** Transforms a page point (x, y) into an ImageItem's unrotated local coordinates. */
    private fun toItemLocal(item: ImageItem, x: Float, y: Float): FloatArray {
        val pt = floatArrayOf(x, y)
        if (item.rotation != 0f) {
            val b = item.bounds
            Matrix().apply { setRotate(-item.rotation, b.centerX(), b.centerY()) }.mapPoints(pt)
        }
        return pt
    }

    private fun itemAt(page: Page, x: Float, y: Float): Item? = page.items.lastOrNull { item ->
        if (item is ImageItem && item.rotation != 0f) {
            val pt = toItemLocal(item, x, y)
            item.bounds.contains(pt[0], pt[1])
        } else item.bounds.contains(x, y)
    }

    private fun onItemHandle(item: Item, x: Float, y: Float): Boolean {
        val b = item.bounds
        val pt = if (item is ImageItem && item.rotation != 0f) toItemLocal(item, x, y) else floatArrayOf(x, y)
        return hypot(pt[0] - b.right, pt[1] - b.bottom) <= HANDLE_DP * resources.displayMetrics.density / scale
    }

    private fun onItemRotateHandle(item: Item, x: Float, y: Float): Boolean {
        if (item !is ImageItem) return false
        val b = item.bounds
        val lift = ROTATE_DP * resources.displayMetrics.density / scale
        val pt = if (item.rotation != 0f) toItemLocal(item, x, y) else floatArrayOf(x, y)
        return hypot(pt[0] - b.centerX(), pt[1] - (b.top - lift)) <= HANDLE_DP * resources.displayMetrics.density / scale
    }

    private var dragItem: Item? = null
    private var itemsBefore: List<Item> = emptyList()

    private fun dragItemTo(x: Float, y: Float) {
        val page = notebook!!.pages[pageIndex]
        val item = dragItem ?: return
        tmp[0] = x; tmp[1] = y; toPage.mapPoints(tmp)
        val dx = tmp[0] - dragStartX; val dy = tmp[1] - dragStartY
        val b = item.bounds
        val moved = when (mode) {
            Mode.ITEM_SCALE -> item.moved(0f, 0f, ((b.width() + dx) / maxOf(b.width(), 1f)).coerceIn(0.1f, 10f))
            Mode.ITEM_ROTATE -> {
                val img = item as ImageItem
                val cx = b.centerX(); val cy = b.centerY()
                val a = atan2(tmp[1] - cy, tmp[0] - cx) - atan2(dragStartY - cy, dragStartX - cx)
                img.rotated(img.rotation + Math.toDegrees(a.toDouble()).toFloat())
            }
            else -> item.moved(dx, dy, 1f)
        }
        val at = page.items.indexOfFirst { it === item || it === lastMoved }
        if (at >= 0) { page.items[at] = moved; lastMoved = moved }
        page.version++
        invalidate()
    }
    private var lastMoved: Item? = null

    private var dashScale = Float.NaN
    private fun syncDash() {
        if (dashScale == scale) return
        dashScale = scale
        dash.strokeWidth = 2f / scale
        dash.pathEffect = DashPathEffect(floatArrayOf(10f / scale, 8f / scale), 0f)
    }

    private fun drawItemFrames(c: Canvas, page: Page) {
        if (!textTool || page.items.isEmpty()) return
        syncDash()
        val lift = ROTATE_DP * resources.displayMetrics.density / scale
        for (i in page.items) {
            val b = i.bounds
            c.save()
            if (i is ImageItem && i.rotation != 0f) c.rotate(i.rotation, b.centerX(), b.centerY())
            c.drawRect(b, dash)
            c.drawCircle(b.right, b.bottom, 9f / scale, handlePaint)
            if (i is ImageItem) {
                c.drawLine(b.centerX(), b.top, b.centerX(), b.top - lift, dash)
                c.drawCircle(b.centerX(), b.top - lift, 9f / scale, handlePaint)
            }
            c.restore()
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

    private fun background(page: Page) = pdfBitmap(page, Pdf.RENDER_W, pdfCache, pdfPool) { invalidate() }

    /** PDF page background (page coordinates): the whole-page render, plus a screen-sharp detail when zoomed in further. */
    private fun drawPdf(c: Canvas, page: Page) {
        ink.drawPaper(c, Paper.BLANK)
        background(page)?.let { Pdf.draw(c, it) }
        val d = detail
        if (d != null && d.page === page && d.pdfPage == page.pdfPage) c.drawBitmap(d.bmp, null, d.area, detailPaint)
        if (PAGE_W * scale > Pdf.RENDER_W * 1.1f) wantDetail(page)
    }

    // ponytail: one detail bitmap (the page last drawn that needs one); at high zoom one page fills the screen anyway.
    private class Detail(val page: Page, val pdfPage: Int, val area: RectF, val f: Float, val bmp: Bitmap)
    private var detail: Detail? = null
    private var detailFor: Page? = null
    private val detailPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val renderDetail = Runnable { detailFor?.let { startDetail(it) } }

    /** The visible part of [page] in page units, or null if none. */
    private fun visibleArea(page: Page): RectF? {
        val i = notebook?.pages?.indexOf(page)?.takeIf { it >= 0 } ?: return null
        val inv = Matrix().also { pageMatrix(i).invert(it) }
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat()).also { inv.mapRect(it) }
        return if (r.intersect(0f, 0f, PAGE_W, PAGE_H)) r else null
    }

    /** Asks for a sharp detail of what is visible, once zooming and scrolling rest for a moment. */
    private fun wantDetail(page: Page) {
        val d = detail
        val vis = visibleArea(page) ?: return
        if (d != null && d.page === page && d.pdfPage == page.pdfPage && d.f >= scale * 0.95f && d.area.contains(vis)) return
        detailFor = page
        removeCallbacks(renderDetail)
        postDelayed(renderDetail, DETAIL_DELAY_MS)
    }

    private fun startDetail(page: Page) {
        val name = page.pdf ?: return
        val area = visibleArea(page) ?: return
        val f = scale
        val file = pdfFile(name)
        val index = page.pdfPage
        pdfPool.execute {
            val bmp = try { Pdf.renderArea(file, index, area, f) } catch (e: Throwable) { null }
            if (bmp != null) post { detail = Detail(page, index, area, f, bmp); invalidate() }
        }
    }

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
        val pc = colorOf(nb, page)
        canvas.drawColor(pc.bg)
        val l = -scrollX0 / scale; val t = -scrollY0 / scale
        seenPages.clear()
        canvas.save()
        canvas.translate(scrollX0, scrollY0)
        canvas.scale(scale, scale)
        for (ty in floor(t / TILE).toInt()..floor((t + height / scale) / TILE).toInt())
            for (tx in floor(l / TILE).toInt()..floor((l + width / scale) / TILE).toInt()) {
                val key = (tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)
                seenPages += key
                canvas.save()
                canvas.translate(tx * TILE, ty * TILE)
                if (canvas.isHardwareAccelerated) {
                    val tn = tile(key, tx, ty, page, nb.paper, pc)
                    if (tn.hasDisplayList()) canvas.drawRenderNode(tn)
                    else { canvas.clipRect(0f, 0f, TILE, TILE); recordTile(canvas, tx, ty, tileStrokes(tx, ty, page), tileItems(tx, ty, page), nb.paper, pc) }
                } else { canvas.clipRect(0f, 0f, TILE, TILE); recordTile(canvas, tx, ty, tileStrokes(tx, ty, page), tileItems(tx, ty, page), nb.paper, pc) }
                canvas.restore()
            }
        if (selPage == 0) drawSelection(canvas)
        drawItemFrames(canvas, page)
        canvas.restore()
        drawEraserCursor(canvas)
        if (tiles.size > 64) tiles.keys.retainAll(seenPages)
        seenPages.clear()
    }

    private fun tileStrokes(tx: Int, ty: Int, page: Page): List<Stroke> {
        val l = tx * TILE; val t = ty * TILE
        return page.strokes.filter { it.bounds[0] <= l + TILE && it.bounds[2] >= l && it.bounds[1] <= t + TILE && it.bounds[3] >= t }
    }

    private fun tileItems(tx: Int, ty: Int, page: Page): List<Item> {
        val r = RectF(tx * TILE, ty * TILE, tx * TILE + TILE, ty * TILE + TILE)
        return page.items.filter { RectF.intersects(it.bounds, r) }
    }

    private fun recordTile(c: Canvas, tx: Int, ty: Int, strokes: List<Stroke>, items: List<Item>, paper: Paper, paperColor: PaperColor = PaperColor.CREAM) {
        val l = tx * TILE; val t = ty * TILE
        c.translate(-l, -t)
        ink.drawPattern(c, paper, l, t, l + TILE, t + TILE, paperColor)
        ink.drawContent(c, strokes, items, darkPaper = paperColor.dark)
    }

    private fun tile(key: Long, tx: Int, ty: Int, page: Page, paper: Paper, paperColor: PaperColor = PaperColor.CREAM): RenderNode {
        val cached = tiles[key]
        if (cached != null && cached.version == page.version && cached.node.hasDisplayList()) return cached.node
        val strokes = tileStrokes(tx, ty, page)
        val items = tileItems(tx, ty, page)
        if (cached != null && cached.node.hasDisplayList() && cached.strokes == strokes && cached.items == items) { cached.version = page.version; return cached.node } // same objects
        val node = cached?.node ?: RenderNode("tile").apply { setPosition(0, 0, TILE.toInt(), TILE.toInt()); clipToBounds = true }
        recordTile(node.beginRecording(), tx, ty, strokes, items, paper, paperColor)
        node.endRecording()
        tiles[key] = Tile(node, page.version, strokes, items)
        return node
    }

    // ---- lasso selection ----
    // The selected strokes (and images) stay in the page; while they are dragged they are taken out of it and drawn
    // here with the drag matrix, and on release one undo op swaps the page's lists.
    private var selPage = -1
    private var sel: List<Stroke> = emptyList()
    private var selItems: List<Item> = emptyList()
    private val selBounds = RectF()       // page coordinates
    private val selDrag = Matrix()        // while moving/scaling/rotating
    private var dragBefore: List<Stroke> = emptyList()
    private var dragItemsBefore: List<Item> = emptyList()
    private var dragStartX = 0f
    private var dragStartY = 0f
    private val lassoPath = Path()
    private val lassoXY = ArrayList<Float>()
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF29B6F6.toInt() }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF29B6F6.toInt() }
    val hasSelection get() = sel.isNotEmpty() || selItems.isNotEmpty()
    val selectionPage get() = selPage

    private val selFramePath = Path()
    private val selHandles = FloatArray(6)

    private fun drawSelection(c: Canvas) {
        syncDash()
        if (mode == Mode.LASSO) c.drawPath(lassoPath, dash)
        if (!hasSelection) return
        val dragging = mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE || mode == Mode.SEL_ROTATE
        if (dragging) { c.save(); c.concat(selDrag); ink.drawContent(c, sel, selItems, darkPaper = notebook?.let { nb -> nb.pages.getOrNull(selPage)?.let { isDark(nb, it) } } == true); c.restore() }
        // Frame and handles follow the drag matrix, so the frame turns along while rotating.
        val b = selBounds
        val lift = ROTATE_DP * resources.displayMetrics.density / scale
        selHandles[0] = b.right; selHandles[1] = b.bottom
        selHandles[2] = b.centerX(); selHandles[3] = b.top
        selHandles[4] = b.centerX(); selHandles[5] = b.top - lift
        selFramePath.rewind()
        selFramePath.addRect(b, Path.Direction.CW)
        selFramePath.moveTo(selHandles[2], selHandles[3])
        selFramePath.lineTo(selHandles[4], selHandles[5])
        if (dragging) { selFramePath.transform(selDrag); selDrag.mapPoints(selHandles) }
        c.drawPath(selFramePath, dash)
        c.drawCircle(selHandles[0], selHandles[1], 9f / scale, handlePaint)
        c.drawCircle(selHandles[4], selHandles[5], 9f / scale, handlePaint)
    }

    fun clearSelection() {
        if (!hasSelection && selPage < 0) return
        sel = emptyList(); selItems = emptyList(); selPage = -1
        invalidate()
        onSelection(false)
    }

    private fun boundsOf(list: List<Stroke>, items: List<Item> = emptyList()) =
        RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE).apply {
            for (s in list) union(s.bounds[0], s.bounds[1], s.bounds[2], s.bounds[3])
            for (i in items) union(i.bounds)
        }

    /** Strokes with most of their points inside the lasso polygon, plus texts and images whose center is inside. */
    private fun selectInLasso(page: Page) {
        val poly = lassoXY.toFloatArray()
        if (poly.size < 6) {
            sel = emptyList(); selItems = emptyList()
        } else {
            sel = page.strokes.filter { s ->
                var inside = 0
                for (i in 0 until s.count) if (insidePolygon(poly, s.pts[3 * i], s.pts[3 * i + 1])) inside++
                inside >= LASSO_INSIDE * s.count
            }
            selItems = page.items.filter { item ->
                val b = item.bounds
                insidePolygon(poly, b.centerX(), b.centerY())
            }
        }
        if (!hasSelection) { selPage = -1; onSelection(false) } else { selBounds.set(boundsOf(sel, selItems)); onSelection(true) }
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

    /** Replaces each selected stroke/image with change(it) (null = delete), as one undo step. */
    private fun editSelection(change: (Stroke) -> Stroke?, changeItem: (Item) -> Item? = { it }) {
        val page = notebook?.pages?.getOrNull(selPage) ?: return
        val before = page.strokes.toList()
        val beforeItems = page.items.toList()
        val selected = sel.toHashSet()
        val selectedImgs = selItems.toHashSet()
        val next = ArrayList<Stroke>()
        val nextImgs = ArrayList<Item>()
        val after = before.mapNotNull { s -> if (s in selected) change(s)?.also { next += it } else s }
        val afterItems = beforeItems.mapNotNull { item ->
            if (item in selectedImgs) changeItem(item)?.also { nextImgs += it } else item
        }
        page.strokes.clear(); page.strokes.addAll(after)
        page.items.clear(); page.items.addAll(afterItems)
        sel = next; selItems = nextImgs
        if (!hasSelection) { selPage = -1; onSelection(false) } else selBounds.set(boundsOf(sel, selItems))
        if (beforeItems != afterItems) push(ReplaceBoth(page, before, after, beforeItems, afterItems))
        else push(Replace(page, before, after))
    }

    fun deleteSelection() = editSelection({ null }, { null })
    fun recolorSelection(color: Int) = editSelection(
        { Stroke(it.tool, color, it.width, it.pts, it.tilts) },
        { if (it is TextItem) TextItem(it.x, it.y, it.width, it.size, color, it.text) else it },
    )

    /** The selection's strokes and items (copy), empty when nothing is selected. */
    fun selectionContent(): Pair<List<Stroke>, List<Item>> = sel to selItems

    /** Puts strokes and items onto the page in view, centered on the screen and selected, as one undo step. */
    fun paste(strokes: List<Stroke>, items: List<Item>) {
        val nb = notebook ?: return
        if (strokes.isEmpty() && items.isEmpty()) return
        clearSelection()
        val i = pageAt(height / 2f)
        val page = nb.pages[i]
        pageMatrix(i).invert(toPage)
        tmp[0] = width / 2f; tmp[1] = height / 2f; toPage.mapPoints(tmp)
        val b = boundsOf(strokes, items)
        val m = Matrix().apply { setTranslate(tmp[0] - b.centerX(), tmp[1] - b.centerY()) }
        val before = page.strokes.toList()
        val beforeItems = page.items.toList()
        sel = strokes.map { transformed(it, m, 1f) }
        selItems = items.map { transformed(it, m, 1f, 0f) }
        page.strokes.addAll(sel)
        page.items.addAll(selItems)
        selPage = i
        selBounds.set(boundsOf(sel, selItems))
        onSelection(true)
        push(ReplaceBoth(page, before, page.strokes.toList(), beforeItems, page.items.toList()))
    }

    fun duplicateSelection() {
        val page = notebook?.pages?.getOrNull(selPage) ?: return
        val before = page.strokes.toList()
        val beforeItems = page.items.toList()
        val copies = sel.map { transformed(it, Matrix().apply { setTranslate(24f, 24f) }, 1f) }
        val imgCopies = selItems.map { it.moved(24f, 24f, 1f) }
        page.strokes.addAll(copies)
        page.items.addAll(imgCopies)
        sel = copies; selItems = imgCopies; selBounds.set(boundsOf(sel, selItems))
        if (imgCopies.isNotEmpty()) push(ReplaceBoth(page, before, page.strokes.toList(), beforeItems, page.items.toList()))
        else push(Replace(page, before, page.strokes.toList()))
    }

    /** Moves the current lasso selection (strokes and images) to another page as one undo step. */
    fun moveSelectionToPage(targetIndex: Int) {
        val nb = notebook ?: return
        if (!hasSelection || selPage == targetIndex) return
        val src = nb.pages.getOrNull(selPage) ?: return
        val dst = nb.pages.getOrNull(targetIndex) ?: return
        val srcStrokesBefore = src.strokes.toList()
        val srcItemsBefore = src.items.toList()
        val dstStrokesBefore = dst.strokes.toList()
        val dstItemsBefore = dst.items.toList()
        val movingStrokes = sel.toHashSet()
        val movingItems = selItems.toHashSet()
        src.strokes.removeAll { it in movingStrokes }
        src.items.removeAll { it in movingItems }
        dst.strokes.addAll(sel)
        dst.items.addAll(selItems)
        val op = MoveToPage(
            src, dst,
            srcStrokesBefore, src.strokes.toList(),
            srcItemsBefore, src.items.toList(),
            dstStrokesBefore, dst.strokes.toList(),
            dstItemsBefore, dst.items.toList(),
        )
        clearSelection()
        push(op)
        showPage(targetIndex)
        onNote("Auf Seite ${targetIndex + 1} verschoben")
    }

    private fun transformed(s: Stroke, m: Matrix, widthScale: Float): Stroke {
        val xy = FloatArray(s.count * 2) { s.pts[3 * (it / 2) + it % 2] }
        m.mapPoints(xy)
        val pts = FloatArray(s.pts.size) { j -> if (j % 3 == 2) s.pts[j] else xy[2 * (j / 3) + j % 3] }
        return Stroke(s.tool, s.color, s.width * widthScale, pts, s.tilts)
    }

    /** An item moved with its center; text keeps reading horizontally (it has no rotation), pictures turn. */
    private fun transformed(item: Item, m: Matrix, widthScale: Float, rotDelta: Float): Item {
        val b = item.bounds
        val c = floatArrayOf(b.centerX(), b.centerY())
        m.mapPoints(c)
        val hw = b.width() * widthScale / 2f
        val hh = b.height() * widthScale / 2f
        return when (item) {
            is ImageItem -> ImageItem(c[0] - hw, c[1] - hh, c[0] + hw, c[1] + hh, item.file, ((item.rotation + rotDelta) % 360f + 360f) % 360f)
            is TextItem -> TextItem(c[0] - hw, c[1] - hh, item.width * widthScale, item.size * widthScale, item.color, item.text)
        }
    }

    private var dragRotDeg = 0f

    private fun startDrag(how: Mode) {
        val page = notebook!!.pages[selPage]
        dragBefore = page.strokes.toList()
        dragItemsBefore = page.items.toList()
        val selected = sel.toHashSet()
        val selectedImgs = selItems.toHashSet()
        page.strokes.removeAll { it in selected }
        page.items.removeAll { it in selectedImgs }
        page.version++
        selDrag.reset()
        dragRotDeg = 0f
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
            dragRotDeg = Math.toDegrees(a.toDouble()).toFloat()
            selDrag.setRotate(dragRotDeg, cx, cy)
        } else {
            val w = max(selBounds.width(), 1f); val h = max(selBounds.height(), 1f)
            val f = max((w + dx) / w, (h + dy) / h).coerceIn(0.1f, 10f)
            selDrag.setScale(f, f, selBounds.left, selBounds.top)
        }
        invalidate()
    }

    private fun endDrag(cancel: Boolean) {
        val page = notebook!!.pages[selPage]
        page.strokes.clear(); page.strokes.addAll(dragBefore)
        page.items.clear(); page.items.addAll(dragItemsBefore)
        page.version++
        if (cancel || selDrag.isIdentity) { invalidate(); return }
        val m = Matrix(selDrag)
        val f = m.mapRadius(1f) // width factor: 1 for move and rotate
        val rot = if (mode == Mode.SEL_ROTATE) dragRotDeg else 0f
        mode = Mode.NONE // editSelection draws the result without the drag matrix
        editSelection({ transformed(it, m, f) }, { transformed(it, m, f, rot) })
    }

    // ---- input ----
    private var stylusSeen = false
    private var mode = Mode.NONE
    private enum class Mode { NONE, WRITE, LASER, ERASE, PAN, PINCH, IGNORE, RULER, LASSO, SEL_MOVE, SEL_SCALE, SEL_ROTATE, ITEM_TAP, ITEM_MOVE, ITEM_SCALE, ITEM_ROTATE }
    private var pageIndex = -1
    private var pts = FloatArray(3 * 512)
    private var strokeTilts = FloatArray(512)
    private var n = 0
    private var lastP = 0f
    private var lastTilt = 0f
    private var hasTilt = false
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

    private var hoverButtonTime = 0L
    private var hoverButtonDown = false
    private var hoverButtonDownTime = 0L
    private var touchedSinceButtonDown = false

    private fun isStylusEraseButton(e: MotionEvent): Boolean {
        val mask = MotionEvent.BUTTON_STYLUS_PRIMARY or
            MotionEvent.BUTTON_STYLUS_SECONDARY or
            MotionEvent.BUTTON_SECONDARY or
            MotionEvent.BUTTON_TERTIARY
        return e.buttonState and mask != 0
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (isPen(e, 0)) {
            stylusSeen = true
            val pressed = isStylusEraseButton(e) || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
            if (pressed) {
                if (!hoverButtonDown) {
                    hoverButtonDown = true
                    hoverButtonDownTime = e.eventTime
                    touchedSinceButtonDown = false
                }
                hoverButtonTime = e.eventTime
            } else {
                if (hoverButtonDown && !touchedSinceButtonDown && (e.eventTime - hoverButtonDownTime) < 500L) {
                    onPenButtonTap()
                }
                hoverButtonDown = false
                hoverButtonTime = 0L
            }
            if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
                hoverButtonDown = false
            }
        }
        return super.onHoverEvent(e)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val nb = notebook ?: return false
        val rawAction = e.actionMasked
        val samsungPenBtn = rawAction in SAMSUNG_PEN_DOWN..SAMSUNG_PEN_CANCEL
        val action = when (rawAction) {
            SAMSUNG_PEN_DOWN -> MotionEvent.ACTION_DOWN
            SAMSUNG_PEN_UP -> MotionEvent.ACTION_UP
            SAMSUNG_PEN_MOVE -> MotionEvent.ACTION_MOVE
            SAMSUNG_PEN_CANCEL -> MotionEvent.ACTION_CANCEL
            else -> rawAction
        }
        // record() throws on an event stream it considers inconsistent; a missed prediction is harmless.
        if (motionPrediction && !samsungPenBtn) runCatching { predictor.record(e) }
        val type = e.getToolType(e.actionIndex)
        val pen = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER || samsungPenBtn
        if (pen) stylusSeen = true
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                requestUnbufferedDispatch(e)
                maxPointers = 1; downTime = e.eventTime; downX = e.x; downY = e.y; moved = false; pinched = false
                lastX = e.x; lastY = e.y
                val writes = pen || (!stylusSeen && !fingerScrolls)
                val hoverErase = pen && hoverButtonTime > 0L && (e.eventTime - hoverButtonTime) <= 250L
                val erase = eraser || type == MotionEvent.TOOL_TYPE_ERASER || samsungPenBtn || (pen && (isStylusEraseButton(e) || hoverErase))
                hoverButtonTime = 0L
                hoverButtonDown = false
                touchedSinceButtonDown = true
                mode = when {
                    !pen && onRuler(e.x, e.y) -> { rulerPointers = 0; moveRuler(e); Mode.RULER }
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
                                // Handles sit on/outside the item's edge: look for rotate and scale handles first.
                                val rotHandle = page.items.lastOrNull { onItemRotateHandle(it, tmp[0], tmp[1]) }
                                val handle = if (rotHandle == null) page.items.lastOrNull { onItemHandle(it, tmp[0], tmp[1]) } else null
                                dragItem = rotHandle ?: handle ?: itemAt(page, tmp[0], tmp[1]); lastMoved = null
                                itemsBefore = page.items.toList()
                                when {
                                    rotHandle != null -> Mode.ITEM_ROTATE
                                    handle != null -> Mode.ITEM_SCALE
                                    else -> Mode.ITEM_TAP // ITEM_TAP becomes ITEM_MOVE once it moves
                                }
                            }
                            laser -> { trails += Trail(Path().apply { moveTo(e.x, e.y); lineTo(e.x + 0.1f, e.y) }); invalidate(); Mode.LASER }
                            else -> { startStroke(e, pen); Mode.WRITE }
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = max(maxPointers, e.pointerCount)
                when (mode) {
                    // A finger that started writing (no pen yet) becomes a pinch; the pen keeps writing.
                    Mode.WRITE, Mode.LASER, Mode.ERASE, Mode.LASSO, Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE,
                    Mode.ITEM_TAP, Mode.ITEM_MOVE, Mode.ITEM_SCALE, Mode.ITEM_ROTATE -> if (!isPen(e, 0)) { cancelAction(); startPinch(e) }
                    Mode.PAN, Mode.NONE -> startPinch(e)
                    Mode.PINCH -> startPinch(e)
                    Mode.RULER -> moveRuler(e)
                    Mode.IGNORE -> {}
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(e.x - downX, e.y - downY) > TAP_SLOP_PX) moved = true
                when (mode) {
                    Mode.WRITE -> {
                        if (isPen(e, 0) && (samsungPenBtn || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || isStylusEraseButton(e))) {
                            // S Pen button pressed right after touch-down: switch cleanly from writing to erasing.
                            removeCallbacks(holdToShape)
                            wet.end()
                            mode = Mode.ERASE
                            beforeErase = nb.pages[pageIndex].strokes.toList()
                            eraseAt(nb, e.x, e.y)
                        } else moveStroke(e)
                    }
                    Mode.LASER -> laserTo(e)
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
                    Mode.RULER -> moveRuler(e)
                    Mode.LASSO -> { for (h in 0 until e.historySize) lassoTo(e.getHistoricalX(0, h), e.getHistoricalY(0, h)); lassoTo(e.x, e.y) }
                    Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE -> dragTo(e.x, e.y)
                    Mode.ITEM_TAP -> if (moved && dragItem != null) { mode = Mode.ITEM_MOVE; dragItemTo(e.x, e.y) }
                    Mode.ITEM_MOVE, Mode.ITEM_SCALE, Mode.ITEM_ROTATE -> dragItemTo(e.x, e.y)
                    else -> {}
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.PINCH) {
                    // Rest of the gesture is ignored, so lifting fingers one by one does not pan or write.
                    mode = Mode.IGNORE
                }
                if (mode == Mode.RULER) rulerPointers = 0 // the next move starts over with the fingers left
            }
            MotionEvent.ACTION_UP -> {
                when (mode) {
                    Mode.WRITE -> if (e.flags and MotionEvent.FLAG_CANCELED == 0) finishStroke(nb, e) else cancelAction()
                    Mode.ERASE -> {
                        val page = nb.pages[pageIndex]
                        if (page.strokes != beforeErase) push(Replace(page, beforeErase, page.strokes.toList()))
                    }
                    Mode.LASSO -> selectInLasso(nb.pages[pageIndex])
                    Mode.LASER -> endLaser()
                    Mode.SEL_MOVE, Mode.SEL_SCALE, Mode.SEL_ROTATE -> endDrag(cancel = false)
                    Mode.ITEM_TAP -> if (!moved) onItemTap(pageIndex, dragItem, dragStartX, dragStartY)
                    Mode.ITEM_MOVE, Mode.ITEM_SCALE, Mode.ITEM_ROTATE -> {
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
                if (fingerTapUndo && pinched && !moved && maxPointers in 2..3 && e.eventTime - downTime < TAP_MS) {
                    if (maxPointers == 2) undo() else redo()
                    onNote(if (maxPointers == 2) "Rückgängig" else "Wiederholt")
                }
                velocity?.recycle(); velocity = null
                if (eraserX >= 0f) { eraserX = -1f; eraserY = -1f; invalidate() }
                mode = Mode.NONE
            }
            MotionEvent.ACTION_CANCEL -> { cancelAction(); eraserX = -1f; eraserY = -1f; mode = Mode.NONE }
        }
        return true
    }

    /** What a touch at (x, y) does to the selection: scale/rotate handle, move (inside), or null (outside). */
    private fun selectionHit(x: Float, y: Float): Mode? {
        if (!hasSelection) return null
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

    private fun normTilt(rad: Float) = ((rad - 0.35f) / 0.85f).coerceIn(0f, 1f)

    // Android 14+: system predictor; before (Tab S7+, Android 13): Kalman filter from the library.
    private val predictor = MotionEventPredictor.newInstance(this)
    private var writePointerId = MotionEvent.INVALID_POINTER_ID

    private fun startStroke(e: MotionEvent, pen: Boolean) {
        n = 0
        shaped = false
        writePointerId = e.getPointerId(0)
        rulerEdge = Float.NaN
        if (ruler) {
            val half = RULER_DP * resources.displayMetrics.density / 2
            val across = rulerAcross(e.x, e.y)
            val edge = if (across < 0) -half else half
            if (abs(across - edge) <= RULER_SNAP_DP * resources.displayMetrics.density) rulerEdge = edge
        }
        holdX = e.x; holdY = e.y
        if (shapeRecognition) postDelayed(holdToShape, shapeHoldMs)
        lastP = if (pen) e.pressure else FINGER_PRESSURE
        lastTilt = if (pen && tool == Tool.PENCIL) normTilt(e.getAxisValue(MotionEvent.AXIS_TILT)) else 0f
        hasTilt = lastTilt > 0.01f
        val w = if (tool == Tool.HIGHLIGHTER) Ink.HIGHLIGHTER_WIDTH else size
        val nb = notebook
        val dark = nb != null && pageIndex in nb.pages.indices && isDark(nb, nb.pages[pageIndex])
        wet.begin(tool, if (dark) Ink.onDark(color) else color, w, pageMatrix(pageIndex), bounded = !endless, darkPaper = dark)
        addPoint(e.x, e.y, lastP, lastTilt)
        wet.add(pts, 1, if (tool == Tool.PENCIL) strokeTilts else null)
    }

    /** Predicted pen positions in page coordinates (at current smoothed pressure/tilt) to hide display latency. */
    private fun predictedPoints(pencil: Boolean): Triple<FloatArray?, Int, FloatArray?> {
        val ev = runCatching { predictor.predict() }.getOrNull() ?: return Triple(null, 0, null)
        try {
            val idx = ev.findPointerIndex(writePointerId)
            if (idx < 0) return Triple(null, 0, null)
            val total = ev.historySize + 1
            val out = FloatArray(total * 3)
            val tilts = if (pencil) FloatArray(total) else null
            var count = 0
            var prevX = if (n > 0) pts[3 * n - 3] else 0f
            var prevY = if (n > 0) pts[3 * n - 2] else 0f
            val a = if (rulerEdge.isNaN()) smoothLevel.ema else 0f
            fun append(sx: Float, sy: Float) {
                if (rulerEdge.isNaN()) { tmp[0] = sx; tmp[1] = sy } else snapToRuler(sx, sy)
                toPage.mapPoints(tmp)
                if (a > 0f && (n > 0 || count > 0)) {
                    tmp[0] = a * prevX + (1f - a) * tmp[0]
                    tmp[1] = a * prevY + (1f - a) * tmp[1]
                }
                prevX = tmp[0]; prevY = tmp[1]
                out[3 * count] = tmp[0]
                out[3 * count + 1] = tmp[1]
                out[3 * count + 2] = lastP
                if (tilts != null) tilts[count] = lastTilt
                count++
            }
            for (h in 0 until ev.historySize) append(ev.getHistoricalX(idx, h), ev.getHistoricalY(idx, h))
            append(ev.getX(idx), ev.getY(idx))
            return Triple(out, count, tilts)
        } finally {
            ev.recycle()
        }
    }

    private var shaped = false
    private var holdX = 0f
    private var holdY = 0f
    private val holdToShape = Runnable {
        if (mode != Mode.WRITE || shaped || !rulerEdge.isNaN()) return@Runnable
        val shape = Shapes.recognize(pts, n) ?: return@Runnable
        shaped = true
        n = shape.size / 3
        if (pts.size < shape.size) pts = pts.copyOf(shape.size)
        System.arraycopy(shape, 0, pts, 0, shape.size)
        wet.replace(pts, n)
    }

    private fun moveStroke(e: MotionEvent, predict: Boolean = true) {
        if (shaped) return // the shape stays as recognized until the pen lifts
        if (shapeRecognition && hypot(e.x - holdX, e.y - holdY) > HOLD_SLOP_PX) {
            holdX = e.x; holdY = e.y
            removeCallbacks(holdToShape)
            postDelayed(holdToShape, shapeHoldMs)
        }
        val pen = isPen(e, 0)
        val pencil = pen && tool == Tool.PENCIL
        val start = n
        for (h in 0 until e.historySize) {
            val t = if (pencil) normTilt(e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h)) else 0f
            addPoint(e.getHistoricalX(0, h), e.getHistoricalY(0, h), if (pen) e.getHistoricalPressure(0, h) else FINGER_PRESSURE, t)
        }
        val t = if (pencil) normTilt(e.getAxisValue(MotionEvent.AXIS_TILT)) else 0f
        addPoint(e.x, e.y, if (pen) e.pressure else FINGER_PRESSURE, t)
        val (predPts, predCount, predTilts) = if (predict && motionPrediction) predictedPoints(pencil) else Triple(null, 0, null)
        if (n > start || predCount > 0) wet.add(
            pts,
            n - start,
            if (tool == Tool.PENCIL) strokeTilts else null,
            predPts,
            predCount,
            predTilts,
            offset = start,
        )
    }

    private fun addPoint(x: Float, y: Float, pressure: Float, tilt: Float = 0f) {
        if (rulerEdge.isNaN()) { tmp[0] = x; tmp[1] = y } else snapToRuler(x, y)
        toPage.mapPoints(tmp)
        if (n > 0 && rulerEdge.isNaN() && smoothLevel.ema > 0f) {
            val a = smoothLevel.ema
            tmp[0] = a * pts[3 * n - 3] + (1f - a) * tmp[0]
            tmp[1] = a * pts[3 * n - 2] + (1f - a) * tmp[1]
        }
        // Skip points closer than ~a quarter screen pixel (smaller when live stabilizer is strong so slow lines don't stall).
        val minD = if (smoothLevel.ema > 0.5f) 0.1f / scale else 0.25f / scale
        if (n > 0 && hypot(tmp[0] - pts[3 * n - 3], tmp[1] - pts[3 * n - 2]) < minD) return
        val p = pressureSmoothing * lastP + (1 - pressureSmoothing) * pressure
        lastP = p
        val t = pressureSmoothing * lastTilt + (1 - pressureSmoothing) * tilt
        lastTilt = t
        if (t > 0.01f) hasTilt = true
        if (pts.size < (n + 1) * 3) pts = pts.copyOf(pts.size * 2)
        if (strokeTilts.size < n + 1) strokeTilts = strokeTilts.copyOf(strokeTilts.size * 2)
        pts[3 * n] = tmp[0]; pts[3 * n + 1] = tmp[1]; pts[3 * n + 2] = p
        strokeTilts[n] = t
        n++
    }

    private fun finishStroke(nb: Notebook, e: MotionEvent) {
        removeCallbacks(holdToShape)
        moveStroke(e, predict = false)
        val w = if (tool == Tool.HIGHLIGHTER) Ink.HIGHLIGHTER_WIDTH else size
        val tilts = if (tool == Tool.PENCIL && hasTilt && !shaped) strokeTilts.copyOf(n) else null
        var out = pts.copyOf(n * 3)
        var outCount = n
        if (!shaped && rulerEdge.isNaN() && smoothLevel.passes > 0 && outCount >= 3) {
            // Decimate overly dense points first (non-pencil) so Laplacian passes smooth over real mm distances.
            if (tool != Tool.PENCIL && smoothLevel.minStep > 0f) {
                val kept = FloatArray(outCount * 3)
                kept[0] = out[0]; kept[1] = out[1]; kept[2] = out[2]
                var k = 1
                for (i in 1 until outCount - 1) {
                    val x = out[3 * i]; val y = out[3 * i + 1]
                    if (hypot(x - kept[3 * k - 3], y - kept[3 * k - 2]) >= smoothLevel.minStep) {
                        kept[3 * k] = x; kept[3 * k + 1] = y; kept[3 * k + 2] = out[3 * i + 2]
                        k++
                    }
                }
                kept[3 * k] = out[3 * (outCount - 1)]
                kept[3 * k + 1] = out[3 * (outCount - 1) + 1]
                kept[3 * k + 2] = out[3 * (outCount - 1) + 2]
                k++
                if (k >= 3) { out = kept.copyOf(k * 3); outCount = k }
            }
            val buf = FloatArray(outCount * 2)
            repeat(smoothLevel.passes) {
                for (i in 1 until outCount - 1) {
                    buf[2 * i] = 0.25f * out[3 * (i - 1)] + 0.5f * out[3 * i] + 0.25f * out[3 * (i + 1)]
                    buf[2 * i + 1] = 0.25f * out[3 * (i - 1) + 1] + 0.5f * out[3 * i + 1] + 0.25f * out[3 * (i + 1) + 1]
                }
                for (i in 1 until outCount - 1) {
                    out[3 * i] = buf[2 * i]
                    out[3 * i + 1] = buf[2 * i + 1]
                }
            }
        }
        val s = Stroke(tool, color, w, out, tilts)
        val page = nb.pages[pageIndex]
        page.strokes.add(s)
        push(Add(page, s)) // invalidates: the page shows the stroke in the same frame the overlay leaves
        wet.end()
    }

    private fun eraseAt(nb: Notebook, x: Float, y: Float) {
        eraserX = x; eraserY = y
        tmp[0] = x; tmp[1] = y
        toPage.mapPoints(tmp)
        val page = nb.pages[pageIndex]
        val r = eraserRadiusDp * resources.displayMetrics.density / scale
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
        if (hit) page.version++
        invalidate()
    }

    /** Drops the running stroke or erase (palm, second finger). */
    private fun cancelAction() {
        removeCallbacks(holdToShape)
        if (mode == Mode.WRITE) wet.end()
        if (mode == Mode.LASER) endLaser()
        if (mode == Mode.LASSO) { lassoPath.rewind(); lassoXY.clear(); selPage = -1; invalidate() }
        if (mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE || mode == Mode.SEL_ROTATE) endDrag(cancel = true)
        if (mode == Mode.ITEM_MOVE || mode == Mode.ITEM_SCALE || mode == Mode.ITEM_ROTATE) notebook!!.pages[pageIndex].run {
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
        val free = height - insetTop - insetBottom
        val minY = if (ch + 2 * pad <= free) (insetTop + (free - ch) / 2).toInt() else (height - insetBottom - ch - pad).toInt()
        val maxY = if (ch + 2 * pad <= free) minY else (insetTop + pad).toInt()
        scroller.fling(scrollX0.toInt(), scrollY0.toInt(), vx.toInt(), vy.toInt(),
            min(width - cw - pad, pad).toInt(), max(width - cw - pad, pad).toInt(),
            minY, maxY)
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
