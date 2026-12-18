package it.fm1rm

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File

/**
 * A firmware's web editor (SHRUB's, at shrub.audio/editor/) over the panel, connected to the
 * emulated device as a computer would be: through a USB cable (the machine is booted with one,
 * see Native.boot) and Web MIDI, which Android's WebView lacks: assets/webmidi.js, our own,
 * stands in for it and talks to the cable through [Bridge]. The page is the maker's, loaded
 * from its site as a browser would; the app adds the cable and nothing else.
 *
 * [onClose]: the editor closed (the machine can go back to booting without the cable).
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class WebEditor(
    private val activity: Activity,
    private val root: FrameLayout,
    private val url: String,
    private val onClose: () -> Unit,
    private val onShown: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val box = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.rgb(0x11, 0x13, 0x16))
        isClickable = true
    }
    private val state = TextView(activity)
    private val web = WebView(activity)
    private var files: ValueCallback<Array<Uri>>? = null
    var shown = true
        private set

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics).toInt()

    private fun button(text: String, click: () -> Unit) = TextView(activity).apply {
        this.text = text
        setTextColor(Color.rgb(0xe8, 0xea, 0xed))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        setPadding(dp(14f), 0, dp(14f), 0)
        setOnClickListener { click() }
    }

    init {
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(0x1c, 0x1f, 0x24))
        }
        top.addView(button("✕  Chiudi editor") { close() }, LinearLayout.LayoutParams(-2, -1))
        top.addView(button("▼  Suona il synth") { show(false) }, LinearLayout.LayoutParams(-2, -1))
        state.setTextColor(Color.argb(0xb0, 0xe8, 0xea, 0xed))
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        state.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        state.setPadding(dp(8f), 0, dp(14f), 0)
        top.addView(state, LinearLayout.LayoutParams(0, -1, 1f))
        box.addView(top, LinearLayout.LayoutParams(-1, dp(40f)))
        box.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
        }
        web.addJavascriptInterface(Bridge(), "FM1RM")
        val js = activity.assets.open("webmidi.js").bufferedReader().readText()
        val early = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (early) WebViewCompat.addDocumentStartJavaScript(web, js, setOf(origin(url)))
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, u: String?, favicon: android.graphics.Bitmap?) {
                // (an older WebView: as early as it lets us; the page's modules run after its HTML)
                if (!early) view.evaluateJavascript(js, null)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "https" && u.host == Uri.parse(url).host) return false
                // anything else (another site, a mail link): the phone's own apps
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, u)) }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                files?.onReceiveValue(null)
                files = callback
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return runCatching {
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(i, REQ_FILES)
                }.isSuccess.also { if (!it) files = null }
            }
        }
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        web.loadUrl(url)
        tick()
    }

    /** The cable's state in the bar, every half second while the editor is open. */
    private fun tick() {
        if (web.parent == null) return
        val p = Native.usbProduct()
        state.text = if (p != null) "USB collegato: $p" else "USB: il synth si sta avviando…"
        main.postDelayed({ tick() }, 500)
    }

    /** The editor in front ([on]), or the panel with the editor kept open behind. */
    fun show(on: Boolean) {
        shown = on
        box.visibility = if (on) View.VISIBLE else View.GONE
        onShown(on)
    }

    fun close() {
        files?.onReceiveValue(null)
        files = null
        root.removeView(box)
        web.stopLoading()
        web.destroy()
        onClose()
    }

    fun pause() = web.onPause()
    fun resume() = web.onResume()

    /** The file chooser's answer (MainActivity.onActivityResult). */
    fun filesChosen(resultCode: Int, data: Intent?) {
        val uris = if (resultCode == Activity.RESULT_OK && data != null) {
            data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        } else emptyList()
        files?.onReceiveValue(uris.toTypedArray().takeIf { it.isNotEmpty() })
        files = null
    }

    /** The page's side of the cable (assets/webmidi.js), called on the WebView's JS thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun name(): String = Native.usbProduct() ?: ""

        /** Bytes as "240,34,…" (one or more whole messages). */
        @JavascriptInterface
        fun send(csv: String) {
            val b = csv.split(',').mapNotNull { it.trim().toIntOrNull()?.toByte() }.toByteArray()
            if (b.isNotEmpty()) Native.usbSend(b)
        }

        /** What the device sent: messages as "a,b,c" joined by ';', or "". */
        @JavascriptInterface
        fun take(): String {
            val b = Native.usbTake() ?: return ""
            val sb = StringBuilder()
            var i = 0
            while (i + 2 <= b.size) {
                val n = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
                i += 2
                if (sb.isNotEmpty()) sb.append(';')
                for (k in i until minOf(i + n, b.size)) {
                    if (k > i) sb.append(',')
                    sb.append(b[k].toInt() and 0xff)
                }
                i += n
            }
            return sb.toString()
        }

        /** A file the page offers for download, base64: kept in Download/FM1-RM. */
        @JavascriptInterface
        fun save(name: String, base64: String) {
            val msg = try {
                require(name.isNotEmpty()) { base64 }
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                "Salvato in ${keep(name.replace(Regex("[\\\\/:*?\"<>|]"), "_"), bytes)}"
            } catch (e: Exception) {
                "File non salvato: ${e.message}"
            }
            main.post { Toast.makeText(activity, msg, Toast.LENGTH_LONG).show() }
        }
    }

    /** [bytes] as Download/FM1-RM/[name]; returns where. */
    private fun keep(name: String, bytes: ByteArray): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FM1-RM")
            }
            val r = activity.contentResolver
            val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("Download non disponibile")
            r.openOutputStream(uri)!!.use { it.write(bytes) }
            return "Download/FM1-RM/$name"
        }
        val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "FM1-RM").apply { mkdirs() }
        File(dir, name).writeBytes(bytes)
        return File(dir, name).path
    }

    companion object {
        const val REQ_FILES = 3
        const val SHRUB_EDITOR = "https://shrub.audio/editor/"

        private fun origin(u: String): String = Uri.parse(u).let { "${it.scheme}://${it.host}" }
    }
}
