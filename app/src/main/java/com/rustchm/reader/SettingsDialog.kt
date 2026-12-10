package com.rustchm.reader

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object SettingsDialog {

    fun show(context: Context, prefs: PrefsManager, onSettingsChanged: () -> Unit) {
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val header = TextView(context).apply {
            text = "READER PREFERENCES"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            setPadding(0, dp(context, 4), 0, dp(context, 10))
        }
        container.addView(header)

        fun addToggle(
            title: String,
            subtitle: String?,
            initial: Boolean,
            onChange: (Boolean) -> Unit
        ) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 12), 0, dp(context, 12))
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 16f
            }
            textCol.addView(tvTitle)
            if (!subtitle.isNullOrBlank()) {
                val tvSub = TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#9CA3AF"))
                    textSize = 12.5f
                    setPadding(0, dp(context, 3), dp(context, 8), 0)
                }
                textCol.addView(tvSub)
            }
            val cb = CheckBox(context).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            }
            row.addView(textCol)
            row.addView(cb)
            row.setOnClickListener { cb.isChecked = !cb.isChecked }
            container.addView(row)

            val divider = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                setBackgroundColor(Color.parseColor("#2A2A2A"))
            }
            container.addView(divider)
        }

        addToggle(
            "Full screen",
            "Hide status & navigation bars while reading",
            prefs.fullScreen
        ) { prefs.fullScreen = it }

        addToggle(
            "Keep Screen On",
            "Prevent screen from turning off automatically",
            prefs.keepScreenOn
        ) { prefs.keepScreenOn = it }

        addToggle(
            "Low Light Mode (Dark)",
            "Dark background with soft light text for night reading",
            prefs.lowLightMode
        ) { prefs.lowLightMode = it }

        addToggle(
            "Hide zoom buttons",
            "Hide on-screen +/- zoom controls (pinch 2 fingers still works)",
            prefs.hideZoomButtons
        ) { prefs.hideZoomButtons = it }

        addToggle(
            "Use desktop view",
            "Disable mobile reflow if a CHM page cannot scroll properly",
            prefs.useDesktopView
        ) { prefs.useDesktopView = it }

        addToggle(
            "Use Fixed Table Layout Style",
            "Force wide HTML tables to wrap and reflow inside screen width",
            prefs.useFixedTableLayout
        ) { prefs.useFixedTableLayout = it }

        addToggle(
            "Disable JavaScript",
            "Turn off page scripts for faster load or to fix broken CHM scrolling",
            prefs.disableJavascript
        ) { prefs.disableJavascript = it }

        scroll.addView(container)

        AlertDialog.Builder(context)
            .setTitle("Rust CHM Reader")
            .setView(scroll)
            .setPositiveButton("Apply") { _, _ -> onSettingsChanged() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}
