package it.fm1rm

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.Executors

/**
 * One screen: the emulated device's panel, full screen in landscape, a menu button and a status
 * line. The machine runs while the app is in front; it stops (and its flash is saved) when the
 * app goes to the background, and boots again from the save when it comes back.
 */
class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var panel: PanelView
    private lateinit var status: TextView
    private val main = Handler(Looper.getMainLooper())
    /** boots, stops and file work, in order, off the UI thread */
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var running: Store.Firmware? = null

    private val tick = object : Runnable {
        override fun run() {
            status.text = "${running?.name ?: ""}   ${Native.status()}"
            worker.execute { persist() }
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        store.registerBundled()
        volumeControlStream = AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(0x18, 0x19, 0x1b)) }
        panel = PanelView(this)
        root.addView(panel, FrameLayout.LayoutParams(-1, -1))

        val menu = TextView(this).apply {
            text = "☰"
            setTextColor(Color.rgb(0xc9, 0xc6, 0xbd))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(10f)
                setColor(Color.argb(0x90, 0x2b, 0x2c, 0x2f))
            }
            setOnClickListener { showMenu(it) }
        }
        root.addView(menu, FrameLayout.LayoutParams(dp(48f).toInt(), dp(48f).toInt(), Gravity.TOP or Gravity.START).apply {
            setMargins(dp(8f).toInt(), dp(8f).toInt(), 0, 0)
        })

        status = TextView(this).apply {
            setTextColor(Color.argb(0xb0, 0xc9, 0xc6, 0xbd))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8f).toInt(), dp(2f).toInt(), dp(8f).toInt(), dp(2f).toInt())
            visibility = if (store.showStatus) View.VISIBLE else View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        setContentView(root)
        Native.setTheme(store.theme)
        hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        val fw = store.current ?: worker.submit<Store.Firmware> { store.stock() }.get()
        start(fw)
        main.post(tick)
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        worker.execute { stopMachine() }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    // ---------------------------------------------------------------- the machine

    /** Stop what runs (saving it) and boot [fw] with its save. */
    private fun start(fw: Store.Firmware) {
        worker.execute {
            stopMachine()
            val why = try {
                Native.boot(store.bytes(fw), store.save(fw), 240, 0, true)
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            if (why == null) {
                running = fw
                store.current = fw
            }
            main.post {
                panel.resetPanel()
                if (why != null) toast("${fw.name}: $why")
            }
        }
    }

    /** (worker) stop the machine and keep its flash */
    private fun stopMachine() {
        val fw = running ?: return
        val records = Native.stop()
        running = null
        if (records != null) store.writeSave(fw, records)
    }

    /** (worker) the flash, when the firmware changed it */
    private fun persist() {
        val fw = running ?: return
        Native.takeSave()?.let { store.writeSave(fw, it) }
    }

    // ---------------------------------------------------------------- the menu

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        m.add(0, 7, 0, "Libreria firmware (FM-1 e SMK-37)…")
        m.add(0, 1, 0, "Firmware M-VAVE V15 (incluso)")
        m.add(0, 2, 1, "Apri firmware da file (.fwsc)…")
        m.add(0, 3, 2, "Riavvia firmware")
        if (Native.board() == 0) {
            val sub = m.addSubMenu(0, 4, 3, "Colore pannello")
            for (i in 0 until Native.themeCount()) {
                sub.add(1, 100 + i, i, Native.themeName(i)).isChecked = i == store.theme
            }
            sub.setGroupCheckable(1, true, true)
        }
        m.add(0, 5, 4, if (store.showStatus) "Nascondi stato" else "Mostra stato")
        m.add(0, 6, 5, "Informazioni e licenze")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> worker.execute { val fw = store.stock(); main.post { start(fw) } }
                2 -> openFile()
                3 -> running?.let { start(it) }
                5 -> {
                    store.showStatus = !store.showStatus
                    status.visibility = if (store.showStatus) View.VISIBLE else View.GONE
                }
                6 -> about()
                7 -> startActivity(Intent(this, LibraryActivity::class.java))
                in 100 until 100 + Native.themeCount() -> {
                    store.theme = item.itemId - 100
                    Native.setTheme(store.theme)
                }
            }
            true
        }
        pm.setOnDismissListener { hideSystemBars() }
        pm.show()
    }

    private fun openFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_OPEN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK || uri == null) return
        worker.execute {
            try {
                val name = displayName(uri)
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                require(bytes.size in 1024..(16 shl 20)) { "non sembra un pacchetto firmware" }
                val fw = store.add(bytes, name.removeSuffix(".fwsc"))
                main.post { start(fw) }
            } catch (e: Exception) {
                main.post { toast("Apertura non riuscita: ${e.message}") }
            }
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment ?: "firmware"
    }

    private fun about() {
        val notice = assets.open("licenses/NOTICE.txt").bufferedReader().readText()
        AlertDialog.Builder(this)
            .setTitle("FM1-RM ${packageManager.getPackageInfo(packageName, 0).versionName}")
            .setMessage("${Native.version()}\n\n$notice\nI testi completi delle licenze sono in assets/licenses dell'APK.")
            .setPositiveButton("OK", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_OPEN = 1
    }
}
