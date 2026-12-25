package de.yfserver.notes

import android.content.SharedPreferences

/** What a short hover-click on the S Pen side button does. */
enum class PenButtonAction(val label: String) {
    HIGHLIGHTER("Textmarker"),
    ERASER("Radierer"),
    UNDO("Rückgängig"),
    NONE("Aus"),
}

/**
 * Live stroke smoothing level (same stabilizer formula as YFPaint's Monoline brush: k = 1 - s * 0.92).
 * - [ema]: live coordinate trailing weight (0 = raw, 0.46 = YFPaint Monoline, 0.92 = YFPaint max).
 * - [minStep]: minimum point spacing in page units before gentle post-smoothing.
 * - [passes]: light endpoint-preserving smoothing passes on pen-up.
 * - [curves]: draw quadratic Bézier curves instead of straight polygonal segments.
 */
enum class SmoothLevel(val label: String, val ema: Float, val minStep: Float, val passes: Int, val curves: Boolean) {
    OFF("Aus", 0f, 0f, 0, false),
    LOW("Niedrig", 0.30f * 0.92f, 0.5f, 1, true),
    MEDIUM("Mittel", 0.50f * 0.92f, 0.8f, 1, true),
    HIGH("Hoch", 0.70f * 0.92f, 1.2f, 2, true),
    VERY_HIGH("Sehr hoch", 0.85f * 0.92f, 1.6f, 3, true),
    MAX("Maximal", 1.00f * 0.92f, 2.0f, 4, true),
}

/**
 * Persistent user settings stored in SharedPreferences ("yfnotes").
 * Every setting takes effect immediately in NoteView and MainActivity.
 */
class Settings(private val prefs: SharedPreferences) {

    /** Finger only scrolls/zooms; only a stylus (S Pen) writes. Shared with the editor's hand button. */
    var fingerScrolls: Boolean
        get() = prefs.getBoolean("finger_scrolls", false)
        set(v) { prefs.edit().putBoolean("finger_scrolls", v).apply() }

    /** Predict next stylus position to hide display latency (androidx.input:input-motionprediction). */
    var motionPrediction: Boolean
        get() = prefs.getBoolean("motion_prediction", true)
        set(v) { prefs.edit().putBoolean("motion_prediction", v).apply() }

    /** Edge smoothing (anti-aliasing) on strokes and live ink. */
    var antiAliasing: Boolean
        get() = prefs.getBoolean("anti_aliasing", true)
        set(v) { prefs.edit().putBoolean("anti_aliasing", v).apply() }

    /** Stroke smoothing strength (off / low / medium / high). */
    var smoothLevel: SmoothLevel
        get() {
            val saved = prefs.getString("smooth_level", null)
            if (saved != null) return runCatching { SmoothLevel.valueOf(saved) }.getOrDefault(SmoothLevel.MEDIUM)
            return if (prefs.getBoolean("stroke_smoothing", true)) SmoothLevel.MEDIUM else SmoothLevel.OFF
        }
        set(v) { prefs.edit().putString("smooth_level", v.name).apply() }

    /** Action for a short hover click on the S Pen side button. */
    var penButtonAction: PenButtonAction
        get() = runCatching { PenButtonAction.valueOf(prefs.getString("pen_button_action", null) ?: "") }
            .getOrDefault(PenButtonAction.HIGHLIGHTER)
        set(v) { prefs.edit().putString("pen_button_action", v.name).apply() }

    /** Share of previous pressure/tilt kept on each point: 0.1 (direct), 0.4 (balanced), 0.7 (smooth). */
    var pressureSmoothing: Float
        get() = prefs.getFloat("pressure_smoothing", 0.4f).coerceIn(0f, 0.85f)
        set(v) { prefs.edit().putFloat("pressure_smoothing", v).apply() }

    /** Two-finger tap undoes, three-finger tap redoes. */
    var fingerTapUndo: Boolean
        get() = prefs.getBoolean("finger_tap_undo", true)
        set(v) { prefs.edit().putBoolean("finger_tap_undo", v).apply() }

    /** Holding the pen still at the end of a stroke turns it into a clean line/arrow/shape. */
    var shapeRecognition: Boolean
        get() = prefs.getBoolean("shape_recognition", true)
        set(v) { prefs.edit().putBoolean("shape_recognition", v).apply() }

    /** Hold duration in ms before shape recognition triggers (400 / 600 / 900). */
    var shapeHoldMs: Long
        get() = prefs.getLong("shape_hold_ms", 600L).coerceIn(250L, 1500L)
        set(v) { prefs.edit().putLong("shape_hold_ms", v).apply() }

    /** Default eraser mode when opening a notebook (false = whole strokes, true = area). */
    var defaultPartialErase: Boolean
        get() = prefs.getBoolean("default_partial_erase", false)
        set(v) { prefs.edit().putBoolean("default_partial_erase", v).apply() }

    /** Eraser touch radius in screen dp (10 / 14 / 22). */
    var eraserRadiusDp: Float
        get() = prefs.getFloat("eraser_radius_dp", 14f).coerceIn(6f, 36f)
        set(v) { prefs.edit().putFloat("eraser_radius_dp", v).apply() }

    /** Show the blue circle indicator while erasing. */
    var showEraserCursor: Boolean
        get() = prefs.getBoolean("show_eraser_cursor", true)
        set(v) { prefs.edit().putBoolean("show_eraser_cursor", v).apply() }

    /** Snap ruler angle to 0/45/90 deg steps when rotating with two fingers. */
    var rulerSnap: Boolean
        get() = prefs.getBoolean("ruler_snap", true)
        set(v) { prefs.edit().putBoolean("ruler_snap", v).apply() }

    /** Default notebook kind in the "New notebook" dialog (false = A4 pages, true = endless canvas). */
    var defaultCanvas: Boolean
        get() = prefs.getBoolean("default_canvas", false)
        set(v) { prefs.edit().putBoolean("default_canvas", v).apply() }

    /** Default paper template in the "New notebook" dialog. */
    var defaultPaper: Paper
        get() = runCatching { Paper.valueOf(prefs.getString("default_paper", null) ?: "") }
            .getOrDefault(Paper.LINED)
        set(v) { prefs.edit().putString("default_paper", v.name).apply() }

    /** Show the pages on dark paper while the system is in dark mode (display only, the notebook stays as it is). */
    var darkPaper: Boolean
        get() = prefs.getBoolean("dark_paper", false)
        set(v) { prefs.edit().putBoolean("dark_paper", v).apply() }

    /** Share PDF and PNG on dark paper too (otherwise in the notebook's own paper color). */
    var darkExport: Boolean
        get() = prefs.getBoolean("dark_export", false)
        set(v) { prefs.edit().putBoolean("dark_export", v).apply() }

    /** Keep screen awake while a notebook is open in the editor. */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", false)
        set(v) { prefs.edit().putBoolean("keep_screen_on", v).apply() }

    /** Resets all user settings to defaults (keeps sync URL, inbox ID, and pen favorites). */
    fun reset() {
        prefs.edit()
            .remove("finger_scrolls")
            .remove("motion_prediction")
            .remove("anti_aliasing")
            .remove("stroke_smoothing")
            .remove("smooth_level")
            .remove("pen_button_action")
            .remove("pressure_smoothing")
            .remove("finger_tap_undo")
            .remove("shape_recognition")
            .remove("shape_hold_ms")
            .remove("default_partial_erase")
            .remove("eraser_radius_dp")
            .remove("show_eraser_cursor")
            .remove("ruler_snap")
            .remove("default_canvas")
            .remove("default_paper")
            .remove("dark_paper")
            .remove("dark_export")
            .remove("keep_screen_on")
            .apply()
    }
}
