package de.yfserver.notes

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Phase 0: only the logo and the name. The library and the editor come in phase 1 (PLAN.md). */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ImageView(context).apply { setImageResource(R.drawable.logo) },
                LinearLayout.LayoutParams((96 * dp).toInt(), (96 * dp).toInt()))
            addView(TextView(context).apply {
                text = "YFNotes"
                textSize = 28f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.text))
                setPadding(0, (16 * dp).toInt(), 0, 0)
            })
            addView(TextView(context).apply {
                text = "Kommt bald: Notizbücher mit dem S Pen."
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.muted))
            })
        })
    }
}
