package com.rustchm.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BookmarkItem(
    val id: Long,
    val title: String,
    val pagePath: String,
    val scrollY: Int,
    val createdAt: Long
)

class BookmarkManager(context: Context) {
    private val prefs = context.getSharedPreferences("rust_chm_bookmarks", Context.MODE_PRIVATE)

    private fun keyFor(filePath: String): String = "bm_" + filePath.hashCode().toString()

    fun getBookmarks(filePath: String): List<BookmarkItem> {
        val raw = prefs.getString(keyFor(filePath), "[]") ?: "[]"
        val list = mutableListOf<BookmarkItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    BookmarkItem(
                        id = o.optLong("id", i.toLong()),
                        title = o.optString("title", ""),
                        pagePath = o.optString("pagePath", ""),
                        scrollY = o.optInt("scrollY", 0),
                        createdAt = o.optLong("createdAt", 0L)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list.sortedByDescending { it.createdAt }
    }

    fun addBookmark(filePath: String, title: String, pagePath: String, scrollY: Int): BookmarkItem {
        val list = getBookmarks(filePath).toMutableList()
        val now = System.currentTimeMillis()
        val cleanTitle = title.ifBlank { pagePath.substringAfterLast('/') }
        val item = BookmarkItem(now, cleanTitle, pagePath, scrollY, now)
        list.add(0, item)
        saveList(filePath, list)
        return item
    }

    fun removeBookmark(filePath: String, id: Long) {
        val list = getBookmarks(filePath).filterNot { it.id == id }
        saveList(filePath, list)
    }

    private fun saveList(filePath: String, list: List<BookmarkItem>) {
        val arr = JSONArray()
        for (item in list) {
            val o = JSONObject()
            o.put("id", item.id)
            o.put("title", item.title)
            o.put("pagePath", item.pagePath)
            o.put("scrollY", item.scrollY)
            o.put("createdAt", item.createdAt)
            arr.put(o)
        }
        prefs.edit().putString(keyFor(filePath), arr.toString()).apply()
    }
}
