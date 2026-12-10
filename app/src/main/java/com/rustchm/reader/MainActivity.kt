package com.rustchm.reader

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JsResult
import android.webkit.JsPromptResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

data class TocEntry(val title: String, val path: String, val level: Int)
data class SearchResultItem(val title: String, val path: String, val snippet: String)

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
        private const val VIRTUAL_HOST = "chm.local"
        private const val VIRTUAL_BASE = "https://$VIRTUAL_HOST"
    }

    private lateinit var prefs: PrefsManager
    private lateinit var bookmarkManager: BookmarkManager
    private lateinit var webView: WebView
    private lateinit var topBar: LinearLayout
    private lateinit var zoomOverlay: LinearLayout
    private lateinit var tvZoomBadge: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var inPageSearchBar: LinearLayout
    private lateinit var etInPageQuery: EditText

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pageLoadToken = 0
    private var progressTimeout: Runnable? = null

    @Volatile private var chmHandle: Long = -1L
    private var openRequestToken: Int = 0
    private var currentPfd: ParcelFileDescriptor? = null
    private var currentFilePath: String = ""
    private var currentBookTitle: String = "CHM Reader"
    private var defaultTopicPath: String = ""
    private var currentPagePath: String = ""
    private var pendingScrollY: Int = -1
    private var tocList: List<TocEntry> = emptyList()

    private lateinit var scaleDetector: ScaleGestureDetector
    private var isPinching = false
    private var pinchAccumulatedZoom: Float = 110f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsManager(this)
        bookmarkManager = BookmarkManager(this)

        buildUi()
        applyPreferences()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        saveCurrentReadingPosition()
    }

    override fun onDestroy() {
        openRequestToken++
        progressTimeout?.let { mainHandler.removeCallbacks(it) }
        progressTimeout = null
        saveCurrentReadingPosition()
        closeCurrentChm()
        ioExecutor.shutdownNow()
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top Toolbar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#E5E7EB"))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            elevation = dp(3).toFloat()
        }

        fun iconBtn(resId: Int, desc: String, onClick: () -> Unit): ImageButton {
            return ImageButton(this).apply {
                setImageResource(resId)
                contentDescription = desc
                setBackgroundColor(Color.TRANSPARENT)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setOnClickListener { onClick() }
            }
        }

        topBar.addView(iconBtn(R.drawable.ic_chm_book, "File Browser") {
            startActivity(Intent(this, FileBrowserActivity::class.java))
        })
        topBar.addView(iconBtn(R.drawable.ic_home, "Home") {
            if (defaultTopicPath.isNotBlank()) loadChmPage(defaultTopicPath)
        })
        topBar.addView(iconBtn(R.drawable.ic_toc, "Table of Contents") {
            showTocDialog()
        })
        topBar.addView(iconBtn(R.drawable.ic_next, "Next Page") {
            navigateTocStep(1)
        })
        topBar.addView(iconBtn(R.drawable.ic_search, "Search") {
            showSearchDialog()
        })
        topBar.addView(iconBtn(R.drawable.ic_settings, "Settings") {
            SettingsDialog.show(this, prefs) {
                applyPreferences()
                if (currentPagePath.isNotBlank()) {
                    loadChmPage(currentPagePath, webView.scrollY)
                }
            }
        })
        val btnMore = iconBtn(R.drawable.ic_more, "More") { }
        btnMore.setOnClickListener { showOverflowMenu(btnMore) }
        topBar.addView(btnMore)

        mainCol.addView(topBar)

        // In-page search bar
        inPageSearchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        etInPageQuery = EditText(this).apply {
            hint = "Find in page..."
            textSize = 14f
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val q = s?.toString().orEmpty()
                    if (q.isNotEmpty()) webView.findAllAsync(q) else webView.clearMatches()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        val btnPrevMatch = Button(this).apply {
            text = "▲"
            minWidth = dp(40)
            setOnClickListener { webView.findNext(false) }
        }
        val btnNextMatch = Button(this).apply {
            text = "▼"
            minWidth = dp(40)
            setOnClickListener { webView.findNext(true) }
        }
        val btnCloseFind = Button(this).apply {
            text = "✕"
            minWidth = dp(40)
            setOnClickListener {
                webView.clearMatches()
                inPageSearchBar.visibility = View.GONE
            }
        }
        inPageSearchBar.addView(etInPageQuery)
        inPageSearchBar.addView(btnPrevMatch)
        inPageSearchBar.addView(btnNextMatch)
        inPageSearchBar.addView(btnCloseFind)
        mainCol.addView(inPageSearchBar)

        // Loading indicator
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3))
            visibility = View.GONE
        }
        mainCol.addView(progressBar)

        // WebView
        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.apply {
                javaScriptEnabled = !prefs.disableJavascript
                domStorageEnabled = true
                databaseEnabled = true
                // CHM content is served through the virtual HTTPS origin; do not
                // expose arbitrary local files to scripts embedded in a book.
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                builtInZoomControls = false
                displayZoomControls = false
                setSupportZoom(false)
                loadWithOverviewMode = prefs.useDesktopView
                useWideViewPort = prefs.useDesktopView
                layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                defaultTextEncodingName = "UTF-8"
                textZoom = prefs.textZoom
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (uri.host != VIRTUAL_HOST) return null
                    // Keep percent escapes intact here. The Rust path resolver
                    // performs exactly one percent-decoding pass.
                    val path = uri.encodedPath ?: "/"
                    return serveFromRust(path)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    if (uri.host == VIRTUAL_HOST) {
                        currentPagePath = uri.path ?: currentPagePath
                        return false
                    }
                    if (uri.scheme == "http" || uri.scheme == "https") {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url?.startsWith(VIRTUAL_BASE) == true) showPageLoading()
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (url?.startsWith(VIRTUAL_BASE) == true) finishPageLoading()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && url.startsWith(VIRTUAL_BASE)) {
                        finishPageLoading()
                        val u = Uri.parse(url)
                        u.path?.let { currentPagePath = it }
                    }
                    if (pendingScrollY >= 0) {
                        val targetY = pendingScrollY
                        pendingScrollY = -1
                        view?.postDelayed({ view.scrollTo(0, targetY) }, 120L)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) finishPageLoading()
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) finishPageLoading()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (isFinishing || isDestroyed) {
                        result?.cancel()
                        return true
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (isFinishing || isDestroyed) {
                        result?.cancel()
                        return true
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    if (isFinishing || isDestroyed) {
                        result?.cancel()
                        return true
                    }
                    val input = EditText(this@MainActivity).apply {
                        setText(defaultValue.orEmpty())
                        setSelection(text.length)
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setView(input)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            result?.confirm(input.text?.toString().orEmpty())
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    android.util.Log.d(
                        "ChmReader-JS",
                        "${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                    )
                    return true
                }
            }
        }

        // 2-Finger Pinch-to-Zoom with live Text Reflow
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isPinching = true
                pinchAccumulatedZoom = prefs.textZoom.toFloat()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                pinchAccumulatedZoom = (pinchAccumulatedZoom * factor).coerceIn(50f, 350f)
                val newZoom = pinchAccumulatedZoom.toInt()
                if (kotlin.math.abs(newZoom - webView.settings.textZoom) >= 3) {
                    applyZoomLevel(newZoom)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                prefs.textZoom = webView.settings.textZoom
            }
        })

        webView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount >= 2 || isPinching) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    isPinching = false
                }
                true
            } else {
                false
            }
        }

        mainCol.addView(webView)
        root.addView(mainCol)

        // Floating Zoom Controls
        zoomOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC1E293B"))
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                setMargins(dp(12), dp(12), dp(12), dp(16))
            }
        }
        val btnZoomOut = Button(this).apply {
            text = "−"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 18f
            minWidth = dp(42)
            setOnClickListener { stepZoom(-15) }
        }
        val btnZoomIn = Button(this).apply {
            text = "+"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 18f
            minWidth = dp(42)
            setOnClickListener { stepZoom(15) }
        }
        zoomOverlay.addView(btnZoomOut)
        zoomOverlay.addView(btnZoomIn)
        root.addView(zoomOverlay)

        // Center Zoom % Badge
        tvZoomBadge = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC0F172A"))
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        root.addView(tvZoomBadge)

        setContentView(root)
    }

    private fun applyZoomLevel(newZoom: Int) {
        val clamped = newZoom.coerceIn(50, 350)
        webView.settings.textZoom = clamped
        prefs.textZoom = clamped
        tvZoomBadge.text = "$clamped%"
        tvZoomBadge.visibility = View.VISIBLE
        tvZoomBadge.removeCallbacks(hideBadgeRunnable)
        tvZoomBadge.postDelayed(hideBadgeRunnable, 900L)
    }

    private val hideBadgeRunnable = Runnable {
        tvZoomBadge.visibility = View.GONE
    }

    private fun stepZoom(delta: Int) {
        applyZoomLevel(webView.settings.textZoom + delta)
    }

    private fun applyPreferences() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (prefs.fullScreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }

        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        zoomOverlay.visibility = if (prefs.hideZoomButtons) View.GONE else View.VISIBLE

        webView.settings.apply {
            javaScriptEnabled = !prefs.disableJavascript
            useWideViewPort = prefs.useDesktopView
            loadWithOverviewMode = prefs.useDesktopView
            textZoom = prefs.textZoom
        }

        if (prefs.lowLightMode) {
            topBar.setBackgroundColor(Color.parseColor("#1E293B"))
            webView.setBackgroundColor(Color.parseColor("#121212"))
        } else {
            topBar.setBackgroundColor(Color.parseColor("#E5E7EB"))
            webView.setBackgroundColor(Color.WHITE)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val directPath = intent.getStringExtra(EXTRA_FILE_PATH)
        if (!directPath.isNullOrBlank()) {
            openChmFile(directPath, File(directPath).name, null)
            return
        }

        val uri = intent.data ?: return
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            openChmFile(uri.path!!, File(uri.path!!).name, null)
            return
        }

        if (uri.scheme == "content") {
            showPageLoading()
            try {
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd == null) {
                    finishPageLoading()
                    Toast.makeText(this, "Không mở được file CHM từ URI", Toast.LENGTH_LONG).show()
                    return
                }
                val displayName = getUriDisplayName(uri)
                val fdPath = "/proc/self/fd/${pfd.fd}"
                openChmFile(fdPath, displayName, pfd, persistKey = uri.toString())
            } catch (e: Exception) {
                finishPageLoading()
                Toast.makeText(this, "Lỗi mở URI: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun getUriDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document.chm"
    }

    private fun openChmFile(
        nativePath: String,
        displayName: String,
        pfd: ParcelFileDescriptor?,
        persistKey: String = nativePath
    ) {
        // This method is called on the UI thread. Invalidate older pending opens
        // before starting another native open operation.
        openRequestToken++
        val requestToken = openRequestToken
        showPageLoading()
        webView.stopLoading()

        val oldHandle = chmHandle
        chmHandle = -1L
        val oldPfd = currentPfd
        currentPfd = null

        ioExecutor.execute {
            if (oldHandle > 0L) {
                try { ChmNative.nativeClose(oldHandle) } catch (_: Throwable) {}
            }
            try { oldPfd?.close() } catch (_: Exception) {}

            var newHandle = -1L
            try {
                newHandle = ChmNative.nativeOpen(nativePath)
                if (newHandle <= 0L) {
                    try { pfd?.close() } catch (_: Exception) {}
                    runOnUiThread {
                        if (requestToken == openRequestToken && !isFinishing && !isDestroyed) {
                            finishPageLoading()
                            Toast.makeText(
                                this,
                                "Không đọc được file CHM: $displayName",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return@execute
                }

                val infoJson = JSONObject(ChmNative.nativeGetInfoJson(newHandle))
                val title = infoJson.optString("title", displayName).ifBlank { displayName }
                val defTopic = infoJson.optString("defaultTopic", "")

                val tocArr = JSONArray(ChmNative.nativeGetTocJson(newHandle))
                val parsedToc = mutableListOf<TocEntry>()
                for (i in 0 until tocArr.length()) {
                    val o = tocArr.getJSONObject(i)
                    parsedToc.add(
                        TocEntry(
                            title = o.optString("title", ""),
                            path = o.optString("path", ""),
                            level = o.optInt("level", 0)
                        )
                    )
                }

                val lastPos = prefs.getLastPosition(persistKey)
                val startPage = lastPos?.first?.takeIf { it.isNotBlank() } ?: defTopic
                val startScroll = lastPos?.second ?: 0

                runOnUiThread {
                    if (requestToken != openRequestToken || isFinishing || isDestroyed) {
                        try { ChmNative.nativeClose(newHandle) } catch (_: Throwable) {}
                        try { pfd?.close() } catch (_: Exception) {}
                        return@runOnUiThread
                    }

                    chmHandle = newHandle
                    currentPfd = pfd
                    currentFilePath = persistKey
                    currentBookTitle = title
                    defaultTopicPath = defTopic
                    currentPagePath = ""
                    tocList = parsedToc
                    this.title = title

                    if (startPage.isNotBlank()) {
                        loadChmPage(startPage, startScroll)
                    } else {
                        finishPageLoading()
                        Toast.makeText(
                            this,
                            "CHM không có trang HTML/MHT nào",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Throwable) {
                if (newHandle > 0L) {
                    try { ChmNative.nativeClose(newHandle) } catch (_: Throwable) {}
                }
                try { pfd?.close() } catch (_: Exception) {}
                runOnUiThread {
                    if (requestToken == openRequestToken && !isFinishing && !isDestroyed) {
                        finishPageLoading()
                        Toast.makeText(this, "Lỗi đọc CHM: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun closeCurrentChm() {
        val oldHandle = chmHandle
        chmHandle = -1L
        if (oldHandle > 0L) {
            try { ChmNative.nativeClose(oldHandle) } catch (_: Throwable) {}
        }
        try {
            currentPfd?.close()
        } catch (_: Exception) {
        }
        currentPfd = null
    }

    private fun loadChmPage(path: String, scrollY: Int = 0) {
        val raw = path.trim().replace('\\', '/')
        val cleanPath = raw.substringBefore('#').substringBefore('?')
        val norm = if (cleanPath.startsWith("/")) cleanPath else "/$cleanPath"
        val fragment = raw.substringAfter('#', "").takeIf { raw.contains('#') }
        currentPagePath = norm
        pendingScrollY = scrollY
        showPageLoading()
        try {
            // Encode the path as a path component (preserving '/') and keep an
            // optional anchor separate so it is not mistaken for a CHM filename.
            val target = VIRTUAL_BASE + Uri.encode(norm, "/") +
                (fragment?.let { "#${Uri.encode(it)}" } ?: "")
            webView.loadUrl(target)
        } catch (e: Exception) {
            finishPageLoading()
            Toast.makeText(this, "Không tải được trang CHM: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showPageLoading() {
        if (!::progressBar.isInitialized) return
        pageLoadToken++
        val token = pageLoadToken
        progressBar.visibility = View.VISIBLE
        progressTimeout?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            if (token == pageLoadToken) {
                progressBar.visibility = View.GONE
                progressTimeout = null
            }
        }
        progressTimeout = timeout
        // A broken script or a never-ending sub-resource must not leave the
        // reader showing an endless loading indicator.
        mainHandler.postDelayed(timeout, 20_000L)
    }

    private fun finishPageLoading() {
        if (!::progressBar.isInitialized) return
        pageLoadToken++
        progressTimeout?.let { mainHandler.removeCallbacks(it) }
        progressTimeout = null
        progressBar.visibility = View.GONE
    }

    private fun saveCurrentReadingPosition() {
        if (::webView.isInitialized && currentFilePath.isNotBlank() && currentPagePath.isNotBlank()) {
            prefs.saveRecentFile(
                path = currentFilePath,
                name = currentBookTitle.ifBlank { File(currentFilePath).name },
                lastPage = currentPagePath,
                lastScrollY = webView.scrollY
            )
        }
    }

    private fun serveFromRust(path: String): WebResourceResponse {
        val corsHeaders = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, OPTIONS",
            "Access-Control-Allow-Headers" to "Content-Type",
            "Cache-Control" to "no-store"
        )
        val handle = chmHandle
        if (handle <= 0L) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                404,
                "Not Found",
                corsHeaders,
                ByteArrayInputStream(ByteArray(0))
            )
        }

        val lower = path.lowercase(Locale.ROOT)
        val isMhtml = lower.endsWith(".mht") || lower.endsWith(".mhtml")
        val isHtml = lower.endsWith(".htm") || lower.endsWith(".html") || lower.endsWith(".xhtml")
        val isTextAsset = lower.endsWith(".js") || lower.endsWith(".mjs") ||
            lower.endsWith(".css") || lower.endsWith(".svg") || lower.endsWith(".xml") ||
            lower.endsWith(".json") || lower.endsWith(".txt") || lower.endsWith(".map")

        if (isMhtml) {
            val rawMhtml = ChmNative.nativeReadFile(handle, path)
                ?: return WebResourceResponse(
                    "text/html", "UTF-8", 404, "Not Found", corsHeaders,
                    ByteArrayInputStream("<h3>MHT page not found: ${path}</h3>".toByteArray(Charsets.UTF_8))
                )
            val fallbackCharset = try {
                ChmNative.nativeGetCharsetName(handle)
            } catch (_: Exception) {
                "windows-1258"
            }
            // `path` is already URI-encoded by shouldInterceptRequest.
            // Encoding it a second time would turn %20 into %2520 and break
            // Content-Location matching for MHT resources with spaces.
            val pageUrl = "$VIRTUAL_BASE$path"
            val html = MhtmlConverter.toHtml(rawMhtml, fallbackCharset, pageUrl)
            val injected = injectReflowAndThemeCss(html)
            return WebResourceResponse(
                "text/html",
                "UTF-8",
                200,
                "OK",
                corsHeaders,
                ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8))
            )
        }

        if (isHtml) {
            val rawHtml = ChmNative.nativeReadHtmlUtf8(handle, path)
            if (rawHtml == null) {
                return WebResourceResponse(
                    "text/html",
                    "UTF-8",
                    404,
                    "Not Found",
                    corsHeaders,
                    ByteArrayInputStream("<h3>Page not found: ${path}</h3>".toByteArray(Charsets.UTF_8))
                )
            }
            val injected = injectReflowAndThemeCss(rawHtml)
            return WebResourceResponse(
                "text/html",
                "UTF-8",
                200,
                "OK",
                corsHeaders,
                ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8))
            )
        }

        val bytes = ChmNative.nativeReadFile(handle, path)
            ?: return WebResourceResponse(
                "application/octet-stream", null, 404, "Not Found", corsHeaders,
                ByteArrayInputStream(ByteArray(0))
            )

        // The archive's text resources use the CHM's declared code page. The
        // old path served raw legacy bytes while labelling them UTF-8, which
        // causes script/CSS parse errors and can prevent embedded behavior.
        val responseBytes = if (isTextAsset) {
            ChmNative.nativeReadHtmlUtf8(handle, path)?.toByteArray(Charsets.UTF_8) ?: bytes
        } else {
            bytes
        }
        val mime = guessMimeType(lower)
        val encoding = if (isTextAsset) "UTF-8" else null
        return WebResourceResponse(mime, encoding, 200, "OK", corsHeaders, ByteArrayInputStream(responseBytes))
    }

    private fun injectReflowAndThemeCss(html: String): String {
        val sb = StringBuilder()
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">")
        sb.append("<style id=\"rust-chm-style\">")
        if (!prefs.useDesktopView) {
            sb.append(
                """
                html, body {
                    max-width: 100vw !important;
                    overflow-x: hidden !important;
                    word-wrap: break-word !important;
                    overflow-wrap: break-word !important;
                    box-sizing: border-box !important;
                    padding: 6px 10px !important;
                    margin: 0 !important;
                    line-height: 1.55 !important;
                    -webkit-text-size-adjust: 100% !important;
                }
                img, svg, video, iframe {
                    max-width: 100% !important;
                    height: auto !important;
                }
                pre, code {
                    white-space: pre-wrap !important;
                    word-break: break-word !important;
                    max-width: 100% !important;
                }
                """.trimIndent()
            )
        }
        if (prefs.useFixedTableLayout && !prefs.useDesktopView) {
            sb.append(
                """
                table {
                    display: block !important;
                    width: 100% !important;
                    max-width: 100% !important;
                    overflow-x: auto !important;
                    border-collapse: collapse !important;
                }
                td, th {
                    font-size: inherit !important;
                    word-wrap: break-word !important;
                    overflow-wrap: break-word !important;
                }
                """.trimIndent()
            )
        }
        if (prefs.lowLightMode) {
            sb.append(
                """
                html, body, div, p, span, td, th, li, blockquote {
                    background-color: #121212 !important;
                    color: #E2E8F0 !important;
                }
                a { color: #38BDF8 !important; }
                h1, h2, h3, h4, h5, h6 { color: #F8FAFC !important; }
                pre, code { background-color: #1E293B !important; color: #E2E8F0 !important; }
                """.trimIndent()
            )
        }
        sb.append("</style>")

        val headRegex = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE)
        val match = headRegex.find(html)
        return if (match != null) {
            val insertPos = match.range.last + 1
            html.substring(0, insertPos) + sb.toString() + html.substring(insertPos)
        } else {
            sb.toString() + html
        }
    }

    private fun guessMimeType(lowerPath: String): String {
        return when {
            lowerPath.endsWith(".css") -> "text/css"
            lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") -> "text/javascript"
            lowerPath.endsWith(".json") -> "application/json"
            lowerPath.endsWith(".xml") -> "application/xml"
            lowerPath.endsWith(".txt") -> "text/plain"
            lowerPath.endsWith(".png") -> "image/png"
            lowerPath.endsWith(".jpg") || lowerPath.endsWith(".jpeg") -> "image/jpeg"
            lowerPath.endsWith(".gif") -> "image/gif"
            lowerPath.endsWith(".svg") -> "image/svg+xml"
            lowerPath.endsWith(".webp") -> "image/webp"
            lowerPath.endsWith(".bmp") -> "image/bmp"
            lowerPath.endsWith(".ico") -> "image/x-icon"
            lowerPath.endsWith(".woff2") -> "font/woff2"
            lowerPath.endsWith(".woff") -> "font/woff"
            lowerPath.endsWith(".ttf") -> "font/ttf"
            lowerPath.endsWith(".otf") -> "font/otf"
            lowerPath.endsWith(".mp3") -> "audio/mpeg"
            lowerPath.endsWith(".ogg") -> "audio/ogg"
            lowerPath.endsWith(".wav") -> "audio/wav"
            lowerPath.endsWith(".mp4") -> "video/mp4"
            lowerPath.endsWith(".webm") -> "video/webm"
            lowerPath.endsWith(".pdf") -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun showOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Add Bookmark")
        popup.menu.add(0, 2, 1, "Bookmarks")
        popup.menu.add(0, 3, 2, "Forward").isEnabled = webView.canGoForward()
        popup.menu.add(0, 4, 3, "Back").isEnabled = webView.canGoBack()
        popup.menu.add(0, 5, 4, "Zoom Out")
        popup.menu.add(0, 6, 5, "Zoom In")
        popup.menu.add(0, 7, 6, "Previous TOC Page")
        popup.menu.add(0, 8, 7, "Open Another CHM")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> addCurrentBookmark()
                2 -> showBookmarksDialog()
                3 -> if (webView.canGoForward()) webView.goForward()
                4 -> if (webView.canGoBack()) webView.goBack()
                5 -> stepZoom(-15)
                6 -> stepZoom(15)
                7 -> navigateTocStep(-1)
                8 -> startActivity(Intent(this, FileBrowserActivity::class.java))
            }
            true
        }
        popup.show()
    }

    private fun addCurrentBookmark() {
        if (currentFilePath.isBlank() || currentPagePath.isBlank()) {
            Toast.makeText(this, "No CHM page open", Toast.LENGTH_SHORT).show()
            return
        }
        val defaultTitle = webView.title?.takeIf { it.isNotBlank() }
            ?: tocList.firstOrNull {
                normalizeBookPath(it.path).equals(normalizeBookPath(currentPagePath), true)
            }?.title
            ?: currentPagePath.substringAfterLast('/')

        val input = EditText(this).apply {
            setText(defaultTitle)
            setSelection(defaultTitle.length)
        }

        AlertDialog.Builder(this)
            .setTitle("Add Bookmark")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val title = input.text.toString().trim().ifBlank { defaultTitle }
                bookmarkManager.addBookmark(currentFilePath, title, currentPagePath, webView.scrollY)
                Toast.makeText(this, "Bookmark saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBookmarksDialog() {
        if (currentFilePath.isBlank()) return
        val bookmarks = bookmarkManager.getBookmarks(currentFilePath).toMutableList()
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, "No bookmarks yet. Tap 'Add Bookmark' first.", Toast.LENGTH_SHORT).show()
            return
        }

        lateinit var dialog: AlertDialog

        val listView = ListView(this).apply {
            dividerHeight = 1
        }

        val adapter = object : ArrayAdapter<BookmarkItem>(this, 0, bookmarks) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = bookmarks[position]
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(8), dp(10))
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val marqueeTitle = MarqueeTextView(context).apply {
                    text = item.title
                    textSizeSp = 15.5f
                    isBold = true
                    textColor = Color.parseColor("#0F172A")
                    alwaysScroll = true
                    speedDpPerSec = 42f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                val tvSub = TextView(context).apply {
                    text = item.pagePath
                    setTextColor(Color.parseColor("#15803D"))
                    textSize = 12f
                    isSingleLine = true
                }

                textCol.addView(marqueeTitle)
                textCol.addView(tvSub)

                val btnDel = ImageButton(context).apply {
                    setImageResource(R.drawable.ic_delete)
                    setBackgroundColor(Color.TRANSPARENT)
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                    setOnClickListener {
                        bookmarkManager.removeBookmark(currentFilePath, item.id)
                        bookmarks.removeAt(position)
                        notifyDataSetChanged()
                        if (bookmarks.isEmpty()) dialog.dismiss()
                    }
                }

                row.addView(textCol)
                row.addView(btnDel)
                row.setOnClickListener {
                    dialog.dismiss()
                    loadChmPage(item.pagePath, item.scrollY)
                }
                return row
            }
        }

        listView.adapter = adapter

        dialog = AlertDialog.Builder(this)
            .setTitle("Bookmarks (${bookmarks.size})")
            .setView(listView)
            .setPositiveButton("Add Current") { _, _ -> addCurrentBookmark() }
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    private fun showTocDialog() {
        if (tocList.isEmpty()) {
            Toast.makeText(this, "No Table of Contents", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = tocList.map { item ->
            val indent = "    ".repeat(item.level.coerceAtMost(5))
            "$indent${item.title}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(currentBookTitle)
            .setItems(labels) { _, which ->
                val target = tocList[which]
                if (target.path.isNotBlank()) {
                    loadChmPage(target.path)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun navigateTocStep(delta: Int) {
        val validPages = tocList.filter { it.path.isNotBlank() }
        if (validPages.isEmpty()) return
        val idx = validPages.indexOfFirst {
            normalizeBookPath(it.path).equals(normalizeBookPath(currentPagePath), ignoreCase = true)
        }
        val nextIdx = if (idx < 0) 0 else (idx + delta).coerceIn(0, validPages.lastIndex)
        loadChmPage(validPages[nextIdx].path)
    }

    private fun showSearchDialog() {
        if (chmHandle <= 0L) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        val tvHeader = TextView(this).apply {
            text = "Search CHM"
            setTextColor(Color.parseColor("#0284C7"))
            textSize = 18f
            setPadding(0, 0, 0, dp(8))
        }
        container.addView(tvHeader)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val etQuery = EditText(this).apply {
            hint = "Enter keyword..."
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClear = Button(this).apply {
            text = "✕"
            minWidth = dp(40)
            setOnClickListener { etQuery.setText("") }
        }
        val btnGo = Button(this).apply {
            text = "Search"
            isAllCaps = false
        }
        inputRow.addView(etQuery)
        inputRow.addView(btnClear)
        inputRow.addView(btnGo)
        container.addView(inputRow)

        val optRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }
        val cbWholeWord = CheckBox(this).apply { text = "Whole Word" }
        val cbInPage = CheckBox(this).apply { text = "Search in Page" }
        optRow.addView(cbWholeWord)
        optRow.addView(cbInPage)
        container.addView(optRow)

        val results = mutableListOf<SearchResultItem>()
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(340)
            )
        }

        lateinit var dialog: AlertDialog

        val resultAdapter = object : ArrayAdapter<SearchResultItem>(this, 0, results) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val hit = results[position]
                val col = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                }
                val tvTitle = TextView(context).apply {
                    text = hit.title
                    setTextColor(Color.parseColor("#0F172A"))
                    textSize = 15.5f
                }
                val tvPath = TextView(context).apply {
                    text = hit.path.trimStart('/')
                    setTextColor(Color.parseColor("#16A34A"))
                    textSize = 12.5f
                }
                val tvSnip = TextView(context).apply {
                    text = hit.snippet
                    setTextColor(Color.parseColor("#64748B"))
                    textSize = 12f
                    maxLines = 2
                }
                col.addView(tvTitle)
                col.addView(tvPath)
                col.addView(tvSnip)
                return col
            }
        }
        listView.adapter = resultAdapter
        container.addView(listView)

        listView.setOnItemClickListener { _, _, position, _ ->
            val hit = results[position]
            val q = etQuery.text.toString().trim()
            dialog.dismiss()
            loadChmPage(hit.path)
            if (q.isNotEmpty()) {
                webView.postDelayed({ webView.findAllAsync(q) }, 350L)
            }
        }

        btnGo.setOnClickListener {
            val q = etQuery.text.toString().trim()
            if (q.isEmpty()) return@setOnClickListener

            if (cbInPage.isChecked) {
                dialog.dismiss()
                inPageSearchBar.visibility = View.VISIBLE
                etInPageQuery.setText(q)
                webView.findAllAsync(q)
                return@setOnClickListener
            }

            tvHeader.text = "Searching..."
            val whole = cbWholeWord.isChecked
            val h = chmHandle
            val searchRequestHandle = h
            ioExecutor.execute {
                val parsed = mutableListOf<SearchResultItem>()
                var searchError: String? = null
                try {
                    val rawJson = ChmNative.nativeSearchJson(searchRequestHandle, q, whole, 200)
                    val arr = JSONArray(rawJson)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        parsed.add(
                            SearchResultItem(
                                title = o.optString("title", ""),
                                path = o.optString("path", ""),
                                snippet = o.optString("snippet", "")
                            )
                        )
                    }
                } catch (e: Exception) {
                    searchError = e.message ?: "Search failed"
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed || h != chmHandle) return@runOnUiThread
                    results.clear()
                    results.addAll(parsed)
                    resultAdapter.notifyDataSetChanged()
                    tvHeader.text = searchError?.let { "Search error: $it" } ?: "Search: ${parsed.size} found"
                }
            }
        }

        dialog = AlertDialog.Builder(this)
            .setView(container)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun normalizeBookPath(path: String): String {
        val clean = path.trim().replace('\\', '/').substringBefore('#').substringBefore('?')
        return if (clean.startsWith('/')) clean else "/$clean"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
