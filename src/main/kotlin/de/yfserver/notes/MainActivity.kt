package de.yfserver.notes

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import androidx.core.content.FileProvider
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

private const val AUTOSAVE_DELAY_MS = 800L
private const val PICK_PDF = 1
private const val PICK_IMAGE = 4
private const val PICK_PDF_ADD = 5
private val TEXT_SIZES = floatArrayOf(18f, 26f, 40f) // page units (4.5, 6.5, 10 mm), by pen size
private const val MAX_FAVORITES = 8
/** Quick settings tile and launcher shortcut: open the "Eingang" notebook on a fresh page. */
/** Lasso "Kopieren": strokes and items, kept while the app runs; [nb] owns the pictures' files. */
private object Clip { var nb = 0L; var strokes: List<Stroke> = emptyList(); var items: List<Item> = emptyList() }

const val ACTION_QUICK_NOTE = "de.yfserver.notes.QUICK_NOTE"
private val TOOL_NAMES = mapOf(Tool.PEN to "Füller", Tool.BALLPOINT to "Kugelschreiber", Tool.PENCIL to "Bleistift", Tool.HIGHLIGHTER to "Textmarker")
private val TOOL_ICONS = mapOf(Tool.PEN to R.drawable.ic_feather, Tool.BALLPOINT to R.drawable.ic_pen, Tool.PENCIL to R.drawable.ic_pencil, Tool.HIGHLIGHTER to R.drawable.ic_brush)
private const val BACKUP_TO = 2
private const val RESTORE_FROM = 3
private val PAPER_NAMES = mapOf(Paper.BLANK to "Leer", Paper.LINED to "Liniert", Paper.GRID to "Kariert", Paper.DOTS to "Gepunktet",
    Paper.CORNELL to "Cornell", Paper.TODO to "To-do", Paper.MUSIC to "Notenlinien", Paper.WEEK to "Wochenplaner")

/**
 * Two screens in one activity, built in code like YFPaint: the library (grid of notebooks) and the editor
 * (NoteView with the low-latency overlay and a floating toolbar). Colors are read at build time through getColor,
 * so a dark mode switch (uiMode in configChanges) just rebuilds the current screen.
 */
class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var settings: Settings
    private val ui = Handler(Looper.getMainLooper())
    private var open: Notebook? = null
    private var noteView: NoteView? = null
    private var wet: WetInk? = null
    private val autosave = Runnable { open?.let { store.save(it) } }
    private var undoBtn: ImageButton? = null
    private var redoBtn: ImageButton? = null
    private var titleView: TextView? = null
    private var lastCardRect: RectF? = null
    private var focusMode = false
    private var setFocusMode: ((Boolean, Boolean) -> Unit)? = null
    private var bindHover: ((View, () -> String) -> Unit)? = null
    private var hideHover: (() -> Unit)? = null

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private val compact get() = resources.configuration.screenWidthDp < 520
    private val SURFACE get() = getColor(R.color.surface)
    private val TEXT get() = getColor(R.color.text)
    private val MUTED get() = getColor(R.color.muted)
    private val ACCENT get() = getColor(R.color.accent)
    private val BORDER get() = getColor(R.color.border)
    private val RAISED get() = getColor(R.color.raised)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        settings = Settings(prefs)
        // Debug builds check the shape recognizer once (Shapes.selfTest throws if a threshold change broke it).
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) Shapes.selfTest()
        showLibrary()
        // Cold start from the tile: the editor (with its low-latency surface) only after the first frame is on screen,
        // otherwise the start never leaves the splash screen.
        if (intent?.action == ACTION_QUICK_NOTE || intent?.action == Intent.ACTION_SEND) window.decorView.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                ui.post { if (intent?.action == Intent.ACTION_SEND) handleShare(intent) else quickNote() }
                return true
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_QUICK_NOTE) quickNote()
        if (intent.action == Intent.ACTION_SEND) handleShare(intent)
    }

    /** A picture or PDF shared from another app: asks into which notebook (a PDF may also become a new one). */
    private fun handleShare(intent: Intent) {
        val uri = (if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)) ?: return
        intent.action = null // handled: not again after a configuration change
        val type = intent.type ?: contentResolver.getType(uri).orEmpty()
        val pdf = type == "application/pdf"
        if (!pdf && !type.startsWith("image/")) { toast("Nur Bilder und PDFs lassen sich übernehmen"); return }
        store.list { all -> ui.post {
            val targets = all.filter { !pdf || !it.canvas } // PDF pages need a notebook with pages
            val labels = (if (pdf) listOf("Neues Notizbuch") else emptyList()) + targets.map { it.name }
            if (labels.isEmpty()) { toast("Erst ein Notizbuch anlegen"); return@post }
            AlertDialog.Builder(this).setTitle(if (pdf) "PDF übernehmen in …" else "Bild einfügen in …")
                .setItems(labels.toTypedArray()) { _, i ->
                    if (pdf && i == 0) { importPdf(uri); return@setItems }
                    val id = targets[i - if (pdf) 1 else 0].id
                    val add = { noteView?.post { if (pdf) addPdf(uri) else addImage(uri) } }
                    if (open?.id == id) add() else {
                        ui.removeCallbacks(autosave)
                        open?.let { store.save(it) }
                        openNotebook(id) { add() }
                    }
                }
                .setNegativeButton("Abbrechen", null).show()
        } }
    }

    /** Opens the inbox notebook ("Eingang", made on first use) at an empty page at its end. */
    private fun quickNote() {
        ui.removeCallbacks(autosave)
        open?.let { store.save(it) }
        fun show(nb: Notebook) {
            store.loaded(nb)
            showEditor(nb)
            val view = noteView ?: return
            view.post {
                val last = nb.pages.last()
                if (last.strokes.isNotEmpty() || last.items.isNotEmpty() || last.pdf != null) view.addPage()
                view.showPage(nb.pages.size - 1)
            }
        }
        fun create() = store.create("Eingang", Paper.LINED, false).also { prefs.edit().putLong("inbox_id", it.id).apply() }
        val id = prefs.getLong("inbox_id", 0L)
        if (id == 0L || !store.dir(id).exists()) show(create())
        else store.load(id) { nb -> ui.post { show(nb ?: create()) } }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(autosave)
        open?.let { store.save(it) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        systemBars()
        val nb = open
        if (nb != null) showEditor(nb, keepView = true) else showLibrary()
    }

    private fun night() =
        resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** Window and bar colors follow dark mode; the theme only sets them when the window is made (uiMode is handled here). */
    private fun systemBars() {
        val bg = getColor(R.color.bg)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bg))
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.decorView.windowInsetsController?.setSystemBarsAppearance(if (night()) 0 else light, light)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (open != null) {
            if (focusMode) setFocusMode?.invoke(false, true) else closeEditor()
        } else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------------- library ----------------

    private fun showLibrary(sync: Boolean = true) {
        if (sync) syncNow(manual = false)
        val grid = GridLayout(this).apply {
            columnCount = maxOf(2, (resources.configuration.screenWidthDp - 48) / 220)
            useDefaultMargins = false
        }
        var render: () -> Unit = {}
        // Search by name, folder and tags over all notebooks (the folder/tag filter is set aside while it has text).
        val search = EditText(this).apply {
            hint = "Notizbücher durchsuchen …"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT
            setText(libQuery); visibility = if (libQuery.isEmpty()) View.GONE else View.VISIBLE
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { libQuery = e.toString().trim(); render() }
            })
        }
        val side = px(if (compact) 16 else 24)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(side, px(if (compact) 16 else 24), side, px(8))
            addView(ImageView(context).apply { setImageResource(R.drawable.logo) }, LinearLayout.LayoutParams(px(36), px(36)))
            addView(TextView(context).apply {
                text = "YFNotes"; textSize = 24f; setTextColor(TEXT); setPadding(px(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // Phones: just the plus, the label doesn't fit next to the name.
            addView(pill(if (compact) "" else "Neues Notizbuch", R.drawable.ic_plus) { newNotebook() }
                .apply { contentDescription = "Neues Notizbuch" })
            addView(iconButton(R.drawable.ic_search, "Notizbücher durchsuchen") {
                if (search.visibility == View.VISIBLE) { search.setText(""); search.visibility = View.GONE; hideKeyboard(search) } // closes and clears
                else { search.visibility = View.VISIBLE; search.requestFocus(); showKeyboard(search) }
            }, LinearLayout.LayoutParams(px(44), px(44)).apply { marginStart = px(8) })
            addView(iconButton(R.drawable.ic_more, "Mehr") {}.apply {
                setOnClickListener { v ->
                    showMenu(v, listOf(
                        MenuItem("Einstellungen", R.drawable.ic_settings) { settingsDialog() },
                        MenuItem("PDF importieren", R.drawable.ic_file_plus) { pick(PICK_PDF, "application/pdf") },
                        MenuItem("Papierkorb", R.drawable.ic_trash) { trashDialog() },
                        MenuItem("Alle sichern (ZIP)", R.drawable.ic_archive) { backupAll() },
                        MenuItem("Wiederherstellen (ZIP)", R.drawable.ic_archive_restore) { pick(RESTORE_FROM, "application/zip") },
                        MenuItem(if (syncUrl.isEmpty()) "Sync einrichten" else "Sync …", R.drawable.ic_upload) { syncSettings() },
                    ))
                }
            }, LinearLayout.LayoutParams(px(44), px(44)).apply { marginStart = px(8) })
        }
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(side, px(4), side, px(8)) }
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; visibility = View.GONE; addView(filters)
        }
        val empty = TextView(this).apply {
            text = "Noch keine Notizbücher. Oben rechts eins anlegen."
            setTextColor(MUTED); textSize = 16f; setPadding(side, px(24), side, px(24)); visibility = View.GONE
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            safeArea()
            setBackgroundColor(getColor(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(header)
                addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(side, 0, side, px(8))
                })
                addView(filterScroll)
                addView(empty)
                addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    val gm = px(if (compact) 8 else 16)
                    setMargins(gm, 0, gm, px(24))
                })
            })
        })
        store.list { all -> ui.post {
            if (open != null) return@post
            libraryList = all
            val folders = all.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
            val tags = all.flatMap { it.tags }.distinct().sorted()
            // A filter whose folder or tag is gone (moved, synced away) falls back to all.
            if (libFilter.startsWith("f:") && libFilter.drop(2) !in folders || libFilter.startsWith("t:") && libFilter.drop(2) !in tags) libFilter = ""
            filters.removeAllViews()
            filterScroll.visibility = if (folders.isEmpty() && tags.isEmpty()) View.GONE else View.VISIBLE
            for ((key, label) in listOf("" to "Alle") + folders.map { "f:$it" to it } + tags.map { "t:$it" to "#$it" }) filters.addView(TextView(this).apply {
                text = label; textSize = 14f; setPadding(px(14), px(7), px(14), px(7))
                if (key.startsWith("f:")) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_folder, 0, 0, 0); compoundDrawablePadding = px(6)
                }
                val on = key == libFilter
                background = rounded(if (on) ACCENT else RAISED, px(16))
                setTextColor(if (on) getColor(R.color.on_accent) else TEXT)
                compoundDrawableTintList = ColorStateList.valueOf(if (on) getColor(R.color.on_accent) else MUTED)
                springy(0.95f)
                setOnClickListener { libFilter = key; showLibrary(sync = false) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = px(8) })
            var first = true
            render = {
                val q = libQuery
                val list = when {
                    q.isNotEmpty() -> all.filter { i ->
                        i.name.contains(q, ignoreCase = true) || i.folder.contains(q, ignoreCase = true) || i.tags.any { it.contains(q.trimStart('#'), ignoreCase = true) }
                    }
                    libFilter.startsWith("f:") -> all.filter { it.folder == libFilter.drop(2) }
                    libFilter.startsWith("t:") -> all.filter { libFilter.drop(2) in it.tags }
                    else -> all
                }
                filterScroll.alpha = if (q.isEmpty()) 1f else 0.4f // the filter doesn't apply while searching
                grid.layoutTransition = null
                grid.removeAllViews()
                empty.text = when {
                    all.isEmpty() -> "Noch keine Notizbücher. Oben rechts eins anlegen."
                    q.isNotEmpty() -> "Nichts gefunden für „$q“."
                    else -> "Hier ist noch nichts. „Neues Notizbuch“ legt eins hier an."
                }
                empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                val avail = grid.width.takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - px(if (compact) 16 else 32))
                val col = avail / grid.columnCount
                for ((k, info) in list.withIndex()) {
                    val card = notebookCard(info, col)
                    if (first) card.apply { // cards fly in once, not on every typed letter
                        alpha = 0f
                        translationY = 24 * dp
                        animate().alpha(1f).translationY(0f).setStartDelay(50L + 35L * minOf(k, 8))
                            .setDuration(Motion.ENTER_MS).setInterpolator(Spring())
                    }
                    grid.addView(card, GridLayout.LayoutParams().apply { width = col })
                }
                first = false
                grid.post { grid.layoutTransition = Motion.smoothLayout() }
            }
            render()
        } }
    }

    private fun notebookCard(info: NotebookInfo, width: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(8), px(8), px(8), px(8))
        springy(0.96f)
        val thumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Ink.PAPER, px(10), BORDER)
            clipToOutline = true
            BitmapFactory.decodeFile(info.thumb.path)?.let { setImageBitmap(it) }
        }
        addView(thumb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            height = ((width - px(16)) * PAGE_H / PAGE_W).toInt().coerceAtMost(px(300)) // page-shaped in its column
        })
        addView(TextView(context).apply {
            text = info.name; setTextColor(TEXT); textSize = 16f; setPadding(px(4), px(8), px(4), 0); maxLines = 1
            if (info.pinned) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_pin, 0, 0, 0); compoundDrawablePadding = px(4)
                compoundDrawableTintList = ColorStateList.valueOf(ACCENT)
            }
        })
        addView(TextView(context).apply {
            text = listOfNotNull(
                info.folder.takeIf { it.isNotEmpty() && !libFilter.startsWith("f:") },
                if (info.canvas) "Leinwand" else if (info.pages == 1) "1 Seite" else "${info.pages} Seiten",
                DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(info.modified)),
            ).joinToString(" · ")
            setTextColor(MUTED); textSize = 13f; setPadding(px(4), 0, px(4), 0); maxLines = 1
        })
        if (info.tags.isNotEmpty()) addView(TextView(context).apply {
            text = info.tags.joinToString(" ") { "#$it" }; setTextColor(ACCENT); textSize = 13f; setPadding(px(4), 0, px(4), 0); maxLines = 1
        })
        setOnClickListener { flyOpen(info, thumb) }
        setOnLongClickListener { v ->
            showMenu(v, listOf(
                MenuItem(if (info.pinned) "Lösen" else "Anheften", R.drawable.ic_pin) {
                    store.setPinned(info.id, !info.pinned) { ui.post { showLibrary(sync = false) } }
                },
                MenuItem("Umbenennen", R.drawable.ic_pen) { rename(info) },
                MenuItem("Duplizieren …", R.drawable.ic_duplicate) { duplicate(info) },
                MenuItem("In Ordner …", R.drawable.ic_file) { chooseFolder(info) },
                MenuItem("Tags …", R.drawable.ic_bookmark) { editTags(info) },
                MenuItem("Löschen", R.drawable.ic_trash, danger = true) { confirmDelete(info) },
            ))
            true
        }
    }

    private fun newNotebook() {
        val name = EditText(this).apply { setText("Notizbuch"); selectAll(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        var paper = settings.defaultPaper
        var canvas = settings.defaultCanvas
        if (canvas && paper.ordinal >= Paper.PATTERNS) paper = Paper.LINED
        /** One row of choice chips; [picked] tells which label is on. */
        val refreshAll = ArrayList<() -> Unit>()
        fun chips(labels: List<String>, picked: () -> Int, pick: (Int) -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, px(12), 0, 0)
            refreshAll += { for (i in 0 until childCount) (getChildAt(i) as TextView).let { chip ->
                val on = i == picked()
                chip.background = rounded(if (on) ACCENT else RAISED, px(16))
                chip.setTextColor(if (on) getColor(R.color.on_accent) else TEXT)
            } }
            for ((i, l) in labels.withIndex()) addView(TextView(context).apply {
                text = l; setPadding(px(14), px(8), px(14), px(8)); textSize = 14f
                setOnClickListener { pick(i); refreshAll.forEach { it() } }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = px(8) })
        }
        var templates: View? = null
        fun scroll(v: View) = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(v) }
        val kinds = chips(listOf("Seiten (A4)", "Endlose Leinwand"), { if (canvas) 1 else 0 }) {
            canvas = it == 1
            if (canvas && paper.ordinal >= Paper.PATTERNS) paper = Paper.LINED // templates are A4 pages
            (templates?.parent as? View)?.visibility = if (canvas) View.GONE else View.VISIBLE
        }
        val all = Paper.entries
        val papers = chips(all.take(Paper.PATTERNS).map { PAPER_NAMES.getValue(it) }, { paper.ordinal }) { paper = all[it] }
        templates = chips(all.drop(Paper.PATTERNS).map { PAPER_NAMES.getValue(it) }, { paper.ordinal - Paper.PATTERNS }) { paper = all[Paper.PATTERNS + it] }
        val templatesScroll = scroll(templates!!).apply { visibility = if (canvas) View.GONE else View.VISIBLE }
        refreshAll.forEach { it() }
        val filter = libFilter
        AlertDialog.Builder(this)
            .setTitle("Neues Notizbuch")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(px(24), px(8), px(24), 0)
                addView(name); addView(scroll(kinds)); addView(scroll(papers)); addView(templatesScroll)
            })
            .setPositiveButton("Anlegen") { _, _ ->
                // Made inside the folder or tag the library shows, so it doesn't vanish from view.
                val nb = store.create(name.text.toString().trim().ifEmpty { "Notizbuch" }, paper, canvas,
                    folder = if (filter.startsWith("f:")) filter.drop(2) else "", tags = if (filter.startsWith("t:")) listOf(filter.drop(2)) else emptyList())
                store.loaded(nb)
                showEditor(nb)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /** Library filter: "" all, "f:<folder>" or "t:<tag>"; kept across starts. */
    private var libFilter: String
        get() = prefs.getString("library_filter", "") ?: ""
        set(v) { prefs.edit().putString("library_filter", v).apply() }
    private var libraryList: List<NotebookInfo> = emptyList()
    private var libQuery = "" // library search, kept while the app runs

    private fun showKeyboard(v: View) = getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(v, 0)
    private fun hideKeyboard(v: View) = getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)

    private fun chooseFolder(info: NotebookInfo) {
        val folders = libraryList.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
        val labels = listOf("Kein Ordner") + folders + "Neuer Ordner …"
        fun put(f: String) = store.setFolder(info.id, f) { ui.post { showLibrary(sync = false) } }
        AlertDialog.Builder(this).setTitle("„${info.name}“ in Ordner")
            .setSingleChoiceItems(labels.toTypedArray(), if (info.folder.isEmpty()) 0 else folders.indexOf(info.folder) + 1) { d, i ->
                d.dismiss()
                when (i) {
                    0 -> put("")
                    labels.size - 1 -> {
                        val name = EditText(this).apply { hint = "Name des Ordners"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
                        AlertDialog.Builder(this).setTitle("Neuer Ordner")
                            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(name) })
                            .setPositiveButton("OK") { _, _ -> name.text.toString().trim().takeIf { it.isNotEmpty() }?.let { put(it) } }
                            .setNegativeButton("Abbrechen", null).show()
                        name.requestFocus()
                    }
                    else -> put(folders[i - 1])
                }
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun editTags(info: NotebookInfo) {
        val field = EditText(this).apply {
            setText(info.tags.joinToString(", ")); setSelection(text.length)
            hint = "z. B. Uni, Mathe"; inputType = InputType.TYPE_CLASS_TEXT
        }
        val known = libraryList.flatMap { it.tags }.distinct().sorted()
        AlertDialog.Builder(this).setTitle("Tags für „${info.name}“")
            .setMessage(if (known.isEmpty()) "Mit Komma trennen." else "Mit Komma trennen. Vorhanden: ${known.joinToString(", ")}")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(field) })
            .setPositiveButton("OK") { _, _ ->
                store.setTags(info.id, field.text.split(',')) { ui.post { showLibrary(sync = false) } }
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    /** Copy with everything, or as an empty template (same pages, papers and PDFs, nothing written). */
    private fun duplicate(info: NotebookInfo) {
        val name = EditText(this).apply { setText("${info.name} (Kopie)"); setSelectAllOnFocus(true); isSingleLine = true }
        fun go(keep: Boolean) = store.duplicate(info.id, name.text.toString().trim().ifEmpty { info.name }, keep) { id -> ui.post {
            if (id == null) toast("Duplizieren fehlgeschlagen") else { note(if (keep) "Kopie angelegt" else "Leere Kopie angelegt"); showLibrary(sync = false) }
        } }
        AlertDialog.Builder(this).setTitle("„${info.name}“ duplizieren")
            .setMessage("„Leer“ übernimmt Seiten, Papier, Vorlagen, PDF-Hintergründe und Lesezeichen, aber nichts Geschriebenes: zum Beispiel für einen Wochenplan jede Woche neu.")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(name) })
            .setPositiveButton("Mit Inhalt") { _, _ -> go(true) }
            .setNeutralButton("Leer (als Vorlage)") { _, _ -> go(false) }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun rename(info: NotebookInfo) {
        val name = EditText(this).apply { setText(info.name); selectAll() }
        AlertDialog.Builder(this).setTitle("Umbenennen")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(name) })
            .setPositiveButton("OK") { _, _ -> store.rename(info.id, name.text.toString().trim().ifEmpty { info.name }) { ui.post { showLibrary() } } }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun confirmDelete(info: NotebookInfo) {
        AlertDialog.Builder(this).setTitle("„${info.name}“ löschen?")
            .setMessage("Es kommt in den Papierkorb (Bibliothek → „…“) und lässt sich dort 30 Tage lang wiederherstellen.")
            .setPositiveButton("Löschen") { _, _ -> store.delete(info.id) { ui.post { showLibrary() } } }
            .setNegativeButton("Abbrechen", null).show()
    }

    /** Deleted notebooks: tap one to restore it or delete it for good. */
    private fun trashDialog() = store.trashList { list -> ui.post {
        if (list.isEmpty()) { toast("Der Papierkorb ist leer"); return@post }
        val fmt = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val labels = list.map { "${it.name} · ${it.pages} ${if (it.pages == 1) "Seite" else "Seiten"} · gelöscht ${fmt.format(Date(it.deleted))}" }
        AlertDialog.Builder(this).setTitle("Papierkorb")
            .setItems(labels.toTypedArray()) { _, i ->
                val t = list[i]
                AlertDialog.Builder(this).setTitle("„${t.name}“")
                    .setPositiveButton("Wiederherstellen") { _, _ -> store.untrash(t.id) { ok -> ui.post {
                        toast(if (ok) "„${t.name}“ wiederhergestellt" else "Wiederherstellen fehlgeschlagen"); showLibrary()
                    } } }
                    .setNeutralButton("Endgültig löschen") { _, _ -> confirmPurge("„${t.name}“ endgültig löschen?", t.id) }
                    .setNegativeButton("Abbrechen", null).show()
            }
            .setNeutralButton("Papierkorb leeren") { _, _ -> confirmPurge("Papierkorb leeren? ${list.size} ${if (list.size == 1) "Notizbuch wird" else "Notizbücher werden"} endgültig gelöscht.", null) }
            .setNegativeButton("Schließen", null).show()
    } }

    private fun confirmPurge(title: String, id: Long?) {
        AlertDialog.Builder(this).setTitle(title).setMessage("Das lässt sich nicht rückgängig machen.")
            .setPositiveButton("Endgültig löschen") { _, _ -> store.purge(id) { ui.post { toast("Endgültig gelöscht") } } }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun openNotebook(id: Long, animateEditor: Boolean = true, onReady: () -> Unit = {}) = store.load(id) { nb -> ui.post {
        if (nb == null) {
            toast("Notizbuch konnte nicht geöffnet werden")
            onReady()
        } else {
            store.loaded(nb)
            showEditor(nb, animateEditor = animateEditor)
            onReady()
        }
    } }

    /** Opens a notebook with YFPaint's hero fly-zoom transition: the thumbnail flies from its card to page 0. */
    private fun flyOpen(info: NotebookInfo, image: ImageView) {
        val bmp = (image.drawable as? BitmapDrawable)?.bitmap
        val content = findViewById<View>(android.R.id.content)
        if (bmp == null || !ValueAnimator.areAnimatorsEnabled() || content == null || content.width == 0) {
            openNotebook(info.id)
            return
        }
        val decor = window.decorView
        val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
        val card = IntArray(2).also { image.getLocationOnScreen(it) }.let {
            RectF(0f, 0f, image.width.toFloat(), image.height.toFloat()).apply {
                offset((it[0] - origin[0]).toFloat(), (it[1] - origin[1]).toFloat())
            }
        }
        lastCardRect = RectF(card)
        // Compute where page 0 lands in NoteView.fitWidth()
        val cPos = IntArray(2).also { content.getLocationOnScreen(it) }
        val s = content.width * (if (compact) 0.96f else 0.92f) / PAGE_W
        val pw = PAGE_W * s
        val ph = PAGE_H * s
        val left = (content.width - pw) / 2f + (cPos[0] - origin[0])
        val top = px(76) + PAGE_GAP * s + (cPos[1] - origin[1]) // ponytail: below a one-row bar; phones center the page, the fade hides the gap
        val target = RectF(left, top, left + pw, top + ph)

        val backdrop = ColorDrawable(getColor(R.color.bg)).apply { setBounds(0, 0, decor.width, decor.height) }
        val flyer = Flyer(bmp, card, px(10).toFloat(), target).apply { setBounds(0, 0, decor.width, decor.height) }
        decor.overlay.add(backdrop)
        decor.overlay.add(flyer)

        var landed = false
        var loaded = false
        fun finish() {
            if (!landed || !loaded) return
            ValueAnimator.ofInt(255, 0).apply {
                duration = Motion.FADE_MS
                addUpdateListener { flyer.alpha = it.animatedValue as Int }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) {
                        decor.overlay.remove(flyer)
                        decor.overlay.remove(backdrop)
                    }
                })
                start()
            }
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.ENTER_MS + 80
            interpolator = Spring()
            addUpdateListener { flyer.f = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    landed = true
                    finish()
                }
            })
            start()
        }
        ValueAnimator.ofInt(255, 0).apply {
            duration = 300
            interpolator = Motion.EASE
            addUpdateListener { backdrop.alpha = it.animatedValue as Int }
            start()
        }
        openNotebook(info.id, animateEditor = false) {
            loaded = true
            finish()
        }
    }

    private fun closeEditor() {
        ui.removeCallbacks(autosave)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val closing = open
        val view = noteView
        closing?.let { store.save(it) }
        focusMode = false; setFocusMode = null
        hideHover?.invoke(); bindHover = null; hideHover = null
        open = null; noteView = null; wet = null

        val decor = window.decorView
        // Render only NoteView (not WetInk's SurfaceView/LowLatencyCanvasView, which fails on software Canvas).
        val snap = if (view != null && view.width > 0 && view.height > 0 && ValueAnimator.areAnimatorsEnabled()) {
            runCatching {
                val sw = maxOf(1, view.width / 2)
                val sh = maxOf(1, view.height / 2)
                android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888).also { bmp ->
                    val c = android.graphics.Canvas(bmp)
                    c.scale(sw.toFloat() / view.width, sh.toFloat() / view.height)
                    view.draw(c)
                }
            }.getOrNull()
        } else null

        if (snap != null && view != null) {
            val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
            val vPos = IntArray(2).also { view.getLocationOnScreen(it) }
            val startRect = RectF(
                (vPos[0] - origin[0]).toFloat(),
                (vPos[1] - origin[1]).toFloat(),
                (vPos[0] - origin[0] + view.width).toFloat(),
                (vPos[1] - origin[1] + view.height).toFloat(),
            )
            val endRect = lastCardRect?.let { RectF(it) } ?: RectF(startRect).apply {
                inset(startRect.width() * 0.25f, startRect.height() * 0.25f)
            }
            val flyer = Flyer(snap, endRect, px(12).toFloat(), startRect).apply {
                setBounds(0, 0, decor.width, decor.height)
                f = 1f
            }
            decor.overlay.add(flyer)
            showLibrary()
            ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 360L
                interpolator = Motion.EASE
                addUpdateListener {
                    val t = it.animatedValue as Float
                    flyer.f = t
                    // Keep the flying page solid while shrinking back into the card, then fade out at the end.
                    flyer.alpha = (255 * (t / 0.28f).coerceIn(0f, 1f)).toInt()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) {
                        decor.overlay.remove(flyer)
                        snap.recycle()
                    }
                })
                start()
            }
        } else {
            showLibrary()
        }
    }

    // ---------------- editor ----------------

    private fun showEditor(nb: Notebook, keepView: Boolean = false, animateEditor: Boolean = true) {
        open = nb
        val w = if (keepView) wet!! else WetInk(this)
        val view = if (keepView) noteView!! else NoteView(this, w).also { it.pdfFile = { name -> store.pdfFile(nb.id, name) }; it.imgFile = { name -> store.imgFile(nb.id, name) }; it.notebook = nb }
        wet = w; noteView = view
        view.applySettings(settings, settings.darkPaper && night(), resetEraserMode = !keepView)
        updateKeepScreenOn()
        for (v in listOf(view, w.view)) (v.parent as? ViewGroup)?.removeView(v)
        view.onEdit = { ui.removeCallbacks(autosave); ui.postDelayed(autosave, AUTOSAVE_DELAY_MS) }
        view.onChange = { refreshTools() }
        view.onNote = { note(it) }

        // S Pen & pointer hover pill for all editor toolbar controls: appears quickly and glides smoothly across buttons.
        val barMargin = px(if (compact) 8 else 12)
        val hoverTip = TextView(this).apply {
            textSize = 12.5f
            setTextColor(TEXT)
            background = rounded(SURFACE, px(12), BORDER)
            elevation = px(8).toFloat()
            setPadding(px(11), px(6), px(11), px(6))
            maxLines = 1
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        var editorRoot: FrameLayout? = null
        var hoverAnchor: View? = null
        var hoverShowRun: Runnable? = null
        var hoverHideRun: Runnable? = null
        fun cancelHoverTimers() {
            hoverShowRun?.let { ui.removeCallbacks(it) }; hoverShowRun = null
            hoverHideRun?.let { ui.removeCallbacks(it) }; hoverHideRun = null
        }
        fun hideHoverNow() {
            cancelHoverTimers()
            hoverAnchor = null
            if (hoverTip.visibility == View.VISIBLE) {
                hoverTip.animate().cancel()
                hoverTip.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(110L).setInterpolator(Motion.EASE)
                    .withEndAction { if (hoverAnchor == null) hoverTip.visibility = View.GONE }
            }
        }
        fun showHoverNow(anchor: View, label: String) {
            val root = editorRoot ?: return
            if (label.isBlank() || !anchor.isAttachedToWindow || anchor.visibility != View.VISIBLE || anchor.rootView !== root.rootView) return
            hoverAnchor = anchor
            hoverTip.text = label
            hoverTip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val tipW = hoverTip.measuredWidth
            val tipH = hoverTip.measuredHeight
            val rLoc = IntArray(2).also { root.getLocationOnScreen(it) }
            val aLoc = IntArray(2).also { anchor.getLocationOnScreen(it) }
            val innerW = (root.width - root.paddingLeft - root.paddingRight).coerceAtLeast(tipW + 2 * barMargin)
            val innerH = (root.height - root.paddingTop - root.paddingBottom).coerceAtLeast(1)
            val ax = aLoc[0] - rLoc[0] - root.paddingLeft
            val ay = aLoc[1] - rLoc[1] - root.paddingTop
            val tx = (ax + anchor.width / 2f - tipW / 2f).coerceIn(barMargin.toFloat(), (innerW - tipW - barMargin).toFloat())
            val below = ay + anchor.height / 2f < innerH / 2f
            val ty = (if (below) ay + anchor.height + px(8) else ay - tipH - px(8))
                .toFloat().coerceIn(barMargin.toFloat(), (innerH - tipH - barMargin).coerceAtLeast(barMargin).toFloat())
            if (hoverTip.visibility == View.VISIBLE && hoverTip.alpha > 0.2f) {
                hoverTip.animate().cancel()
                hoverTip.animate().translationX(tx).translationY(ty).alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(110L).setInterpolator(Motion.EASE).withEndAction(null)
            } else {
                hoverTip.animate().cancel()
                hoverTip.translationX = tx
                hoverTip.translationY = ty
                hoverTip.alpha = 0f; hoverTip.scaleX = 0.92f; hoverTip.scaleY = 0.92f
                hoverTip.visibility = View.VISIBLE
                hoverTip.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(140L).setInterpolator(Motion.EASE).withEndAction(null)
            }
        }
        hideHover = { hideHoverNow() }
        bindHover = { target, labelFn ->
            target.tooltipText = null
            target.setOnHoverListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_HOVER_ENTER -> {
                        cancelHoverTimers()
                        val alreadyUp = hoverTip.visibility == View.VISIBLE && hoverTip.alpha > 0.2f
                        if (alreadyUp) showHoverNow(v, labelFn())
                        else {
                            val r = Runnable { showHoverNow(v, labelFn()) }
                            hoverShowRun = r
                            ui.postDelayed(r, 90L)
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_HOVER_EXIT -> {
                        hoverShowRun?.let { ui.removeCallbacks(it) }; hoverShowRun = null
                        val r = Runnable { hideHoverNow() }
                        hoverHideRun = r
                        ui.postDelayed(r, 95L)
                        true
                    }
                    else -> false
                }
            }
        }
        var lastPenTool = Tool.PEN
        var lastPenColor = Ink.COLORS[0]
        view.onPenButtonTap = {
            when (settings.penButtonAction) {
                PenButtonAction.NONE -> {}
                PenButtonAction.UNDO -> {
                    if (view.canUndo) { view.undo(); note("Rückgängig") }
                }
                PenButtonAction.ERASER -> {
                    if (view.eraser) {
                        view.eraser = false
                        view.tool = lastPenTool
                        view.color = lastPenColor
                        note(TOOL_NAMES.getValue(lastPenTool))
                    } else {
                        if (!view.lasso && !view.laser && !view.textTool) {
                            lastPenTool = view.tool
                            lastPenColor = view.color
                        }
                        view.eraser = true; view.lasso = false; view.laser = false; view.textTool = false
                        view.clearSelection()
                        note("Radierer")
                    }
                    view.invalidate()
                    refreshTools()
                }
                PenButtonAction.HIGHLIGHTER -> {
                    val isHighlighter = !view.eraser && !view.lasso && !view.laser && !view.textTool && view.tool == Tool.HIGHLIGHTER
                    if (isHighlighter) {
                        view.tool = lastPenTool
                        view.color = lastPenColor
                        note(TOOL_NAMES.getValue(lastPenTool))
                    } else {
                        if (!view.eraser && !view.lasso && !view.laser && !view.textTool) {
                            lastPenTool = view.tool
                            lastPenColor = view.color
                        }
                        view.eraser = false
                        view.lasso = false; view.laser = false
                        view.textTool = false
                        view.clearSelection()
                        view.tool = Tool.HIGHLIGHTER
                        if (!Ink.isLight(view.color)) view.color = Ink.COLORS[4]
                        note("Textmarker")
                    }
                    view.invalidate()
                    refreshTools()
                }
            }
        }
        // Lasso actions: a small card at the bottom while something is selected
        val moveBtn = if (!nb.canvas) iconButton(R.drawable.ic_pages, "Auf andere Seite verschieben") { moveSelectionDialog(nb) } else null
        val selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(SURFACE, px(18), BORDER)
            elevation = px(4).toFloat()
            val pad = px(if (compact) 4 else 6)
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
            if (!compact) addView(TextView(context).apply { text = "Auswahl"; setTextColor(MUTED); textSize = 14f; setPadding(px(10), 0, px(6), 0) })
            addView(iconButton(R.drawable.ic_copy, "Kopieren") {
                view.selectionContent().let { (s, i) -> Clip.nb = nb.id; Clip.strokes = s; Clip.items = i }
                note("Kopiert: in jedem Notizbuch über „Einfügen“ einfügen")
            })
            addView(iconButton(R.drawable.ic_duplicate, "Duplizieren") { view.duplicateSelection() })
            if (moveBtn != null) addView(moveBtn)
            addView(iconButton(R.drawable.ic_trash, "Löschen") { view.deleteSelection() })
            if (resources.configuration.screenWidthDp >= 560) {
                addView(TextView(context).apply { text = "Farbe antippen: umfärben"; setTextColor(MUTED); textSize = 13f; setPadding(px(6), 0, px(10), 0) })
            }
        }
        view.onSelection = { on ->
            moveBtn?.visibility = if (nb.pages.size > 1) View.VISIBLE else View.GONE
            selBar.reveal(on)
        }
        view.onItemTap = { page, item, x, y -> editItem(nb, page, item, x, y) }

        // Rarely used actions: buttons while the bar has room, otherwise in the "…" menu (hidden from the end).
        class Action(val icon: Int, val label: String, val run: (View) -> Unit)
        val actions = listOfNotNull(
            if (!nb.canvas) Action(R.drawable.ic_plus, "Seite hinzufügen") { view.addPage() } else null,
            if (!nb.canvas) Action(R.drawable.ic_pages, "Seiten") { pageOverview(nb) } else null,
            Action(R.drawable.ic_focus, "Fokusmodus (Leisten ausblenden)") { setFocusMode?.invoke(!focusMode, true) },
            Action(R.drawable.ic_search, "Suchen (Handschrift & Text)") { searchDialog(nb) },
            if (!nb.canvas) Action(R.drawable.ic_bookmark, "Inhaltsverzeichnis") { tocDialog(nb) } else null,
            Action(R.drawable.ic_upload, "Teilen (PDF / PNG)") { v ->
                showMenu(v, listOf(
                    MenuItem("Als PDF teilen", R.drawable.ic_file) { sharePdf(nb) },
                    MenuItem(if (nb.canvas) "Leinwand als PNG teilen" else "Aktuelle Seite als PNG teilen", R.drawable.ic_image) {
                        sharePng(nb, if (nb.canvas) 0 else view.currentPage() - 1)
                    },
                ))
            },
            Action(R.drawable.ic_clipboard, "Einfügen") { paste(nb, view) },
            Action(R.drawable.ic_image, "Bild einfügen") { pick(PICK_IMAGE, "image/*") },
            if (!nb.canvas) Action(R.drawable.ic_file_plus, "PDF anhängen") { pick(PICK_PDF_ADD, "application/pdf") } else null,
            Action(R.drawable.ic_file, if (nb.canvas) "Papier" else "Papier und Vorlagen") { choosePaper(nb) },
            Action(R.drawable.ic_settings, "Einstellungen") { settingsDialog() },
        )
        val actionButtons = actions.map { a -> iconButton(a.icon, a.label) {}.apply { setOnClickListener { a.run(it) } } }
        val more = iconButton(R.drawable.ic_more, "Mehr") {}.apply {
            setOnClickListener { v ->
                val hidden = actions.zip(actionButtons)
                    .filter { (_, b) -> b.visibility != View.VISIBLE }
                    .map { (a, _) -> MenuItem(a.label, a.icon) { a.run(v) } }
                showMenu(v, hidden)
            }
        }
        val cardPad = px(if (compact) 4 else 6)
        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(SURFACE, px(if (compact) 16 else 18), BORDER)
            elevation = px(4).toFloat()
            setPadding(cardPad, cardPad, cardPad, cardPad)
        }
        fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val pens = row()
        val colors = row()
        buildTools(pens, colors)
        val title = TextView(this).apply {
            text = nb.name; setTextColor(TEXT); textSize = if (compact) 15f else 16f
            setPadding(px(if (compact) 4 else 6), 0, px(if (compact) 8 else 12), 0); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = px(200)
            setOnClickListener { hideHover?.invoke(); renameOpen(nb) }
            bindHover?.invoke(this) { "Notizbuch umbenennen" }
            titleView = this
        }
        undoBtn = iconButton(R.drawable.ic_undo, "Rückgängig") { view.undo() }
        redoBtn = iconButton(R.drawable.ic_redo, "Wiederholen") { view.redo() }
        val room = resources.configuration.screenWidthDp * dp - 2 * barMargin // the bar's horizontal margins
        /** Hides actions from the end until [bar] fits the screen; false if it doesn't fit even then. */
        fun fit(bar: View): Boolean {
            actionButtons.forEach { it.visibility = View.VISIBLE }
            fun width() = bar.run { measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED); measuredWidth }
            var hidden = 0
            while (width() > room && hidden < actionButtons.size) actionButtons[actionButtons.size - 1 - hidden++].visibility = View.GONE
            more.visibility = if (hidden > 0) View.VISIBLE else View.GONE
            return width() <= room
        }
        val bar = card().apply {
            addView(iconButton(R.drawable.logo, "Bibliothek", tint = false) { closeEditor() })
            addView(title)
            addView(divider())
            addView(pens)
            addView(divider())
            addView(colors)
            addView(divider())
            addView(undoBtn); addView(redoBtn)
            addView(divider())
            actionButtons.forEach { addView(it) }
            addView(more)
        }
        // Narrow screen (phone, tablet upright): pens and colors move to a card at the bottom, the top keeps the rest.
        val bottomTools: View? = if (fit(bar)) null else {
            for (v in listOf(pens, colors)) {
                val i = bar.indexOfChild(v)
                bar.removeViewAt(i + 1) // its divider
                bar.removeView(v)
            }
            title.maxWidth = px(if (compact) 110 else 140)
            fit(bar)
            fun scroller(v: View) = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(v) }
            if (resources.configuration.screenWidthDp >= 600) {
                // Landscape phone / medium width: keep bottom tools in one single row to preserve vertical writing space.
                val combined = row().apply { addView(pens); addView(divider()); addView(colors) }
                card().apply { addView(scroller(combined)) }
            } else {
                card().apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(scroller(pens)); addView(scroller(colors))
                }
            }
        }
        val top = FrameLayout(this).apply { setPadding(barMargin, barMargin, barMargin, barMargin); clipToPadding = false; addView(bar) }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(barMargin, 0, barMargin, barMargin); clipToPadding = false
            addView(selBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = if (bottomTools == null) px(16) else px(8)
            })
            if (bottomTools != null) addView(bottomTools)
        }
        // Subtle floating exit button shown only in focus mode (top-right corner).
        val focusExit = FrameLayout(this).apply {
            background = rounded(SURFACE, px(16), BORDER)
            elevation = px(4).toFloat()
            setPadding(cardPad, cardPad, cardPad, cardPad)
            alpha = 0.88f
            visibility = View.GONE
            addView(iconButton(R.drawable.ic_focus_exit, "Fokusmodus beenden") { setFocusMode?.invoke(false, true) })
        }
        // Compact page & zoom pill in bottom-right: tap resets zoom to 100%, or opens page overview when at 100%.
        val statusPill = TextView(this).apply {
            textSize = 12f
            setTextColor(MUTED)
            background = rounded(SURFACE, px(14), BORDER)
            elevation = px(3).toFloat()
            setPadding(px(10), px(5), px(10), px(5))
            alpha = 0.88f
            visibility = View.GONE
            springy(0.94f)
            setOnClickListener {
                hideHover?.invoke()
                if (kotlin.math.abs(view.zoomPercent() - 100) >= 3) {
                    view.resetZoom()
                    note("Zoom: 100 %")
                } else if (!nb.canvas && nb.pages.size > 1) {
                    pageOverview(nb)
                }
            }
            bindHover?.invoke(this) {
                if (kotlin.math.abs(view.zoomPercent() - 100) >= 3) "Zoom auf 100 % zurücksetzen"
                else "Seitenübersicht öffnen"
            }
        }
        fun updateStatusPill() {
            val z = view.zoomPercent()
            val showZoom = kotlin.math.abs(z - 100) >= 3
            val showPages = !nb.canvas && nb.pages.size > 1
            val parts = listOfNotNull(
                if (showPages) "${view.currentPage()} / ${nb.pages.size}" else null,
                if (showZoom) "$z %" else null,
            )
            if (parts.isEmpty()) {
                if (statusPill.visibility == View.VISIBLE) statusPill.reveal(false)
            } else {
                statusPill.text = parts.joinToString(" · ")
                if (statusPill.visibility != View.VISIBLE) statusPill.reveal(true)
            }
        }
        view.onViewport = { updateStatusPill() }

        fun applyInsets() {
            val topH = if (focusMode) 0f else top.height.toFloat()
            val botH = if (focusMode) 0f else (bottomTools?.let { it.height + barMargin } ?: 0).toFloat()
            view.setInsets(topH, botH)
            val lp = statusPill.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                val wantBot = if (focusMode || bottomTools == null) barMargin else bottomTools.height + barMargin + px(8)
                if (lp.bottomMargin != wantBot) {
                    lp.bottomMargin = wantBot
                    statusPill.layoutParams = lp
                }
            }
        }

        fun applyFocus(on: Boolean, animate: Boolean) {
            val changed = focusMode != on
            focusMode = on
            applyInsets()
            val topShift = -maxOf(top.height, px(64)).toFloat() - barMargin
            val botShift = maxOf(bottomTools?.height ?: 0, px(64)).toFloat() + barMargin
            if (!animate) {
                top.animate().cancel()
                top.visibility = if (on) View.GONE else View.VISIBLE
                top.alpha = if (on) 0f else 1f
                top.translationY = if (on) topShift else 0f
                bottomTools?.let { bt ->
                    bt.animate().cancel()
                    bt.visibility = if (on) View.GONE else View.VISIBLE
                    bt.alpha = if (on) 0f else 1f
                    bt.translationY = if (on) botShift else 0f
                }
                focusExit.animate().cancel()
                focusExit.visibility = if (on) View.VISIBLE else View.GONE
                focusExit.alpha = if (on) 0.88f else 0f
            } else {
                if (on) {
                    top.animate().cancel()
                    top.animate().translationY(topShift).alpha(0f).setDuration(Motion.FADE_MS).setInterpolator(Motion.EASE)
                        .withEndAction { if (focusMode) top.visibility = View.GONE }
                    bottomTools?.let { bt ->
                        bt.animate().cancel()
                        bt.animate().translationY(botShift).alpha(0f).setDuration(Motion.FADE_MS).setInterpolator(Motion.EASE)
                            .withEndAction { if (focusMode) bt.visibility = View.GONE }
                    }
                    focusExit.reveal(true)
                    if (changed) note("Fokusmodus – oben rechts oder Zurück zum Beenden")
                } else {
                    top.animate().cancel()
                    top.visibility = View.VISIBLE
                    top.animate().translationY(0f).alpha(1f).setDuration(Motion.ENTER_MS).setInterpolator(Spring()).withEndAction(null)
                    bottomTools?.let { bt ->
                        bt.animate().cancel()
                        bt.visibility = View.VISIBLE
                        bt.animate().translationY(0f).alpha(1f).setDuration(Motion.ENTER_MS).setInterpolator(Spring()).withEndAction(null)
                    }
                    focusExit.reveal(false)
                }
            }
        }
        setFocusMode = { on, animate -> applyFocus(on, animate) }

        setContentView(FrameLayout(this).apply {
            editorRoot = this
            addView(view)
            // Wet layer sits in an unpadded FrameLayout of its own: LowLatencyCanvasView (graphics-core 1.0.4) lays its
            // internal SurfaceView out at (l, t, r, b) instead of (0, 0, r - l, b - t). When padded by safeArea() on
            // edge-to-edge / cutout phones, that doubled the status-bar offset and drew live ink ~1 cm below the pen.
            addView(FrameLayout(this@MainActivity).apply { addView(w.view) })
            addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(focusExit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = barMargin; marginEnd = barMargin
            })
            addView(statusPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = barMargin; marginEnd = barMargin
            })
            addView(hoverTip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            safeArea()
            // The page area is what the bars leave free (bars float over the view, which fills the screen).
            top.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyInsets() }
            bottomTools?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyInsets() }
            if (keepView && focusMode) {
                post { applyFocus(true, animate = false) }
            } else if (!keepView && animateEditor) {
                focusMode = false
                alpha = 0f; scaleX = 0.96f; scaleY = 0.96f
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Motion.ENTER_MS).setInterpolator(Spring())
            } else if (!keepView) {
                focusMode = false
                for ((v, dy) in listOf(top to -28f, bottomTools to 28f)) v?.apply {
                    alpha = 0f
                    translationY = dy * dp
                    animate().alpha(1f).translationY(0f).setStartDelay(120L).setDuration(Motion.ENTER_MS).setInterpolator(Spring())
                }
            }
            post { updateStatusPill() }
        })
        refreshTools()
    }

    /** Tools, colors and sizes: built once per editor; each view registers how it shows the current state. */
    private val refreshers = ArrayList<() -> Unit>()
    private var toolPill: SlidingPill? = null

    private fun buildTools(row: LinearLayout, colorRow: LinearLayout) {
        val view = noteView ?: return
        refreshers.clear()
        val pill = SlidingPill(ACCENT, px(12).toFloat()).also { it.attach(row); toolPill = it }
        var active: View? = null
        refreshers += { active = null } // first: the tools below set it, the pill moves after them
        // t = pen kind; null with lasso = false is the eraser
        fun tool(icon: Int, label: String, t: Tool?, lasso: Boolean = false, text: Boolean = false, laser: Boolean = false, show: (ImageButton) -> Unit = {}) =
            iconButton(icon, label) {
                if (t == null && !lasso && !text && !laser && view.eraser) {
                    view.partialErase = !view.partialErase
                    note(if (view.partialErase) "Radierer: Bereich" else "Radierer: ganze Striche")
                }
                view.lasso = lasso
                view.textTool = text
                view.laser = laser
                view.eraser = t == null && !lasso && !text && !laser
                if (t != null) view.tool = t
                view.invalidate() // item frames show with the text tool
                if (!lasso) view.clearSelection()
                if (t == Tool.HIGHLIGHTER && !Ink.isLight(view.color)) view.color = Ink.COLORS[4]
                refreshTools()
            }.also { b ->
                row.addView(b)
                refreshers += {
                    val on = when {
                        lasso -> view.lasso
                        text -> view.textTool
                        laser -> view.laser
                        t == null -> view.eraser
                        else -> !view.eraser && !view.lasso && !view.laser && !view.textTool && view.tool == t
                    }
                    if (on) active = b
                    show(b)
                }
            }
        for (t in listOf(Tool.PEN, Tool.BALLPOINT, Tool.PENCIL, Tool.HIGHLIGHTER)) tool(TOOL_ICONS.getValue(t), TOOL_NAMES.getValue(t), t)
        val dotOff = px(if (compact) 25 else 29)
        val dot = android.graphics.drawable.InsetDrawable( // small dot: area eraser
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TEXT) }, dotOff, dotOff, px(5), px(5))
        tool(R.drawable.ic_eraser, "Radierer", null) { b ->
            b.foreground = if (view.partialErase) dot else null
            b.contentDescription = if (view.partialErase) "Radierer · Bereich" else "Radierer · Ganze Striche"
        }
        tool(R.drawable.ic_lasso, "Lasso", null, lasso = true)
        tool(R.drawable.ic_laser, "Laserpointer", null, laser = true)
        tool(R.drawable.ic_text, "Text & Bilder", null, text = true)
        refreshers += { pill.moveTo(active) }
        row.addView(divider())
        row.addView(iconButton(R.drawable.ic_ruler, "Lineal") {
            view.ruler = !view.ruler
            refreshTools()
        }.also { b -> refreshers += {
            b.background = if (view.ruler) rounded(RAISED, px(12)) else null
            b.contentDescription = if (view.ruler) "Lineal ausblenden" else "Lineal einblenden"
        } })
        view.fingerScrolls = prefs.getBoolean("finger_scrolls", false)
        row.addView(iconButton(R.drawable.ic_hand, "Finger") {
            view.fingerScrolls = !view.fingerScrolls
            prefs.edit().putBoolean("finger_scrolls", view.fingerScrolls).apply()
            note(if (view.fingerScrolls) "Finger scrollt, nur der Stift schreibt" else "Finger schreibt (bis ein Stift benutzt wird)")
            refreshTools()
        }.also { b -> refreshers += {
            b.background = if (view.fingerScrolls) rounded(RAISED, px(12)) else null
            b.contentDescription = if (view.fingerScrolls) "Finger: nur scrollen" else "Finger: schreibt"
        } })
        val swatchPx = px(if (compact) 26 else 28)
        val swatchMargin = px(if (compact) 3 else 4)
        val colorNames = arrayOf("Schwarz", "Blau", "Rot", "Grün", "Gelb", "Orange")
        for ((ci, c) in Ink.COLORS.withIndex()) colorRow.addView(View(this).apply {
            val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }
            background = ring
            val cname = colorNames.getOrElse(ci) { "Farbe" }
            contentDescription = cname
            springy(0.85f)
            setOnClickListener {
                hideHover?.invoke()
                // With a lasso selection a color recolors it; otherwise it picks the pen color.
                if (view.hasSelection) view.recolorSelection(c)
                else { view.color = c; view.eraser = false; view.lasso = false; view.laser = false; view.textTool = false; view.invalidate() }
                refreshTools()
            }
            bindHover?.invoke(this) { if (view.hasSelection) "Umfärben: $cname" else cname }
            refreshers += {
                val on = !view.eraser && !view.lasso && !view.laser && view.color == c
                // Black would vanish on the dark bar without a visible rim.
                ring.setStroke(px(if (on) 3 else 1), if (on) ACCENT else if (android.graphics.Color.luminance(c) < 0.05f) MUTED else BORDER)
            }
        }, LinearLayout.LayoutParams(swatchPx, swatchPx).apply { // fixed size: the ring marks the choice, nothing moves
            marginStart = swatchMargin; marginEnd = swatchMargin
        })
        val customSwatch = ColorPickerSwatch(this).apply {
            accentColor = ACCENT
            innerFallback = SURFACE
            contentDescription = "Farbwähler"
            springy(0.85f)
            setOnClickListener { v -> hideHover?.invoke(); colorPickerPopup(v) }
            bindHover?.invoke(this) {
                if (view.color !in Ink.COLORS) "Farbwähler · #%06X".format(view.color and 0xFFFFFF) else "Farbwähler"
            }
        }
        colorRow.addView(customSwatch, LinearLayout.LayoutParams(swatchPx, swatchPx).apply {
            marginStart = swatchMargin; marginEnd = swatchMargin
        })
        refreshers += {
            val isCustom = view.color !in Ink.COLORS
            customSwatch.customColor = if (isCustom) view.color else null
            customSwatch.active = !view.eraser && !view.lasso && !view.laser && isCustom
        }
        colorRow.addView(divider())
        val widthBtnPx = px(if (compact) 36 else 40)
        val widthNames = arrayOf("Fein", "Mittel", "Dick")
        for ((i, s) in Ink.WIDTHS.withIndex()) colorRow.addView(FrameLayout(this).apply {
            val wname = "Strichstärke: ${widthNames.getOrElse(i) { "${i + 1}" }}"
            contentDescription = wname
            addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TEXT) } },
                FrameLayout.LayoutParams(px(6 + 5 * i), px(6 + 5 * i), Gravity.CENTER))
            springy()
            setOnClickListener { hideHover?.invoke(); view.size = s; refreshTools() }
            bindHover?.invoke(this) { wname }
            refreshers += {
                // Sizes stay in place for the highlighter (fixed width), only dimmed: the bar must not jump under the pen.
                val sized = view.tool != Tool.HIGHLIGHTER || view.eraser || view.lasso
                alpha = if (sized) 1f else 0.3f
                isEnabled = sized
                background = if (sized && view.size == s) rounded(RAISED, px(12)) else null
            }
        }, LinearLayout.LayoutParams(widthBtnPx, widthBtnPx))
        colorRow.addView(divider())
        val starBtn = iconButton(R.drawable.ic_star, "Stift-Favoriten") {}.apply {
            setOnClickListener { v -> favoritesMenu(v) }
        }
        colorRow.addView(starBtn)
        refreshers += {
            val on = !view.eraser && !view.lasso && !view.laser && !view.textTool &&
                favorites.any { it.tool == view.tool && it.color == view.color && it.size == view.size }
            starBtn.imageTintList = ColorStateList.valueOf(if (on) ACCENT else getColor(R.color.icon))
            starBtn.background = if (on) rounded(RAISED, px(12)) else null
        }
    }

    /** Recently picked custom colors (persisted, max 8, newest first). */
    private var recentColors: List<Int>
        get() = (prefs.getString("recent_colors", "") ?: "").split(',').mapNotNull { it.toIntOrNull() }.distinct().take(8)
        set(v) { prefs.edit().putString("recent_colors", v.distinct().take(8).joinToString(",")).apply() }

    private fun rememberColor(c: Int) {
        if (c in Ink.COLORS) return
        recentColors = (listOf(c) + recentColors.filter { it != c }).take(8)
    }

    /** Floating HSV color picker popup with brightness slider, hex input, pastel/highlighter tones, and recent colors. */
    private fun colorPickerPopup(anchor: View) {
        val view = noteView ?: return
        val start = view.color
        val forSelection = view.hasSelection
        val wheel = ColorWheel(this)
        android.graphics.Color.colorToHSV(start, wheel.hsv)
        fun onColor(c: Int) = if (android.graphics.Color.luminance(c) > 0.5f) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        fun labelTile(text: String, c: Int) = TextView(this).apply {
            this.text = text; textSize = 11.5f; setTextColor(onColor(c))
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(10), 0, 0, 0)
            setBackgroundColor(c)
        }
        val oldTile = labelTile("Alt", start)
        val newTile = labelTile("Neu", start)
        val hex = EditText(this).apply {
            isSingleLine = true; hint = "#RRGGBB"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            textSize = 13f; setTextColor(TEXT)
            background = rounded(RAISED, px(8), BORDER)
            setPadding(px(8), 0, px(8), 0)
        }
        val valLabel = TextView(this).apply { setTextColor(MUTED); textSize = 12f }
        val valSlider = android.widget.SeekBar(this).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(BORDER)
            contentDescription = "Helligkeit"
        }
        var syncing = false
        var picked = start
        fun current() = android.graphics.Color.HSVToColor(wheel.hsv)
        fun applyLive(c: Int) {
            picked = c
            if (!forSelection) {
                view.color = c
                view.eraser = false; view.lasso = false; view.laser = false; view.textTool = false
                view.invalidate()
                refreshTools()
            }
        }
        fun syncUi(fromHex: Boolean = false) {
            val c = current()
            newTile.setBackgroundColor(c)
            newTile.setTextColor(onColor(c))
            wheel.invalidate()
            syncing = true
            valSlider.progress = Math.round(wheel.hsv[2] * 100f)
            valLabel.text = "Helligkeit · ${valSlider.progress} %"
            if (!fromHex) hex.setText("#%06X".format(c and 0xFFFFFF))
            syncing = false
            if (c != picked) applyLive(c)
        }
        fun pickColor(c: Int) {
            android.graphics.Color.colorToHSV(c, wheel.hsv)
            syncUi()
        }
        wheel.onPick = { syncUi() }
        valSlider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                if (!syncing && fromUser) { wheel.hsv[2] = p / 100f; syncUi() }
            }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
        })
        hex.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (syncing) return
                val t = s.toString().trim().removePrefix("#")
                val rgb = t.takeIf { it.length == 6 }?.toIntOrNull(16) ?: return
                android.graphics.Color.colorToHSV(rgb or 0xFF000000.toInt(), wheel.hsv)
                syncUi(fromHex = true)
            }
        })
        oldTile.setOnClickListener { pickColor(start) }

        val pastels = intArrayOf(
            0xFFFFF176.toInt(), // Pastel yellow
            0xFFA5D6A7.toInt(), // Mint
            0xFF81D4FA.toInt(), // Sky
            0xFFCE93D8.toInt(), // Lavender
            0xFFF48FB1.toInt(), // Rose
            0xFFFFAB91.toInt(), // Peach
        )
        fun dot(c: Int, onClick: () -> Unit, onLong: (() -> Unit)? = null) = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(c)
                setStroke(px(1), if (android.graphics.Color.luminance(c) < 0.05f) MUTED else BORDER)
            }
            springy(0.86f)
            setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
        val pastelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in pastels) pastelRow.addView(dot(c, { pickColor(c) }),
            LinearLayout.LayoutParams(px(26), px(26)).apply { marginEnd = px(8) })

        val recentLabel = TextView(this).apply {
            text = "Zuletzt benutzt (gedrückt halten: entfernen)"; setTextColor(MUTED); textSize = 11.5f
            setPadding(0, px(12), 0, px(6))
        }
        val recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun fillRecent() {
            val list = recentColors
            recentRow.removeAllViews()
            val vis = if (list.isEmpty()) View.GONE else View.VISIBLE
            recentLabel.visibility = vis; recentRow.visibility = vis
            for (c in list) recentRow.addView(dot(c, { pickColor(c) }, {
                recentColors = recentColors.filter { it != c }
                fillRecent()
            }), LinearLayout.LayoutParams(px(26), px(26)).apply { marginEnd = px(8) })
        }
        fillRecent()
        syncUi()

        val wheelSize = px(if (compact) 184 else 212)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(14))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    text = if (forSelection) "Auswahl umfärben" else "Farbe"
                    setTextColor(TEXT); textSize = 15f; setTypeface(null, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(hex, LinearLayout.LayoutParams(px(90), px(32)))
            })
            addView(wheel, LinearLayout.LayoutParams(wheelSize, wheelSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(10)
            })
            addView(valLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(10) })
            addView(valSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                background = rounded(android.graphics.Color.TRANSPARENT, px(8))
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, px(8).toFloat())
                }
                addView(oldTile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(newTile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(30)).apply { topMargin = px(10) })
            addView(TextView(context).apply {
                text = "Pastell / Textmarker"; setTextColor(MUTED); textSize = 11.5f
                setPadding(0, px(12), 0, px(6))
            })
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(pastelRow) })
            addView(recentLabel)
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(recentRow) })
        }
        val card = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(SURFACE, px(16), BORDER)
            elevation = px(8).toFloat()
            addView(box)
        }
        val popW = minOf(px(if (compact) 268 else 292), resources.displayMetrics.widthPixels - px(24))
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        card.measure(
            View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(screenH - px(64), View.MeasureSpec.AT_MOST),
        )
        val popH = minOf(card.measuredHeight, screenH - px(64))
        val popup = android.widget.PopupWindow(card, popW, popH, true).apply {
            isOutsideTouchable = true
            elevation = px(8).toFloat()
            setOnDismissListener {
                if (picked != start) {
                    rememberColor(picked)
                    if (forSelection && view.hasSelection) view.recolorSelection(picked)
                }
            }
        }
        val loc = IntArray(2).also { anchor.getLocationOnScreen(it) }
        val xOff = ((loc[0] + anchor.width / 2 - popW / 2).coerceIn(px(12), screenW - popW - px(12))) - loc[0]
        val yOff = if (loc[1] + anchor.height + popH > screenH - px(16)) -(anchor.height + popH + px(8)) else px(8)
        popup.showAsDropDown(anchor, xOff, yOff)
    }

    /** A saved pen: tool, color and width, picked with one tap. */
    private data class Favorite(val tool: Tool, val color: Int, val size: Float)

    /** Stored as "tool,color,size;…" in the prefs; unreadable entries are dropped. */
    private var favorites: List<Favorite>
        get() = (prefs.getString("pen_favorites", "") ?: "").split(';').mapNotNull { e ->
            val f = e.split(',')
            if (f.size != 3) return@mapNotNull null
            val tool = f[0].toIntOrNull()?.let { Tool.entries.getOrNull(it) } ?: return@mapNotNull null
            Favorite(tool, f[1].toIntOrNull() ?: return@mapNotNull null, f[2].toFloatOrNull()?.takeIf { w -> Ink.WIDTHS.any { it == w } } ?: return@mapNotNull null)
        }.take(MAX_FAVORITES)
        set(v) { prefs.edit().putString("pen_favorites", v.joinToString(";") { "${it.tool.ordinal},${it.color},${it.size}" }).apply() }

    /** Floating dropdown menu for saved pen favorites (replaces inline icons; always high-contrast in dark mode). */
    private fun favoritesMenu(anchor: View) {
        hideHover?.invoke()
        val view = noteView ?: return
        val sizeNames = arrayOf("Fein", "Mittel", "Dick")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(SURFACE, px(16), BORDER)
            elevation = px(8).toFloat()
            setPadding(px(10), px(10), px(10), px(10))
            minimumWidth = px(260)
        }
        val popup = android.widget.PopupWindow(
            content,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            elevation = px(8).toFloat()
        }

        fun rebuild() {
            content.removeAllViews()
            val list = favorites
            val isPenActive = !view.eraser && !view.lasso && !view.laser && !view.textTool
            val cur = Favorite(view.tool, view.color, view.size)
            val canSave = isPenActive && cur !in list && list.size < MAX_FAVORITES

            // Top action: save current pen
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(RAISED, px(11))
                setPadding(px(12), px(9), px(12), px(9))
                alpha = if (canSave) 1f else 0.45f
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_plus)
                    imageTintList = ColorStateList.valueOf(ACCENT)
                }, LinearLayout.LayoutParams(px(18), px(18)).apply { marginEnd = px(8) })
                addView(TextView(context).apply {
                    text = when {
                        !isPenActive -> "Erst einen Stift wählen"
                        cur in list -> "Aktueller Stift gespeichert"
                        list.size >= MAX_FAVORITES -> "Maximal $MAX_FAVORITES Favoriten"
                        else -> "Aktuellen Stift speichern"
                    }
                    setTextColor(TEXT); textSize = 14f
                })
                setOnClickListener {
                    if (!canSave) return@setOnClickListener
                    favorites = list + cur
                    refreshTools()
                    rebuild()
                    note("Favorit gespeichert")
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // Divider
            content.addView(View(this).apply { setBackgroundColor(BORDER) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(1)).apply { topMargin = px(8); bottomMargin = px(6) })

            if (list.isEmpty()) {
                content.addView(TextView(this).apply {
                    text = "Noch keine Stifte gespeichert."
                    setTextColor(MUTED); textSize = 13.5f
                    setPadding(px(10), px(8), px(10), px(8))
                })
            } else {
                for (f in list) {
                    val active = isPenActive && view.tool == f.tool && view.color == f.color && view.size == f.size
                    val sizeIdx = Ink.WIDTHS.indexOfFirst { it == f.size }.coerceIn(0, sizeNames.lastIndex)
                    val subtitle = if (f.tool == Tool.HIGHLIGHTER) TOOL_NAMES.getValue(f.tool)
                        else "${TOOL_NAMES.getValue(f.tool)} · ${sizeNames[sizeIdx]}"
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = if (active) rounded(RAISED, px(11), ACCENT) else null
                        setPadding(px(10), px(7), px(6), px(7))
                        // High-contrast tool icon (always readable in dark mode)
                        addView(ImageView(context).apply {
                            setImageResource(TOOL_ICONS.getValue(f.tool))
                            imageTintList = ColorStateList.valueOf(getColor(R.color.icon))
                        }, LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) })
                        // Color swatch with visible rim for dark colors in dark mode
                        addView(View(context).apply {
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(f.color)
                                setStroke(px(1), if (android.graphics.Color.luminance(f.color) < 0.05f) MUTED else BORDER)
                            }
                        }, LinearLayout.LayoutParams(px(16), px(16)).apply { marginEnd = px(10) })
                        // Tool + width label
                        addView(TextView(context).apply {
                            text = subtitle; setTextColor(TEXT); textSize = 14f
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
                        // Delete button
                        addView(iconButton(R.drawable.ic_trash, "Entfernen") {
                            favorites = favorites - f
                            refreshTools()
                            rebuild()
                        }.apply {
                            imageTintList = ColorStateList.valueOf(MUTED)
                            setPadding(px(7), px(7), px(7), px(7))
                        }, LinearLayout.LayoutParams(px(34), px(34)))
                        setOnClickListener {
                            view.tool = f.tool; view.color = f.color; view.size = f.size
                            view.eraser = false; view.lasso = false; view.laser = false; view.textTool = false
                            view.clearSelection(); view.invalidate()
                            refreshTools()
                            popup.dismiss()
                        }
                    }
                    content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = px(2)
                    })
                }
            }
        }

        rebuild()
        content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also { anchor.getLocationOnScreen(it) }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val xOff = if (loc[0] + content.measuredWidth > screenW - px(12)) anchor.width - content.measuredWidth else 0
        val yOff = if (loc[1] + anchor.height + content.measuredHeight > screenH - px(16)) -(anchor.height + content.measuredHeight + px(8)) else px(8)
        popup.showAsDropDown(anchor, xOff, yOff)
    }

    private fun refreshTools() {
        val view = noteView ?: return
        refreshers.forEach { it() }
        undoBtn?.alpha = if (view.canUndo) 1f else 0.35f
        redoBtn?.alpha = if (view.canRedo) 1f else 0.35f
    }

    /** All pages as thumbnails: tap jumps there, long-press and drag reorders, ⋮ menu inserts/bookmarks/deletes. */
    private fun pageOverview(nb: Notebook) {
        val view = noteView ?: return
        val availDp = (resources.configuration.screenWidthDp - 96).coerceAtLeast(220)
        val cols = maxOf(2, availDp / 140)
        val thumbW = px(((availDp / cols) - 16).coerceIn(96, 128))
        val grid = GridLayout(this).apply { columnCount = cols }
        var dialog: AlertDialog? = null
        val hint = TextView(this).apply {
            text = "Zum Verschieben eine Seite gedrückt halten und auf die gewünschte Position ziehen."
            setTextColor(MUTED); textSize = 13f
            setPadding(px(20), px(4), px(20), px(8))
        }
        fun fill() {
            hint.visibility = if (nb.pages.size > 1) View.VISIBLE else View.GONE
            grid.removeAllViews()
            for (i in nb.pages.indices) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(px(6), px(6), px(6), px(4))
                }
                val thumb = object : View(this) {
                    override fun onDraw(c: android.graphics.Canvas) {
                        c.scale(width / PAGE_W, width / PAGE_W)
                        view.drawThumb(c, i, this)
                    }
                }.apply {
                    background = rounded(Ink.PAPER, px(4), BORDER)
                    clipToOutline = true
                    setOnClickListener { view.showPage(i); dialog?.dismiss() }
                    setOnLongClickListener { v ->
                        if (nb.pages.size > 1) {
                            val clip = android.content.ClipData.newPlainText("page", i.toString())
                            v.startDragAndDrop(clip, View.DragShadowBuilder(card), i, 0)
                            card.alpha = 0.35f
                            true
                        } else false
                    }
                }
                card.addView(thumb, LinearLayout.LayoutParams(thumbW, (thumbW * PAGE_H / PAGE_W).toInt()))
                val footer = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(context).apply {
                        val mark = nb.pages[i].bookmark
                        text = if (mark == null) "${i + 1}" else "${i + 1} · $mark"
                        setTextColor(if (mark == null) MUTED else ACCENT); textSize = 13f
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(4) })
                    addView(iconButton(R.drawable.ic_more, "Seitenoptionen") {}.apply {
                        setPadding(px(4), px(4), px(4), px(4))
                        setOnClickListener { anchor ->
                            showMenu(anchor, listOfNotNull(
                                MenuItem("Neue Seite davor", R.drawable.ic_plus) { view.insertPage(i); fill() },
                                MenuItem("Neue Seite danach", R.drawable.ic_plus) { view.insertPage(i + 1); fill() },
                                MenuItem("Lesezeichen …", R.drawable.ic_bookmark) { editBookmark(nb, i) { fill() } },
                                MenuItem("Als PNG teilen", R.drawable.ic_upload) { dialog?.dismiss(); sharePng(nb, i) },
                                if (nb.pages.size > 1) MenuItem("Löschen", R.drawable.ic_trash, danger = true) {
                                    AlertDialog.Builder(this@MainActivity).setTitle("Seite ${i + 1} löschen?")
                                        .setMessage("Die Seite und alles darauf wird gelöscht.")
                                        .setPositiveButton("Löschen") { _, _ -> view.deletePage(i); fill() }
                                        .setNegativeButton("Abbrechen", null).show()
                                } else null,
                            ))
                        }
                    }, LinearLayout.LayoutParams(px(28), px(28)))
                }
                card.addView(footer, LinearLayout.LayoutParams(thumbW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(2) })
                card.setOnDragListener { _, ev ->
                    when (ev.action) {
                        android.view.DragEvent.ACTION_DRAG_STARTED -> ev.localState is Int
                        android.view.DragEvent.ACTION_DRAG_ENTERED -> {
                            val from = ev.localState as? Int ?: return@setOnDragListener false
                            if (from != i) card.background = rounded(RAISED, px(8), ACCENT)
                            true
                        }
                        android.view.DragEvent.ACTION_DRAG_EXITED -> {
                            card.background = null
                            true
                        }
                        android.view.DragEvent.ACTION_DROP -> {
                            card.background = null
                            val from = ev.localState as? Int ?: return@setOnDragListener false
                            if (from != i && from in nb.pages.indices) {
                                view.movePage(from, i)
                                fill()
                            }
                            true
                        }
                        android.view.DragEvent.ACTION_DRAG_ENDED -> {
                            card.background = null
                            card.alpha = 1f
                            true
                        }
                        else -> true
                    }
                }
                grid.addView(card)
            }
        }
        fill()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(ScrollView(context).apply { setPadding(px(16), px(4), px(16), 0); addView(grid) })
        }
        dialog = AlertDialog.Builder(this).setTitle("Seiten")
            .setView(body)
            .setNegativeButton("Schließen", null)
            .show()
    }

    /** Visual paper & template picker with live miniature previews and paper color swatches (white, cream, vintage, dark). */
    private fun choosePaper(nb: Notebook) {
        val view = noteView ?: return
        val all = if (nb.canvas) Paper.entries.take(Paper.PATTERNS) else Paper.entries
        val at = if (nb.canvas) 0 else view.currentPage() - 1
        val page = nb.pages[at]
        var pickedPaper = nb.paperOf(page)
        var pickedColor = nb.paperColorOf(page)
        val previewInk = Ink()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(8))
        }
        val refreshersLocal = ArrayList<() -> Unit>()

        // ---- Paper color swatches ----
        root.addView(TextView(this).apply {
            text = "Papierfarbe"; setTextColor(ACCENT); textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, px(4), 0, px(8))
        })
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val swatchSize = px(if (compact) 34 else 40)
        val swatchPad = px(if (compact) 5 else 8)
        for ((idx, pc) in PaperColor.entries.withIndex()) {
            val swatch = View(this)
            val label = TextView(this).apply {
                text = pc.label; textSize = if (compact) 11f else 12f; gravity = Gravity.CENTER
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, px(5), 0, 0)
            }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(swatchPad, px(8), swatchPad, px(8))
                springy(0.95f)
                addView(swatch, LinearLayout.LayoutParams(swatchSize, swatchSize))
                addView(label)
                setOnClickListener {
                    pickedColor = pc
                    refreshersLocal.forEach { it() }
                }
            }
            refreshersLocal += {
                val on = pickedColor == pc
                swatch.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(pc.bg)
                    setStroke(px(if (on) 3 else 1), if (on) ACCENT else BORDER)
                }
                item.background = if (on) rounded(RAISED, px(12), ACCENT) else rounded(SURFACE, px(12), BORDER)
                label.setTextColor(if (on) ACCENT else TEXT)
            }
            colorRow.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = if (idx < PaperColor.entries.lastIndex) px(if (compact) 6 else 8) else 0
            })
        }
        root.addView(colorRow)

        // ---- Visual paper/template preview grid ----
        root.addView(TextView(this).apply {
            text = if (nb.canvas) "Muster" else "Papier & Vorlage"; setTextColor(ACCENT); textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, px(16), 0, px(8))
        })
        val cols = if (resources.configuration.screenWidthDp >= 560) 4 else 2
        val grid = GridLayout(this).apply { columnCount = cols }
        val availDp = (resources.configuration.screenWidthDp - 88).coerceAtLeast(220)
        val cardW = px(((availDp / cols) - 20).coerceIn(88, if (cols == 4) 104 else 120))
        val cardH = (cardW * PAGE_H / PAGE_W).toInt()
        for (p in all) {
            val preview = object : View(this) {
                override fun onDraw(c: android.graphics.Canvas) {
                    val s = width / PAGE_W
                    c.scale(s, s)
                    previewInk.drawPaper(c, p, pickedColor)
                }
            }.apply {
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, px(6).toFloat())
                }
            }
            val label = TextView(this).apply {
                text = PAPER_NAMES.getValue(p); textSize = 12.5f; gravity = Gravity.CENTER
                setPadding(0, px(5), 0, 0); maxLines = 1
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(px(6), px(6), px(6), px(6))
                springy(0.95f)
                addView(preview, LinearLayout.LayoutParams(cardW, cardH))
                addView(label)
                setOnClickListener {
                    pickedPaper = p
                    refreshersLocal.forEach { it() }
                }
            }
            refreshersLocal += {
                val on = pickedPaper == p
                card.background = if (on) rounded(RAISED, px(10), ACCENT) else rounded(SURFACE, px(10), BORDER)
                label.setTextColor(if (on) ACCENT else TEXT)
                preview.invalidate()
            }
            grid.addView(card, GridLayout.LayoutParams().apply { setMargins(px(4), px(4), px(4), px(4)) })
        }
        root.addView(grid)
        refreshersLocal.forEach { it() }

        fun apply(onlyPage: Boolean) {
            if (onlyPage) {
                page.paper = pickedPaper.takeIf { it != nb.paper }
                page.paperColor = pickedColor.takeIf { it != nb.paperColor }
                page.version++
            } else {
                nb.paper = pickedPaper
                nb.paperColor = pickedColor
                nb.pages.forEach { it.paper = null; it.paperColor = null; it.version++ }
            }
            nb.modified = System.currentTimeMillis()
            view.paperChanged()
            store.save(nb)
        }
        val b = AlertDialog.Builder(this)
            .setTitle(if (nb.canvas) "Papier & Farbe" else "Papier, Farbe & Vorlagen")
            .setView(ScrollView(this).apply { addView(root) })
            .setNegativeButton("Abbrechen", null)
        if (nb.pages.size > 1) b.setPositiveButton("Alle Seiten") { _, _ -> apply(false) }.setNeutralButton("Nur Seite ${at + 1}") { _, _ -> apply(true) }
        else b.setPositiveButton("Übernehmen") { _, _ -> apply(false) }
        b.show()
    }

    /** Bookmarked pages; tap jumps there. */
    private fun tocDialog(nb: Notebook) {
        val view = noteView ?: return
        val marked = nb.pages.withIndex().filter { it.value.bookmark != null }
        val at = view.currentPage() - 1
        val b = AlertDialog.Builder(this).setTitle("Inhaltsverzeichnis")
        if (marked.isEmpty()) b.setMessage("Noch keine Lesezeichen. Unten die aktuelle Seite markieren, oder in der Seitenübersicht lange auf eine Seite drücken.")
        else b.setItems(marked.map { "${it.value.bookmark}   ·   Seite ${it.index + 1}" }.toTypedArray()) { _, w -> view.showPage(marked[w].index) }
        b.setPositiveButton(if (nb.pages[at].bookmark == null) "Seite ${at + 1} markieren" else "Lesezeichen Seite ${at + 1}") { _, _ -> editBookmark(nb, at) }
            .setNegativeButton("Schließen", null).show()
    }

    private fun editBookmark(nb: Notebook, i: Int, done: () -> Unit = {}) {
        val page = nb.pages[i]
        val field = EditText(this).apply {
            setText(page.bookmark ?: "Seite ${i + 1}"); setSelectAllOnFocus(true); isSingleLine = true // typing replaces the suggestion
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(60))
        }
        fun set(v: String?) {
            page.bookmark = v
            nb.modified = System.currentTimeMillis()
            store.save(nb)
            note(if (v == null) "Lesezeichen entfernt" else "Lesezeichen: $v")
            done()
        }
        val b = AlertDialog.Builder(this).setTitle("Lesezeichen für Seite ${i + 1}")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(field) })
            .setPositiveButton("OK") { _, _ -> set(field.text.toString().trim().ifEmpty { null }) }
            .setNegativeButton("Abbrechen", null)
        if (page.bookmark != null) b.setNeutralButton("Entfernen") { _, _ -> set(null) }
        b.show().window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        field.requestFocus()
    }

    private fun renameOpen(nb: Notebook) {
        val name = EditText(this).apply { setText(nb.name); selectAll() }
        AlertDialog.Builder(this).setTitle("Umbenennen")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(name) })
            .setPositiveButton("OK") { _, _ ->
                nb.name = name.text.toString().trim().ifEmpty { nb.name }
                nb.modified = System.currentTimeMillis()
                titleView?.text = nb.name
                store.save(nb)
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    // ---------------- settings ----------------

    private fun updateKeepScreenOn() {
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (open != null && settings.keepScreenOn) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun applyLiveSettings(resetEraserMode: Boolean = false) {
        noteView?.applySettings(settings, settings.darkPaper && night(), resetEraserMode = resetEraserMode)
        updateKeepScreenOn()
        if (open != null) refreshTools()
    }

    private fun settingsDialog() {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(6), px(18), px(12))
        }
        val refreshAll = ArrayList<() -> Unit>()
        var currentCard: LinearLayout? = null
        var cardRows = 0

        fun section(title: String, icon: Int, first: Boolean = false) {
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(4), if (first) px(4) else px(16), px(4), px(6))
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(ACCENT)
                }, LinearLayout.LayoutParams(px(16), px(16)).apply { marginEnd = px(8) })
                addView(TextView(context).apply {
                    text = title
                    setTextColor(ACCENT)
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })
            })
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(RAISED, px(14), BORDER)
                setPadding(px(14), px(4), px(14), px(4))
            }
            list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            currentCard = card
            cardRows = 0
        }

        fun cardDivider() {
            if (cardRows > 0) currentCard?.addView(View(this).apply { setBackgroundColor(BORDER); alpha = 0.6f },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(1)))
            cardRows++
        }

        fun iconBadge(icon: Int) = FrameLayout(this).apply {
            background = rounded(SURFACE, px(9), BORDER)
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(getColor(R.color.icon))
            }, FrameLayout.LayoutParams(px(17), px(17), Gravity.CENTER))
        }

        fun toggle(icon: Int, title: String, desc: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            cardDivider()
            val sw = android.widget.Switch(this).apply {
                isChecked = get()
                thumbTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(ACCENT, MUTED),
                )
                trackTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf((ACCENT and 0x00FFFFFF) or 0x66000000, BORDER),
                )
                setOnCheckedChangeListener { _, checked ->
                    set(checked)
                    applyLiveSettings()
                    refreshAll.forEach { it() }
                }
            }
            refreshAll += { if (sw.isChecked != get()) sw.isChecked = get() }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(10), 0, px(10))
                addView(iconBadge(icon), LinearLayout.LayoutParams(px(32), px(32)).apply { marginEnd = px(12) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply { text = title; setTextColor(TEXT); textSize = 14.5f })
                    addView(TextView(context).apply { text = desc; setTextColor(MUTED); textSize = 12f })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(10) })
                addView(sw)
                setOnClickListener { sw.toggle() }
            }
            currentCard?.addView(row)
        }

        fun <T> choice(icon: Int, title: String, desc: String, items: List<Pair<String, T>>, get: () -> T, set: (T) -> Unit, onPick: () -> Unit = {}) {
            cardDivider()
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, px(10), 0, px(10))
            }
            block.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(iconBadge(icon), LinearLayout.LayoutParams(px(32), px(32)).apply { marginEnd = px(12) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply { text = title; setTextColor(TEXT); textSize = 14.5f })
                    addView(TextView(context).apply { text = desc; setTextColor(MUTED); textSize = 12f })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(px(44), px(8), 0, 0) }
            val buttons = ArrayList<TextView>()
            fun paint() {
                val cur = get()
                for ((i, btn) in buttons.withIndex()) {
                    val on = items[i].second == cur
                    btn.background = rounded(if (on) ACCENT else SURFACE, px(12), if (on) null else BORDER)
                    btn.setTextColor(if (on) getColor(R.color.on_accent) else TEXT)
                }
            }
            for ((label, value) in items) {
                val chip = TextView(this).apply {
                    text = label; textSize = 13f
                    setPadding(px(11), px(6), px(11), px(6))
                    setOnClickListener {
                        set(value)
                        onPick()
                        applyLiveSettings()
                        refreshAll.forEach { it() }
                    }
                }
                buttons += chip
                row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = px(6) })
            }
            refreshAll += { paint() }
            block.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
            currentCard?.addView(block)
        }

        section("Stift & Eingabe", R.drawable.ic_pen, first = true)
        toggle(
            R.drawable.ic_hand,
            "Nur mit Stift (S Pen) schreiben",
            "Finger scrollen und zoomen immer – kein versehentliches Zeichnen.",
            { settings.fingerScrolls },
            { settings.fingerScrolls = it },
        )
        toggle(
            R.drawable.ic_feather,
            "Bewegungsvorhersage",
            "Berechnet die nächste Stiftposition voraus für geringere Latenz.",
            { settings.motionPrediction },
            { settings.motionPrediction = it },
        )
        choice(
            R.drawable.ic_pen,
            "S-Pen-Seitentaste (Klick beim Schweben)",
            "Gedrückt halten beim Schreiben radiert immer.",
            PenButtonAction.entries.map { it.label to it },
            { settings.penButtonAction },
            { settings.penButtonAction = it },
        )
        choice(
            R.drawable.ic_pencil,
            "Druck-Glättung",
            "Wie stark die Strichstärke auf Druckänderungen reagiert.",
            listOf("Direkt" to 0.1f, "Standard" to 0.4f, "Weich" to 0.7f),
            { settings.pressureSmoothing },
            { settings.pressureSmoothing = it },
        )
        toggle(
            R.drawable.ic_undo,
            "2-/3-Finger-Tippen",
            "Zwei Finger = Rückgängig, drei Finger = Wiederholen.",
            { settings.fingerTapUndo },
            { settings.fingerTapUndo = it },
        )

        section("Zeichnen & Werkzeuge", R.drawable.ic_brush)
        toggle(
            R.drawable.ic_feather,
            "Anti-Aliasing (Kantenglättung)",
            "Glättet pixelige Kanten an Strichen für sauberere Schrift.",
            { settings.antiAliasing },
            { settings.antiAliasing = it },
        )
        choice(
            R.drawable.ic_brush,
            "Live-Strichglättung (Monoline)",
            "Rundet Linien live beim Schreiben ab (wie YFPaint Monoline).",
            SmoothLevel.entries.map { it.label to it },
            { settings.smoothLevel },
            { settings.smoothLevel = it },
        )
        toggle(
            R.drawable.ic_lasso,
            "Automatische Formerkennung",
            "Stift am Strichende kurz halten für Linien, Pfeile, Kreise & Rechtecke.",
            { settings.shapeRecognition },
            { settings.shapeRecognition = it },
        )
        choice(
            R.drawable.ic_lasso,
            "Haltezeit für Formen",
            "Wie lange der Stift am Strichende ruhen muss.",
            listOf("Kurz (400 ms)" to 400L, "Standard (600 ms)" to 600L, "Lang (900 ms)" to 900L),
            { settings.shapeHoldMs },
            { settings.shapeHoldMs = it },
        )
        choice(
            R.drawable.ic_eraser,
            "Radierer-Modus (Standard)",
            "Ganze Striche entfernen oder nur den Bereich unter dem Stift.",
            listOf("Ganze Striche" to false, "Bereich" to true),
            { settings.defaultPartialErase },
            { settings.defaultPartialErase = it },
            onPick = { noteView?.partialErase = settings.defaultPartialErase },
        )
        choice(
            R.drawable.ic_eraser,
            "Radierer-Größe",
            "Durchmesser des Radierers auf dem Bildschirm.",
            listOf("Klein" to 10f, "Mittel" to 14f, "Groß" to 22f),
            { settings.eraserRadiusDp },
            { settings.eraserRadiusDp = it },
        )
        toggle(
            R.drawable.ic_eraser,
            "Radierer-Kreis anzeigen",
            "Zeigt beim Radieren den blauen Umriss des Radierers.",
            { settings.showEraserCursor },
            { settings.showEraserCursor = it },
        )
        toggle(
            R.drawable.ic_ruler,
            "Lineal-Winkel einrasten",
            "Rastet beim Drehen magnetisch bei 0°, 45° und 90° ein.",
            { settings.rulerSnap },
            { settings.rulerSnap = it },
        )

        section("Neue Notizbücher & Anzeige", R.drawable.ic_file)
        choice(
            R.drawable.ic_pages,
            "Standard-Art",
            "Vorauswahl beim Anlegen neuer Notizbücher.",
            listOf("Seiten (A4)" to false, "Endlose Leinwand" to true),
            { settings.defaultCanvas },
            { settings.defaultCanvas = it },
        )
        choice(
            R.drawable.ic_file,
            "Standard-Papier",
            "Vorauswahl für das Papier neuer Notizbücher.",
            Paper.entries.take(Paper.PATTERNS).map { PAPER_NAMES.getValue(it) to it },
            { settings.defaultPaper },
            { settings.defaultPaper = it },
        )
        toggle(
            R.drawable.ic_file,
            "Dunkles Papier im Dunkelmodus",
            "Zeigt Seiten dunkel und dunkle Tinte hell, solange das Gerät im Dunkelmodus ist. Importierte PDF-Seiten bleiben hell.",
            { settings.darkPaper },
            { settings.darkPaper = it },
        )
        toggle(
            R.drawable.ic_upload,
            "Dunkel exportieren",
            "PDF und PNG auf dunklem Papier teilen. Aus: in der Papierfarbe des Notizbuchs.",
            { settings.darkExport },
            { settings.darkExport = it },
        )
        toggle(
            R.drawable.ic_settings,
            "Bildschirm im Editor wach halten",
            "Verhindert automatisches Abdunkeln beim Lesen oder Mitschreiben.",
            { settings.keepScreenOn },
            { settings.keepScreenOn = it },
        )

        section("Sync", R.drawable.ic_upload)
        val syncRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(10), 0, px(10))
            addView(iconBadge(R.drawable.ic_upload), LinearLayout.LayoutParams(px(32), px(32)).apply { marginEnd = px(12) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = if (syncUrl.isEmpty()) "Sync mit yfsrv1 einrichten …" else "Sync mit yfsrv1"
                    setTextColor(ACCENT); textSize = 14.5f
                })
                if (syncUrl.isNotEmpty()) addView(TextView(context).apply { text = syncUrl; setTextColor(MUTED); textSize = 12f })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener { syncSettings() }
        }
        currentCard?.addView(syncRow)

        refreshAll.forEach { it() }
        AlertDialog.Builder(this)
            .setTitle("Einstellungen")
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Fertig", null)
            .setNeutralButton("Standard") { _, _ ->
                settings.reset()
                applyLiveSettings(resetEraserMode = true)
                note("Einstellungen zurückgesetzt")
            }
            .show()
    }

    // ---------------- sync with yfsrv1 ----------------

    private val prefs get() = getSharedPreferences("yfnotes", MODE_PRIVATE)
    private val syncUrl get() = prefs.getString("sync_url", "") ?: ""
    private var lastSync = 0L

    /** Syncs when set up; automatic runs (library shown) at most every 30 s and quietly unless something happened. */
    private fun syncNow(manual: Boolean) {
        val url = syncUrl
        if (url.isEmpty() || (!manual && System.currentTimeMillis() - lastSync < 30_000)) return
        lastSync = System.currentTimeMillis()
        if (manual) note("Synchronisiere …")
        store.sync(url, open?.id) { msg, error -> ui.post {
            if (msg != null && (manual || !error)) note(msg, long = error)
            else if (manual) note("Sync: alles aktuell")
            if (msg != null && !error && open == null) showLibrary(sync = false)
        } }
    }

    /** Text tool tapped: new text on free space, edit or delete an existing text, delete a picture. */
    private fun editItem(nb: Notebook, page: Int, item: Item?, x: Float, y: Float) {
        val view = noteView ?: return
        if (item is ImageItem) {
            AlertDialog.Builder(this).setTitle("Bild entfernen?")
                .setPositiveButton("Entfernen") { _, _ -> view.putItem(page, item, null) }
                .setNegativeButton("Abbrechen", null).show()
            return
        }
        val old = item as TextItem?
        val field = EditText(this).apply {
            setText(old?.text ?: ""); setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 3; maxLines = 8
            filters = arrayOf(android.text.InputFilter.LengthFilter(5000))
        }
        val d = AlertDialog.Builder(this).setTitle(if (old == null) "Text" else "Text bearbeiten")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(field) })
            .setPositiveButton("OK") { _, _ ->
                val t = field.text.toString().trimEnd()
                if (t.isEmpty()) { if (old != null) view.putItem(page, old, null); return@setPositiveButton }
                val size = TEXT_SIZES[Ink.WIDTHS.indexOfFirst { it == view.size }.coerceAtLeast(0)]
                val width = if (nb.canvas) 640f else (PAGE_W - x - 40f).coerceAtLeast(160f)
                view.putItem(page, old, old?.let { TextItem(it.x, it.y, it.width, it.size, it.color, t) }
                    ?: TextItem(x, y - size / 2, width, size, view.color, t))
            }
            .setNegativeButton("Abbrechen", null)
        if (old != null) d.setNeutralButton("Löschen") { _, _ -> view.putItem(page, old, null) }
        d.show().window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        field.requestFocus()
    }

    private fun syncSettings() {
        val field = EditText(this).apply {
            setText(syncUrl.ifEmpty { "http://192.168.178.175:8097" }); inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this).setTitle("Sync mit yfsrv1")
            .setMessage("Adresse des Sync-Dienstes. Erreichbar nur im Heimnetz oder über das FritzBox-VPN. Synchronisiert wird beim Öffnen der Bibliothek.")
            .setView(FrameLayout(this).apply { setPadding(px(24), px(8), px(24), 0); addView(field) })
            .setPositiveButton("Speichern und synchronisieren") { _, _ ->
                prefs.edit().putString("sync_url", field.text.toString().trim()).apply()
                syncNow(manual = true)
            }
            .setNeutralButton("Sync aus") { _, _ -> prefs.edit().remove("sync_url").apply(); note("Sync aus") }
            .setNegativeButton("Abbrechen", null).show()
    }

    // ---------------- files: PDF and backup ----------------

    private fun toast(text: String) = note(text, long = true)

    @Suppress("DEPRECATION")
    private fun pick(code: Int, type: String) = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type), code)

    @Suppress("DEPRECATION")
    private fun backupAll() {
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(Date())
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip").putExtra(Intent.EXTRA_TITLE, "YFNotes-Sicherung-$date.zip"), BACKUP_TO)
    }

    /** A picture into the open notebook, in the middle of the screen. */
    private fun addImage(uri: Uri) {
        val nb = open ?: return
        store.importImage(contentResolver, uri, nb.id) { name, w, h, error -> ui.post {
            if (name == null) toast("Bild nicht lesbar: $error") else noteView?.addImage(name, w, h)
        } }
    }

    /** A PDF's pages behind the last page of the open notebook. */
    private fun addPdf(uri: Uri) {
        val nb = open ?: return
        toast("PDF wird angehängt …")
        store.addPdf(contentResolver, uri, nb.id) { file, n, error -> ui.post {
            val view = noteView
            if (file == null || view == null || open !== nb) { toast("PDF nicht lesbar: $error"); return@post }
            val first = nb.pages.size
            view.appendPdfPages(file, n)
            view.showPage(first)
            toast("$n ${if (n == 1) "Seite" else "Seiten"} angehängt")
        } }
    }

    /** A PDF as a new notebook. */
    private fun importPdf(uri: Uri) {
        toast("PDF wird importiert …")
        // The picker's display name ("Arbeitsblatt.pdf"), not the URI's id ("document:1000000018")
        val shown = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        val name = shown?.substringBeforeLast('.')?.take(60)?.ifBlank { null } ?: "PDF"
        store.importPdf(contentResolver, uri, name) { nb, error -> ui.post {
            if (nb == null) toast("Import fehlgeschlagen: $error") else { store.loaded(nb); showEditor(nb) }
        } }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            PICK_IMAGE -> addImage(uri)
            PICK_PDF_ADD -> addPdf(uri)
            PICK_PDF -> importPdf(uri)
            BACKUP_TO -> store.backup(contentResolver, uri) { n -> ui.post {
                toast(if (n < 0) "Sicherung fehlgeschlagen" else "$n ${if (n == 1) "Notizbuch" else "Notizbücher"} gesichert")
            } }
            RESTORE_FROM -> store.restore(contentResolver, uri) { restored, skipped -> ui.post {
                toast(if (restored < 0) "Wiederherstellen fehlgeschlagen" else
                    "$restored wiederhergestellt" + if (skipped > 0) ", $skipped übersprungen (schon vorhanden oder defekt)" else "")
                if (open == null) showLibrary()
            } }
        }
    }

    private fun sharePdf(nb: Notebook) {
        toast("PDF wird erstellt …")
        store.exportPdf(nb, settings.darkExport) { file -> ui.post {
            if (file == null) { toast("PDF-Export fehlgeschlagen"); return@post }
            val uri = FileProvider.getUriForFile(this, "$packageName.share", file)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/pdf")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "PDF teilen"))
        } }
    }

    private fun sharePng(nb: Notebook, pageIndex: Int) {
        toast("PNG wird erstellt …")
        store.exportPng(nb, pageIndex, settings.darkExport) { file -> ui.post {
            if (file == null) { toast("PNG-Export fehlgeschlagen"); return@post }
            val uri = FileProvider.getUriForFile(this, "$packageName.share", file)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "PNG teilen"))
        } }
    }

    /** Picks a destination page and moves the current lasso selection there. */
    private fun moveSelectionDialog(nb: Notebook) {
        val view = noteView ?: return
        val from = view.selectionPage
        val targets = nb.pages.indices.filter { it != from }
        if (targets.isEmpty()) return
        val labels = targets.map { "Seite ${it + 1}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Auf Seite verschieben")
            .setItems(labels) { _, which -> view.moveSelectionToPage(targets[which]) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /** On-device search across typed text and recognized handwriting in the open notebook. */
    private fun searchDialog(nb: Notebook) {
        val view = noteView ?: return
        val field = EditText(this).apply {
            hint = "Suchbegriff …"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        val status = TextView(this).apply {
            setTextColor(MUTED); textSize = 13f; setPadding(0, px(8), 0, px(4))
            text = "Durchsucht Textfelder und Handschrift auf dem Gerät."
        }
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: AlertDialog? = null
        fun runSearch() {
            val q = field.text.toString().trim()
            if (q.isEmpty()) return
            results.removeAllViews()
            status.text = "Suche …"
            HandwritingSearch.searchNotebook(
                nb = nb,
                query = q,
                onStatus = { msg -> ui.post { status.text = msg } },
                onDone = { hits, err -> ui.post {
                    results.removeAllViews()
                    status.text = when {
                        err != null && hits.isEmpty() -> err
                        err != null -> "${hits.size} Treffer (nur Textfelder – $err)"
                        hits.isEmpty() -> "Keine Treffer für „$q“."
                        hits.size == 1 -> "1 Treffer:"
                        else -> "${hits.size} Treffer:"
                    }
                    for (hit in hits) {
                        results.addView(LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            background = rounded(RAISED, px(12))
                            setPadding(px(12), px(10), px(12), px(10))
                            addView(TextView(context).apply {
                                text = if (nb.canvas) "Leinwand" else "Seite ${hit.pageIndex + 1}"
                                setTextColor(ACCENT); textSize = 13f
                            })
                            addView(TextView(context).apply {
                                text = hit.snippet; setTextColor(TEXT); textSize = 14f; maxLines = 2
                            })
                            setOnClickListener {
                                if (!nb.canvas) view.showPage(hit.pageIndex)
                                dialog?.dismiss()
                            }
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = px(6)
                        })
                    }
                } },
            )
        }
        field.setOnEditorActionListener { _, _, _ -> runSearch(); true }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(12), px(24), px(8))
            addView(field)
            addView(status)
            addView(ScrollView(context).apply {
                addView(results)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(240)))
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Suchen")
            .setView(container)
            .setPositiveButton("Suchen", null)
            .setNegativeButton("Schließen", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { runSearch() }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        field.requestFocus()
    }

    // ---------------- small pieces ----------------

    private var noteCard: View? = null
    private val hideNote = Runnable {
        noteCard?.let { runCatching { windowManager.removeView(it) } }
        noteCard = null
    }

    /** A short message as a floating card below the toolbar (window animation like the dialog cards). */
    /** Pastes [Clip] into the page in view; pictures from another notebook get a copy of their file here. */
    private fun paste(nb: Notebook, view: NoteView) {
        if (Clip.strokes.isEmpty() && Clip.items.isEmpty()) { note("Nichts kopiert: mit dem Lasso auswählen, dann „Kopieren“"); return }
        // ponytail: copies picture files on the UI thread (≤2048 px JPEGs, fast); move to the store's thread if it stutters.
        var next = System.currentTimeMillis()
        val items = Clip.items.mapNotNull { item ->
            if (item !is ImageItem || Clip.nb == nb.id) return@mapNotNull item
            val src = store.imgFile(Clip.nb, item.file)
            if (!src.exists()) return@mapNotNull null // source notebook deleted meanwhile
            var dst: java.io.File
            do { dst = store.imgFile(nb.id, "${next++}.jpg") } while (dst.exists())
            dst.parentFile?.mkdirs()
            runCatching { src.copyTo(dst) }.getOrNull() ?: return@mapNotNull null
            ImageItem(item.left, item.top, item.right, item.bottom, dst.name, item.rotation)
        }
        view.paste(Clip.strokes, items)
    }

    private fun note(text: String, long: Boolean = false) {
        if (isFinishing || isDestroyed) return
        ui.removeCallbacks(hideNote)
        // One already showing just takes the new text (quick undos would otherwise flicker in and out).
        (noteCard as? ViewGroup)?.let {
            (it.getChildAt(0) as TextView).text = text
            ui.postDelayed(hideNote, if (long) 3500 else 2000)
            return
        }
        val pad = px(12) // room for the shadow
        val v = FrameLayout(this).apply {
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply {
                this.text = text; textSize = 14f; setTextColor(TEXT); gravity = Gravity.CENTER
                maxWidth = minOf(px(520), resources.displayMetrics.widthPixels - px(32))
                background = rounded(SURFACE, px(22), BORDER)
                elevation = px(6).toFloat()
                setPadding(px(18), px(11), px(18), px(11))
            })
        }
        windowManager.addView(v, android.view.WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = px(if (compact) 68 else 76) - pad // below the toolbar
            windowAnimations = R.style.YF_CardAnimation
        })
        noteCard = v
        ui.postDelayed(hideNote, if (long) 3500 else 2000)
    }

    override fun onDestroy() {
        ui.removeCallbacks(hideNote)
        noteCard?.let { runCatching { windowManager.removeViewImmediate(it) } }
        noteCard = null
        super.onDestroy()
    }

    /** Keeps content out of the system bars and cutouts (edge-to-edge on Android 15+; no-op where the window already does it). */
    private fun View.safeArea() = setOnApplyWindowInsetsListener { v, insets ->
        val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        v.setPadding(b.left, b.top, b.right, b.bottom)
        insets
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius.toFloat()
        if (stroke != null) setStroke(px(1), stroke)
    }

    private fun iconButton(icon: Int, label: String, tint: Boolean = true, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        if (tint) imageTintList = ColorStateList.valueOf(getColor(R.color.icon))
        background = null
        contentDescription = label
        tooltipText = label
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = px(if (compact) 7 else 9)
        val sz = px(if (compact) 36 else 40)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(sz, sz)
        springy()
        bindHover?.invoke(this) { contentDescription?.toString().orEmpty() }
        setOnClickListener { hideHover?.invoke(); click() }
    }

    private fun pill(label: String, icon: Int, click: () -> Unit) = TextView(this).apply {
        text = label; textSize = 15f; setTextColor(getColor(R.color.on_accent))
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawableTintList = ColorStateList.valueOf(getColor(R.color.on_accent))
        compoundDrawablePadding = px(6)
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(ACCENT, px(20))
        if (label.isEmpty()) { compoundDrawablePadding = 0; setPadding(px(11), px(9), px(11), px(9)) }
        else setPadding(px(14), px(9), px(16), px(9))
        springy(0.95f)
        setOnClickListener { click() }
    }

    private class MenuItem(val label: String, val icon: Int = 0, val danger: Boolean = false, val run: () -> Unit)

    /** App-styled floating dropdown menu replacing Android's stock PopupMenu everywhere. */
    private fun showMenu(anchor: View, items: List<MenuItem>) {
        hideHover?.invoke()
        if (items.isEmpty()) return
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(SURFACE, px(16), BORDER)
            elevation = px(8).toFloat()
            setPadding(px(8), px(8), px(8), px(8))
            minimumWidth = px(210)
        }
        val popup = android.widget.PopupWindow(
            content,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            elevation = px(8).toFloat()
        }
        val dangerCol = getColor(R.color.danger)
        val iconCol = getColor(R.color.icon)
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(14), px(10))
                springy(0.97f)
                if (item.icon != 0) {
                    addView(ImageView(context).apply {
                        setImageResource(item.icon)
                        imageTintList = ColorStateList.valueOf(if (item.danger) dangerCol else iconCol)
                    }, LinearLayout.LayoutParams(px(18), px(18)).apply { marginEnd = px(10) })
                }
                addView(TextView(context).apply {
                    text = item.label
                    setTextColor(if (item.danger) dangerCol else TEXT)
                    textSize = 14.5f
                    maxLines = 1
                })
                setOnClickListener {
                    popup.dismiss()
                    item.run()
                }
            }
            content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also { anchor.getLocationOnScreen(it) }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val xOff = if (loc[0] + content.measuredWidth > screenW - px(12)) anchor.width - content.measuredWidth else 0
        val yOff = if (loc[1] + anchor.height + content.measuredHeight > screenH - px(16)) -(anchor.height + content.measuredHeight + px(8)) else px(8)
        popup.showAsDropDown(anchor, xOff, yOff)
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(BORDER)
        val m = px(if (compact) 4 else 6)
        layoutParams = LinearLayout.LayoutParams(px(1), px(24)).apply { marginStart = m; marginEnd = m }
    }
}
