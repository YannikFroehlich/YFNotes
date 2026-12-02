package de.yfserver.notes

import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.Ink as MlInk
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device handwriting search using ML Kit Digital Ink Recognition (de-DE).
 *
 * Groups non-highlighter strokes on a page into horizontal lines so multi-line pages recognize cleanly,
 * caches recognized text per (pageId, version), and always includes typed [TextItem] content even before
 * the recognition model is downloaded.
 */
object HandwritingSearch {
    private const val TAG = "HandwritingSearch"
    private const val LINE_GAP = 32f // vertical gap (page units) separating lines of handwriting

    data class Hit(val pageIndex: Int, val snippet: String)

    private val model: DigitalInkRecognitionModel? by lazy {
        runCatching {
            DigitalInkRecognitionModelIdentifier.fromLanguageTag("de-DE")
                ?.let { DigitalInkRecognitionModel.builder(it).build() }
        }.getOrNull()
    }

    private var recognizer: DigitalInkRecognizer? = null
    // Key: page.id -> Pair(page.version, recognized handwriting text)
    private val cache = ConcurrentHashMap<Long, Pair<Int, String>>()

    /** Ensures the German digital-ink model is present on device (downloads once if needed). */
    fun ensureModel(onStatus: (String) -> Unit, onReady: () -> Unit, onError: (String) -> Unit) {
        val m = model ?: return onError("Texterkennung auf diesem Gerät nicht verfügbar")
        val mgr = RemoteModelManager.getInstance()
        mgr.isModelDownloaded(m).addOnSuccessListener { downloaded ->
            if (downloaded) {
                if (recognizer == null) {
                    recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build())
                }
                onReady()
            } else {
                onStatus("Sprachmodell (Deutsch) wird geladen …")
                val cond = DownloadConditions.Builder().build()
                mgr.download(m, cond)
                    .addOnSuccessListener {
                        recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build())
                        onReady()
                    }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "model download failed", e)
                        onError("Sprachmodell konnte nicht geladen werden (Internet nötig)")
                    }
            }
        }.addOnFailureListener { e ->
            Log.w(TAG, "model check failed", e)
            onError("Sprachmodell konnte nicht geprüft werden")
        }
    }

    /**
     * Searches all pages of [nb] for [query] (case-insensitive) across typed text and recognized handwriting.
     * Calls [onDone] with matching pages and a short snippet around the match.
     */
    fun searchNotebook(
        nb: Notebook,
        query: String,
        onStatus: (String) -> Unit,
        onDone: (List<Hit>, String?) -> Unit,
    ) {
        val q = query.trim()
        if (q.isEmpty()) { onDone(emptyList(), null); return }
        val pages = nb.pages.toList()
        val hasInk = pages.any { p -> p.strokes.any { it.tool != Tool.HIGHLIGHTER } }
        if (!hasInk) {
            onDone(matchPages(pages, q), null)
            return
        }
        ensureModel(
            onStatus = onStatus,
            onReady = {
                recognizePages(pages, 0, onStatus) {
                    onDone(matchPages(pages, q), null)
                }
            },
            onError = { err ->
                // Fall back to typed text search even if the handwriting model is unavailable offline.
                onDone(matchPages(pages, q), err)
            },
        )
    }

    private fun matchPages(pages: List<Page>, query: String): List<Hit> {
        val qLower = query.lowercase()
        val hits = ArrayList<Hit>()
        for ((idx, page) in pages.withIndex()) {
            val parts = ArrayList<String>()
            for (item in page.items) if (item is TextItem && item.text.isNotBlank()) parts += item.text
            cache[page.id]?.takeIf { it.first == page.version }?.second?.takeIf { it.isNotBlank() }?.let { parts += it }
            val full = parts.joinToString("\n")
            val pos = full.lowercase().indexOf(qLower)
            if (pos >= 0) {
                val start = maxOf(0, pos - 28)
                val end = minOf(full.length, pos + query.length + 36)
                val prefix = if (start > 0) "…" else ""
                val suffix = if (end < full.length) "…" else ""
                val snippet = prefix + full.substring(start, end).replace('\n', ' ').trim() + suffix
                hits += Hit(idx, snippet)
            }
        }
        return hits
    }

    private fun recognizePages(pages: List<Page>, index: Int, onStatus: (String) -> Unit, done: () -> Unit) {
        if (index >= pages.size) { done(); return }
        val page = pages[index]
        val cached = cache[page.id]
        val inkStrokes = page.strokes.filter { it.tool != Tool.HIGHLIGHTER && it.count > 0 }
        if (inkStrokes.isEmpty()) {
            cache[page.id] = page.version to ""
            recognizePages(pages, index + 1, onStatus, done)
            return
        }
        if (cached != null && cached.first == page.version) {
            recognizePages(pages, index + 1, onStatus, done)
            return
        }
        onStatus("Erkenne Handschrift (Seite ${index + 1}/${pages.size}) …")
        val lines = groupLines(inkStrokes)
        recognizeLines(lines, 0, StringBuilder()) { text ->
            cache[page.id] = page.version to text
            recognizePages(pages, index + 1, onStatus, done)
        }
    }

    /** Groups strokes into horizontal line bands sorted top-to-bottom so ML Kit reads multi-line pages accurately. */
    private fun groupLines(strokes: List<Stroke>): List<List<Stroke>> {
        val sorted = strokes.sortedBy { it.bounds[1] }
        val bands = ArrayList<Pair<FloatArray, MutableList<Stroke>>>() // [top, bottom] -> strokes
        for (s in sorted) {
            val top = s.bounds[1]; val bot = s.bounds[3]
            val band = bands.firstOrNull { (range, _) -> top <= range[1] + LINE_GAP && bot >= range[0] - LINE_GAP }
            if (band != null) {
                band.first[0] = minOf(band.first[0], top)
                band.first[1] = maxOf(band.first[1], bot)
                band.second += s
            } else {
                bands += floatArrayOf(top, bot) to mutableListOf(s)
            }
        }
        return bands.sortedBy { it.first[0] }.map { it.second }
    }

    private fun recognizeLines(lines: List<List<Stroke>>, i: Int, acc: StringBuilder, done: (String) -> Unit) {
        val rec = recognizer
        if (rec == null || i >= lines.size) { done(acc.toString()); return }
        val builder = MlInk.builder()
        var t = 0L
        for (s in lines[i]) {
            val sb = MlInk.Stroke.builder()
            for (k in 0 until s.count) {
                sb.addPoint(MlInk.Point.create(s.pts[3 * k], s.pts[3 * k + 1], t))
                t += 8L
            }
            builder.addStroke(sb.build())
            t += 40L
        }
        rec.recognize(builder.build())
            .addOnSuccessListener { result ->
                val text = result.candidates.firstOrNull()?.text?.trim()
                if (!text.isNullOrEmpty()) {
                    if (acc.isNotEmpty()) acc.append('\n')
                    acc.append(text)
                }
                recognizeLines(lines, i + 1, acc, done)
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "line recognition failed", e)
                recognizeLines(lines, i + 1, acc, done)
            }
    }
}
