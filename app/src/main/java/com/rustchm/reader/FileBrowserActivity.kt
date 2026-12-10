package com.rustchm.reader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Locale

class FileBrowserActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager
    private lateinit var tvPath: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var permBanner: LinearLayout

    private var currentDir: File = Environment.getExternalStorageDirectory()
    private val items = mutableListOf<BrowserEntry>()
    private lateinit var adapter: BrowserAdapter

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val intent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsManager(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F6F8"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val tvTitle = TextView(this).apply {
            text = "Rust CHM Reader"
            setTextColor(Color.WHITE)
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnPicker = Button(this).apply {
            text = "System Picker"
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                openDocLauncher.launch(arrayOf("*/*"))
            }
        }
        topBar.addView(tvTitle)
        topBar.addView(btnPicker)
        root.addView(topBar)

        permBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#FEF3C7"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        val tvPerm = TextView(this).apply {
            text = "Grant storage access to browse .chm files directly"
            setTextColor(Color.parseColor("#92400E"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPerm = Button(this).apply {
            text = "Grant"
            isAllCaps = false
            setOnClickListener { requestStoragePermission() }
        }
        permBanner.addView(tvPerm)
        permBanner.addView(btnPerm)
        root.addView(permBanner)

        val pathBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val btnUp = Button(this).apply {
            text = "⬆ Up"
            isAllCaps = false
            textSize = 13f
            setOnClickListener {
                val parent = currentDir.parentFile
                if (parent != null && parent.canRead()) {
                    loadDirectory(parent)
                }
            }
        }
        tvPath = TextView(this).apply {
            setTextColor(Color.parseColor("#334155"))
            textSize = 13f
            setPadding(dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        pathBar.addView(btnUp)
        pathBar.addView(tvPath)
        root.addView(pathBar)

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@FileBrowserActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        adapter = BrowserAdapter(items) { entry ->
            when (entry) {
                is BrowserEntry.Header -> Unit
                is BrowserEntry.DirEntry -> loadDirectory(entry.file)
                is BrowserEntry.ChmFileEntry -> openChmPath(entry.path)
            }
        }
        recyclerView.adapter = adapter
        root.addView(recyclerView)

        emptyView = TextView(this).apply {
            text = "No .chm files in this folder.\nTap 'System Picker' or navigate folders."
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            textSize = 14f
            setPadding(dp(20), dp(30), dp(20), dp(30))
            visibility = View.GONE
        }
        root.addView(emptyView)

        setContentView(root)

        val saved = prefs.lastDir
        if (saved.isNotBlank() && File(saved).isDirectory) {
            currentDir = File(saved)
        }
    }

    override fun onResume() {
        super.onResume()
        val hasPerm = hasStoragePermission()
        permBanner.visibility = if (hasPerm) View.GONE else View.VISIBLE
        loadDirectory(currentDir)
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                1001
            )
        }
    }

    private fun loadDirectory(dir: File) {
        currentDir = dir
        prefs.lastDir = dir.absolutePath
        tvPath.text = dir.absolutePath

        items.clear()

        val recents = prefs.getRecentFiles().filter { File(it.path).exists() }.take(5)
        if (recents.isNotEmpty()) {
            items.add(BrowserEntry.Header("Recent CHM Files"))
            for (r in recents) {
                val f = File(r.path)
                items.add(
                    BrowserEntry.ChmFileEntry(
                        name = r.name,
                        path = r.path,
                        subtitle = "${formatSize(f.length())} • ${f.parent ?: ""}"
                    )
                )
            }
        }

        items.add(BrowserEntry.Header("Folder Contents"))

        val listed = dir.listFiles()?.toList().orEmpty()
        val dirs = listed
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        val chms = listed
            .filter { it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".chm") }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

        for (d in dirs) {
            items.add(BrowserEntry.DirEntry(d))
        }
        for (c in chms) {
            items.add(
                BrowserEntry.ChmFileEntry(
                    name = c.name,
                    path = c.absolutePath,
                    subtitle = formatSize(c.length())
                )
            )
        }

        adapter.notifyDataSetChanged()
        emptyView.visibility = if (dirs.isEmpty() && chms.isEmpty() && recents.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openChmPath(path: String) {
        val f = File(path)
        if (!f.exists()) {
            Toast.makeText(this, "File not found: $path", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_FILE_PATH, path)
        }
        startActivity(intent)
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    sealed class BrowserEntry {
        data class Header(val title: String) : BrowserEntry()
        data class DirEntry(val file: File) : BrowserEntry()
        data class ChmFileEntry(val name: String, val path: String, val subtitle: String) : BrowserEntry()
    }

    inner class BrowserAdapter(
        private val data: List<BrowserEntry>,
        private val onClick: (BrowserEntry) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int = when (data[position]) {
            is BrowserEntry.Header -> 0
            else -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    setPadding(dp(14), dp(10), dp(14), dp(6))
                    setTextColor(Color.parseColor("#0284C7"))
                    textSize = 13f
                    setBackgroundColor(Color.parseColor("#EEF2F6"))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                object : RecyclerView.ViewHolder(tv) {}
            } else {
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    setBackgroundColor(Color.WHITE)
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 1 }
                }
                val icon = ImageView(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                        marginEnd = dp(12)
                    }
                    tag = "icon"
                }
                val col = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvName = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#0F172A"))
                    textSize = 15f
                    tag = "name"
                }
                val tvSub = TextView(parent.context).apply {
                    setTextColor(Color.parseColor("#64748B"))
                    textSize = 12f
                    tag = "sub"
                }
                col.addView(tvName)
                col.addView(tvSub)
                row.addView(icon)
                row.addView(col)
                object : RecyclerView.ViewHolder(row) {}
            }
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = data[position]) {
                is BrowserEntry.Header -> {
                    (holder.itemView as TextView).text = item.title
                }
                is BrowserEntry.DirEntry -> {
                    val icon = holder.itemView.findViewWithTag<ImageView>("icon")
                    val tvName = holder.itemView.findViewWithTag<TextView>("name")
                    val tvSub = holder.itemView.findViewWithTag<TextView>("sub")
                    icon.setImageResource(R.drawable.ic_folder)
                    tvName.text = item.file.name
                    tvSub.text = "Folder"
                    holder.itemView.setOnClickListener { onClick(item) }
                }
                is BrowserEntry.ChmFileEntry -> {
                    val icon = holder.itemView.findViewWithTag<ImageView>("icon")
                    val tvName = holder.itemView.findViewWithTag<TextView>("name")
                    val tvSub = holder.itemView.findViewWithTag<TextView>("sub")
                    icon.setImageResource(R.drawable.ic_chm_book)
                    tvName.text = item.name
                    tvSub.text = item.subtitle
                    holder.itemView.setOnClickListener { onClick(item) }
                }
            }
        }
    }
}
