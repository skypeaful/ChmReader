package com.rustchm.reader

object ChmNative {
    init {
        System.loadLibrary("chm_core")
    }

    external fun nativeOpen(path: String): Long
    external fun nativeClose(handle: Long)
    external fun nativeGetInfoJson(handle: Long): String
    external fun nativeGetTocJson(handle: Long): String
    external fun nativeReadFile(handle: Long, path: String): ByteArray?
    external fun nativeReadHtmlUtf8(handle: Long, path: String): String?
    external fun nativeGetCharsetName(handle: Long): String
    external fun nativeSearchJson(
        handle: Long,
        query: String,
        wholeWord: Boolean,
        maxResults: Int
    ): String
}
