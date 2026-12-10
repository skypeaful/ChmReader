package com.rustchm.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class RecentFile(
    val path: String,
    val name: String,
    val lastPage: String,
    val lastScrollY: Int,
    val timestamp: Long
)

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("rust_chm_prefs", Context.MODE_PRIVATE)

    var fullScreen: Boolean
        get() = prefs.getBoolean("full_screen", false)
        set(v) = prefs.edit().putBoolean("full_screen", v).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", false)
        set(v) = prefs.edit().putBoolean("keep_screen_on", v).apply()

    var lowLightMode: Boolean
        get() = prefs.getBoolean("low_light_mode", false)
        set(v) = prefs.edit().putBoolean("low_light_mode", v).apply()

    var hideZoomButtons: Boolean
        get() = prefs.getBoolean("hide_zoom_buttons", true)
        set(v) = prefs.edit().putBoolean("hide_zoom_buttons", v).apply()

    var useDesktopView: Boolean
        get() = prefs.getBoolean("use_desktop_view", false)
        set(v) = prefs.edit().putBoolean("use_desktop_view", v).apply()

    var useFixedTableLayout: Boolean
        get() = prefs.getBoolean("use_fixed_table_layout", true)
        set(v) = prefs.edit().putBoolean("use_fixed_table_layout", v).apply()

    var disableJavascript: Boolean
        get() = prefs.getBoolean("disable_javascript", false)
        set(v) = prefs.edit().putBoolean("disable_javascript", v).apply()

    var textZoom: Int
        get() = prefs.getInt("text_zoom", 110)
        set(v) = prefs.edit().putInt("text_zoom", v.coerceIn(50, 350)).apply()

    var lastDir: String
        get() = prefs.getString("last_dir", "") ?: ""
        set(v) = prefs.edit().putString("last_dir", v).apply()

    fun getRecentFiles(): List<RecentFile> {
        val raw = prefs.getString("recent_files", "[]") ?: "[]"
        val list = mutableListOf<RecentFile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    RecentFile(
                        path = o.optString("path"),
                        name = o.optString("name"),
                        lastPage = o.optString("lastPage"),
                        lastScrollY = o.optInt("lastScrollY", 0),
                        timestamp = o.optLong("timestamp", 0L)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list.sortedByDescending { it.timestamp }
    }

    fun saveRecentFile(path: String, name: String, lastPage: String, lastScrollY: Int) {
        val current = getRecentFiles().filterNot { it.path == path }.toMutableList()
        current.add(0, RecentFile(path, name, lastPage, lastScrollY, System.currentTimeMillis()))
        val trimmed = current.take(20)
        val arr = JSONArray()
        for (item in trimmed) {
            val o = JSONObject()
            o.put("path", item.path)
            o.put("name", item.name)
            o.put("lastPage", item.lastPage)
            o.put("lastScrollY", item.lastScrollY)
            o.put("timestamp", item.timestamp)
            arr.put(o)
        }
        prefs.edit().putString("recent_files", arr.toString()).apply()
    }

    fun getLastPosition(filePath: String): Pair<String, Int>? {
        val item = getRecentFiles().firstOrNull { it.path == filePath } ?: return null
        if (item.lastPage.isBlank()) return null
        return Pair(item.lastPage, item.lastScrollY)
    }
}
