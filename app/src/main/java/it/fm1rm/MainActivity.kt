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
import android.widget.EditText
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
    private lateinit var boardSwitch: TextView
    private lateinit var bar: android.widget.LinearLayout
    private val main = Handler(Looper.getMainLooper())
    /** boots, stops and file work, in order, off the UI thread */
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var running: Store.Firmware? = null
    private val infekt by lazy { InfeKt(this) }
    private lateinit var root: FrameLayout
    /** a web editor open (the machine then runs with a USB cable), and its button when hidden */
    private var editor: WebEditor? = null
    private lateinit var editorPill: TextView
    private lateinit var backup: Backup
    private lateinit var star: TextView

    /** the snapshot being exported (REQ_EXPORT) */
    private var exporting: Store.Snapshot? = null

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
        store.forgetBundled()
        backup = Backup(this, store)
        volumeControlStream = AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(0x18, 0x19, 0x1b)) }
        panel = PanelView(this)
        root.addView(panel, FrameLayout.LayoutParams(-1, -1))

        // the menu and the FM-1 | SMK-37 switch, together in one small bar over the panel
        val bar = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        val menu = TextView(this).apply {
            text = "☰"
            setTextColor(Color.rgb(0xc9, 0xc6, 0xbd))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = pill()
            setOnClickListener { showMenu(it) }
        }
        bar.addView(menu, android.widget.LinearLayout.LayoutParams(dp(44f).toInt(), dp(40f).toInt()))
        // one tap plays the other instrument's last firmware
        boardSwitch = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            minHeight = dp(40f).toInt()
            background = pill()
            setOnClickListener { switchBoard() }
        }
        bar.addView(boardSwitch, android.widget.LinearLayout.LayoutParams(-2, -2))
        // (the switch lives in the menu now: ☰ → Passa a …)
        boardSwitch.visibility = View.GONE
        // back to the web editor, while it is open behind the panel
        editorPill = TextView(this).apply {
            text = "Editor ▲"
            setTextColor(Color.rgb(0xc9, 0xc6, 0xbd))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            minHeight = dp(40f).toInt()
            background = pill()
            visibility = View.GONE
            setOnClickListener { editor?.show(true) }
        }
        bar.addView(editorPill, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6f).toInt() })
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(8f).toInt(), dp(6f).toInt(), 0, 0)
        })
        this.bar = bar
        // ★: keep the firmware that plays (in the backup folder); top right
        star = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = pill()
            visibility = View.GONE
            setOnClickListener { toggleStar() }
        }
        root.addView(star, FrameLayout.LayoutParams(dp(44f).toInt(), dp(40f).toInt(), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(6f).toInt(), dp(8f).toInt(), 0)
        })
        showBoard(store.current?.board ?: 0)

        status = TextView(this).apply {
            setTextColor(Color.argb(0xb0, 0xc9, 0xc6, 0xbd))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8f).toInt(), dp(2f).toInt(), dp(8f).toInt(), dp(2f).toInt())
            visibility = if (store.showStatus) View.VISIBLE else View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        setContentView(root)
        Native.setTheme(store.theme)
        Native.setKeyStyle(store.keyStyle)
        Native.setKnobMode(store.knobMode)
        Native.setModCc(store.modCc)
        hideSystemBars()
        // the backup folder: brought level, or (none linked) a warning
        worker.execute {
            val linked = backup.tree() != null
            if (linked) runCatching { backup.sync() }
            else main.post { if (!isFinishing) BackupUi.warn(this, "I firmware preferiti ★ e i loro suoni non vengono salvati fuori dall'app.") { hideSystemBars() } }
        }
    }

    override fun onStart() {
        super.onStart()
        val fw = store.current ?: worker.submit<Store.Firmware> { store.stock() }.get()
        start(fw)
        editor?.resume()
        main.post(tick)
    }

    override fun onStop() {
        editor?.pause()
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
        // InfeKt without its sounds (a first start): its factory banks and waves first
        if (InfeKt.isInfekt(fw) && store.save(fw) == null && !store.infektTried(fw.key)) {
            store.setInfektTried(fw.key)
            infektFactory(fw, ask = false)
            return
        }
        worker.execute {
            stopMachine()
            // (a firmware not starred stays on the phone only while it plays)
            store.pruneTemporary(fw.key)
            val why = try {
                Native.boot(store.bytes(fw), store.save(fw), 240, 0, true, editor != null)
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            if (why == null) {
                running = fw
                store.current = fw
            }
            main.post {
                panel.resetPanel()
                showBoard(Native.board())
                showStar()
                if (why != null) toast("${fw.name}: $why")
            }
        }
    }

    private fun pill() = GradientDrawable().apply {
        cornerRadius = dp(10f)
        setColor(Color.argb(0x90, 0x2b, 0x2c, 0x2f))
    }

    /**
     * The switch's label, with the instrument that plays in bright; and where the bar goes: the
     * FM-1 leaves the top left corner free, the SMK-37 fills the screen and its free place is
     * the band above the knobs, right of the screen.
     */
    private fun showBoard(board: Int) {
        (bar.layoutParams as FrameLayout.LayoutParams).let { lp ->
            lp.gravity = Gravity.TOP or if (board == 1) Gravity.CENTER_HORIZONTAL else Gravity.START
            lp.leftMargin = if (board == 1) 0 else dp(8f).toInt()
            bar.layoutParams = lp
        }
        bar.translationX = if (board == 1) dp(40f) else 0f
        // (FM-1: a column in the margin left of the panel; SMK-37: a row)
        bar.orientation = if (board == 1) android.widget.LinearLayout.HORIZONTAL else android.widget.LinearLayout.VERTICAL
        (boardSwitch.layoutParams as android.widget.LinearLayout.LayoutParams).let { lp ->
            lp.leftMargin = if (board == 1) dp(6f).toInt() else 0
            lp.topMargin = if (board == 1) 0 else dp(6f).toInt()
            boardSwitch.layoutParams = lp
        }
        val on = Color.rgb(0xf2, 0xee, 0xe4)
        val off = Color.argb(0x80, 0xc9, 0xc6, 0xbd)
        val t = android.text.SpannableString(if (board == 1) "FM-1  ⇄  SMK-37" else "FM-1  ⇄\nSMK-37")
        val span = { c: Int -> android.text.style.ForegroundColorSpan(c) }
        val smk = t.indexOf("SMK")
        t.setSpan(span(if (board == 0) on else off), 0, 4, 0)
        t.setSpan(span(off), 4, smk, 0)
        t.setSpan(span(if (board == 1) on else off), smk, t.length, 0)
        val bold = android.text.style.StyleSpan(android.graphics.Typeface.BOLD)
        if (board == 0) t.setSpan(bold, 0, 4, 0) else t.setSpan(bold, smk, t.length, 0)
        boardSwitch.text = t
    }

    /** Play the other instrument: its last firmware, else M-VAVE's own (downloaded once). */
    private fun switchBoard() {
        val to = 1 - (running?.board ?: store.current?.board ?: 0)
        worker.execute {
            val fw = store.lastFor(to)
            main.post { if (fw != null) start(fw) else smkStock() }
        }
    }

    /**
     * M-VAVE's SMK-37 firmware: from the phone, or downloaded from M-VAVE's server the first
     * time; without a connection, the first SMK-37 firmware the APK carries.
     */
    private fun smkStock() {
        store.forCatalog(Store.SMK_STOCK_CATALOG)?.let { start(it); return }
        val dlg = AlertDialog.Builder(this)
            .setTitle(Store.SMK_STOCK_NAME)
            .setMessage("Lo scarico dal sito di M-VAVE (circa 700 KB), una volta sola…")
            .setCancelable(false)
            .show()
        Thread {
            val fw = try {
                val bytes = Catalog.fetch(Store.SMK_STOCK_URL, 16 shl 20)
                require(Catalog.sha256(bytes) == Store.SMK_STOCK_SHA) { "il file di M-VAVE non è quello atteso" }
                store.add(bytes, Store.SMK_STOCK_NAME, "016", Store.SMK_STOCK_CATALOG, 1)
            } catch (e: Exception) {
                main.post { toast("Firmware M-VAVE SMK-37 non scaricato (${e.message}): riprova, o scegline uno SMK-37 dalla libreria.") }
                null
            }
            main.post {
                dlg.dismiss()
                hideSystemBars()
                if (fw != null) start(fw)
            }
        }.start()
    }

    /** (worker) stop the machine and keep its flash */
    private fun stopMachine() {
        val fw = running ?: return
        val records = Native.stop()
        running = null
        if (records != null) {
            store.writeSave(fw, records)
            runCatching { backup.pushSave(fw) }
        }
    }

    /** ★ for the firmware that plays: lit when kept; none for V15 (always in the app). */
    private fun showStar() {
        val fw = running ?: store.current
        if (fw == null || store.inApp(fw)) {
            star.visibility = View.GONE
            return
        }
        val on = store.isFav(fw)
        star.visibility = View.VISIBLE
        star.text = if (on) "★" else "☆"
        star.setTextColor(if (on) Color.rgb(0xf2, 0xa3, 0x3a) else Color.rgb(0xc9, 0xc6, 0xbd))
    }

    private fun toggleStar() {
        val fw = running ?: store.current ?: return
        worker.execute {
            val linked = backup.tree() != null
            val r = runCatching {
                when {
                    store.isFav(fw) -> { backup.removeFavourite(fw); false }
                    !linked -> null
                    else -> backup.addFavourite(fw)
                }
            }
            main.post {
                r.onFailure { toast("Cartella di backup: ${it.message}") }
                r.onSuccess { on ->
                    when (on) {
                        null -> BackupUi.warn(this, "Per tenere ${fw.name} tra i preferiti ★ serve la cartella di backup.") { hideSystemBars() }
                        true -> toast("★ ${fw.name}: tenuto, nella cartella di backup")
                        false -> toast("☆ ${fw.name}: tolto dai preferiti (resta finché lo usi)")
                    }
                }
                showStar()
            }
        }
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
        val board = running?.board ?: store.current?.board ?: 0
        m.add(0, 71, 0, if (board == 1) "⇄ Passa a FM-1" else "⇄ Passa a SMK-37")
        m.add(0, 7, 0, "Libreria firmware (FM-1 e SMK-37)…")
        m.add(0, 70, 0, if (store.backupTree == null) "⚠ Cartella di backup: collega…" else "Cartella di backup…")
        m.add(0, 1, 0, "Firmware M-VAVE FM-1 V15 (incluso)")
        m.add(0, 8, 0, "Firmware M-VAVE SMK-37 016" +
            if (store.forCatalog(Store.SMK_STOCK_CATALOG) == null) " (scarica da M-VAVE)" else "")
        m.add(0, 2, 1, "Apri firmware da file (.fwsc)…")
        m.add(0, 3, 2, "Riavvia firmware")
        if (Native.board() == 0) {
            val sub = m.addSubMenu(0, 4, 3, "Colore pannello")
            for (i in 0 until Native.themeCount()) {
                sub.add(1, 100 + i, i, Native.themeName(i)).isChecked = i == store.theme
            }
            sub.setGroupCheckable(1, true, true)
            val keys = m.addSubMenu(0, 50, 3, "Tastiera")
            keys.add(2, 51, 0, "Originale FM-1 (tasti a pillola)").isChecked = store.keyStyle == 0
            keys.add(2, 52, 1, "Pianoforte (come l'SMK-37)").isChecked = store.keyStyle == 1
            keys.setGroupCheckable(2, true, true)
            val mod = m.addSubMenu(0, 60, 3, "Mod wheel: CC ${store.modCc}")
            val known = MOD_CCS.indexOfFirst { it.first == store.modCc }
            MOD_CCS.forEachIndexed { i, (cc, what) -> mod.add(4, 61 + i, i, "CC $cc · $what").isChecked = i == known }
            mod.add(4, 69, MOD_CCS.size, if (known < 0) "Altro: CC ${store.modCc}…" else "Altro numero…").isChecked = known < 0
            mod.setGroupCheckable(4, true, true)
        }
        val knobs = m.addSubMenu(0, 55, 3, "Manopole")
        knobs.add(3, 56, 0, "Automatico: centro su/giù, bordo ruotando").isChecked = store.knobMode == 0
        knobs.add(3, 57, 1, "Solo su/giù").isChecked = store.knobMode == 1
        knobs.add(3, 58, 2, "Solo ruotando attorno").isChecked = store.knobMode == 2
        knobs.setGroupCheckable(3, true, true)
        if (InfeKt.isInfekt(running)) {
            val sub = m.addSubMenu(0, 9, 3, "Suoni InfeKt")
            sub.add(0, 20, 0, "Installa banchi di fabbrica A e B e wavetable" + if (infekt.haveZip()) "" else " (scarica dal sito InfeKt)")
            sub.add(0, 21, 1, "Importa suoni da file (.zip, .syx, .mid, .wav)…")
            sub.add(0, 22, 2, "Sito di InfeKt (guida, download)")
        }
        if (running != null) {
            if (isShrub(running)) m.add(0, 30, 3, if (editor != null) "Editor SHRUB (aperto)" else "Editor SHRUB (shrub.audio, via USB, sperimentale)…")
            m.add(0, 31, 3, "Editor web via USB (indirizzo)…")
            val sub = m.addSubMenu(0, 40, 3, "Snapshot dei suoni")
            sub.add(0, 41, 0, "Salva snapshot…")
            sub.add(0, 42, 1, "Snapshot salvati (carica, esporta, elimina)…")
            sub.add(0, 43, 2, "Importa snapshot da file (.fm1save)…")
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
                8 -> smkStock()
                20 -> running?.let { infektFactory(it, ask = true) }
                21 -> openImport()
                22 -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(InfeKt.SITE)))
                30 -> openEditor(WebEditor.SHRUB_EDITOR)
                31 -> askEditorUrl()
                51, 52 -> {
                    store.keyStyle = item.itemId - 51
                    Native.setKeyStyle(store.keyStyle)
                }
                in 61 until 61 + MOD_CCS.size -> setModCc(MOD_CCS[item.itemId - 61].first)
                69 -> askModCc()
                71 -> switchBoard()
                70 -> BackupUi.manage(this, backup, { f -> worker.execute(f) }) { hideSystemBars(); showStar() }
                56, 57, 58 -> {
                    store.knobMode = item.itemId - 56
                    Native.setKnobMode(store.knobMode)
                }
                41 -> saveSnapshot()
                42 -> listSnapshots()
                43 -> openPicker(REQ_SNAP_IMPORT)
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
        if (requestCode == BackupUi.REQ_LINK) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                BackupUi.linked(this, backup, uri, { f -> worker.execute(f) }) { hideSystemBars(); showStar() }
            }
            return
        }
        if (requestCode == WebEditor.REQ_FILES) {
            editor?.filesChosen(resultCode, data)
            return
        }
        if (requestCode == REQ_SNAP_IMPORT && resultCode == RESULT_OK) {
            data?.data?.let { importSnapshot(it) }
            return
        }
        if (requestCode == REQ_EXPORT) {
            val s = exporting
            exporting = null
            val uri = data?.data
            if (resultCode == RESULT_OK && s != null && uri != null) worker.execute {
                val ok = runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(store.exportBytes(s)) } }.isSuccess
                main.post { toast(if (ok) "Snapshot esportato, con il firmware dentro" else "Esportazione non riuscita") }
            }
            return
        }
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && data != null) {
            val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
            importFiles(uris)
            return
        }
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

    // ---------------------------------------------------------------- InfeKt's sounds

    /** InfeKt's factory banks A and B and its wavetables: from the package kept, else downloaded. */
    private fun infektFactory(fw: Store.Firmware, ask: Boolean) {
        val go = {
            runInfekt(fw, "Suoni di fabbrica di InfeKt", if (infekt.haveZip()) "Preparo i banchi…" else "Scarico il pacchetto di InfeKt dal suo sito (2,1 MB)…") { say ->
                infekt.jobsFromZip(infekt.factoryZip { n, total ->
                    say("Scarico il pacchetto di InfeKt dal suo sito: ${n / 1024} KB" + if (total > 0) " di ${total / 1024} KB" else "")
                })
            }
        }
        if (!ask) return go()
        AlertDialog.Builder(this)
            .setTitle("Banchi di fabbrica di InfeKt")
            .setMessage("Installo i 256 suoni di fabbrica nei banchi A e B e le 9 wavetable di Sete. " +
                "I suoni che hai salvato nei banchi A e B vengono sostituiti; i banchi C-F restano come sono.")
            .setPositiveButton("Installa") { _, _ -> go() }
            .setNegativeButton("Annulla", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun openImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_IMPORT)
    }

    /** Files for InfeKt: read them, ask for the bank when patches are among them, put them in. */
    private fun importFiles(uris: List<Uri>) {
        val fw = running ?: store.current ?: return
        if (!InfeKt.isInfekt(fw)) return toast("Apri prima InfeKt")
        worker.execute {
            val files = try {
                uris.map { u ->
                    val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
                    require(bytes.size <= 16 shl 20) { "${displayName(u)}: file troppo grande" }
                    displayName(u) to bytes
                }
            } catch (e: Exception) {
                main.post { toast("Lettura non riuscita: ${e.message}") }
                return@execute
            }
            val patches = files.any { (n, _) -> !n.endsWith(".zip", true) && !n.endsWith(".wav", true) }
            main.post {
                if (!patches) {
                    runInfekt(fw, "Importa in InfeKt", "Preparo…") { infekt.jobsFromFiles(files, null) }
                    return@post
                }
                val choices = arrayOf("Dove dice il file (backup o banchi di fabbrica)") + "ABCDEF".map { "Banco $it" }
                AlertDialog.Builder(this)
                    .setTitle("In quale banco? (${files.size} file)")
                    .setItems(choices) { _, which ->
                        val bank = if (which == 0) null else which - 1
                        runInfekt(fw, "Importa in InfeKt", "Preparo…") { infekt.jobsFromFiles(files, bank) }
                    }
                    .setNegativeButton("Annulla", null)
                    .setOnDismissListener { hideSystemBars() }
                    .show()
            }
        }
    }

    /**
     * Stop the machine (saving it), make the jobs ([jobs], off the UI thread, may report
     * progress), put them into [fw]'s flash, then play [fw] again.
     */
    private fun runInfekt(fw: Store.Firmware, title: String, first: String, jobs: ((String) -> Unit) -> List<InfeKt.Job>) {
        val dlg = AlertDialog.Builder(this).setTitle(title).setMessage(first).setCancelable(false).show()
        val say = { s: String -> main.post { dlg.setMessage(s) }; Unit }
        worker.execute {
            stopMachine()
            val result = try {
                val j = jobs(say)
                say("Installo i suoni in InfeKt (il firmware li riceve come dal cavo USB)…")
                Result.success(infekt.install(store, fw, j))
            } catch (e: Exception) {
                Result.failure(e)
            }
            main.post {
                dlg.dismiss()
                result.onSuccess { toast("InfeKt: $it") }
                result.onFailure { e ->
                    AlertDialog.Builder(this)
                        .setTitle("Suoni InfeKt non installati")
                        .setMessage("${e.message}\n\nSenza connessione puoi scaricare sul telefono il pacchetto di installazione di InfeKt " +
                            "(${InfeKt.ZIP_NAME}, dal suo sito) e aprirlo da ☰ → Suoni InfeKt → Importa suoni da file.")
                        .setPositiveButton("OK", null)
                        .setOnDismissListener { hideSystemBars() }
                        .show()
                }
                start(fw)
            }
        }
    }

    // ---------------------------------------------------------------- web editor (USB)

    private fun isShrub(fw: Store.Firmware?) =
        fw != null && (fw.catalog == "fm1:shrub" || fw.name.contains("shrub", ignoreCase = true))

    /**
     * A web editor over the panel, the emulated device on a USB cable to it: the machine boots
     * again with the cable (from its save), and again without when the editor closes.
     */
    private fun openEditor(url: String) {
        val fw = running ?: return
        editor?.let { it.show(true); return }
        editor = WebEditor(this, root, url,
            onClose = {
                editor = null
                editorPill.visibility = View.GONE
                running?.let { start(it) }
                hideSystemBars()
            },
            onShown = { on -> editorPill.visibility = if (on) View.GONE else View.VISIBLE })
        start(fw)
        toast("Il synth riparte collegato via USB all'editor (più lento finché l'editor è aperto)")
    }

    private fun askEditorUrl() {
        val input = EditText(this).apply {
            setText(store.editorUrl)
            setSingleLine()
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Editor web via USB")
            .setMessage("L'indirizzo di un editor o installatore web che usa Web MIDI (https). Il synth emulato è il dispositivo USB.")
            .setView(input)
            .setPositiveButton("Apri") { _, _ ->
                val u = input.text.toString().trim().let { if (it.startsWith("http")) it else "https://$it" }
                store.editorUrl = u
                openEditor(u)
            }
            .setNegativeButton("Annulla", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val e = editor
        if (e != null && e.shown) e.show(false) else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------------------------------------------------------------- snapshots

    private fun dateOf(ms: Long) = java.text.SimpleDateFormat("d MMM yyyy HH:mm", java.util.Locale.ITALY).format(java.util.Date(ms))

    /** The running firmware's flash as it is now, kept under a name. */
    private fun saveSnapshot() {
        val fw = running ?: return
        val input = EditText(this).apply {
            setText("${fw.name} · ${dateOf(System.currentTimeMillis())}")
            setSingleLine()
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Salva snapshot")
            .setMessage("Tutti i suoni e le impostazioni di ${fw.name} come sono adesso.")
            .setView(input)
            .setPositiveButton("Salva") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { fw.name }
                worker.execute {
                    val rec = if (running == fw) Native.records() else null
                    val ok = rec != null
                    if (ok) {
                        store.writeSave(fw, rec!!)
                        store.addSnapshot(fw, name, rec)
                        runCatching { backup.sync() }
                    }
                    main.post { toast(if (ok) "Snapshot \"$name\" salvato" else "Snapshot non salvato: il synth non risponde") }
                }
            }
            .setNegativeButton("Annulla", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun listSnapshots() {
        val fw = running ?: return
        val list = store.snapshots(fw)
        if (list.isEmpty()) {
            toast("Nessuno snapshot per ${fw.name}: ☰ → Snapshot dei suoni → Salva snapshot")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Snapshot di ${fw.name}")
            .setItems(list.map { "${it.name}\n${dateOf(it.created)}" }.toTypedArray()) { _, i -> snapshotActions(fw, list[i]) }
            .setNegativeButton("Chiudi", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun snapshotActions(fw: Store.Firmware, s: Store.Snapshot) {
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(arrayOf("Carica", "Esporta come file…", "Rinomina…", "Elimina")) { _, which ->
                when (which) {
                    0 -> confirmLoad(fw, s)
                    1 -> {
                        exporting = s
                        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/octet-stream"
                            putExtra(Intent.EXTRA_TITLE, s.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".fm1save")
                        }
                        @Suppress("DEPRECATION")
                        startActivityForResult(i, REQ_EXPORT)
                    }
                    2 -> {
                        val input = EditText(this).apply { setText(s.name); setSingleLine(); selectAll() }
                        AlertDialog.Builder(this).setTitle("Rinomina snapshot").setView(input)
                            .setPositiveButton("OK") { _, _ ->
                                val n = input.text.toString().trim()
                                if (n.isNotEmpty()) worker.execute {
                                    store.renameSnapshot(s, n)
                                    runCatching { backup.forgetSnapshot(s); backup.sync() }
                                }
                            }
                            .setNegativeButton("Annulla", null)
                            .setOnDismissListener { hideSystemBars() }
                            .show()
                    }
                    3 -> AlertDialog.Builder(this).setTitle("Eliminare \"${s.name}\"?")
                        .setPositiveButton("Elimina") { _, _ -> worker.execute {
                            store.deleteSnapshot(s)
                            runCatching { backup.forgetSnapshot(s) }
                        } }
                        .setNegativeButton("Annulla", null)
                        .setOnDismissListener { hideSystemBars() }
                        .show()
                }
            }
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun confirmLoad(fw: Store.Firmware, s: Store.Snapshot) {
        AlertDialog.Builder(this)
            .setTitle("Caricare \"${s.name}\"?")
            .setMessage("I suoni attuali di ${fw.name} vengono sostituiti: se ti servono, salvali prima come snapshot.")
            .setPositiveButton("Carica") { _, _ -> loadSnapshot(fw, s.file.readBytes()) }
            .setNegativeButton("Annulla", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    /** [fw] plays from the snapshot [bytes] (a .fm1save). */
    private fun loadSnapshot(fw: Store.Firmware, bytes: ByteArray) {
        worker.execute {
            val records = runCatching { Store.readSnapshot(bytes).records }.getOrNull()
            if (records == null) {
                main.post { toast("Snapshot rovinato") }
                return@execute
            }
            stopMachine()
            store.writeSave(fw, records)
            main.post { start(fw) }
        }
    }

    private fun setModCc(cc: Int) {
        store.modCc = cc
        Native.setModCc(cc)
        toast("Mod wheel: CC $cc")
    }

    private fun askModCc() {
        val input = EditText(this).apply {
            setText(store.modCc.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Mod wheel: numero di CC (0–119)")
            .setMessage("Quale controllo segue lo slider MOD dipende dal firmware: guarda la sua tabella MIDI.")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                input.text.toString().toIntOrNull()?.takeIf { it in 0..119 }?.let { setModCc(it) } ?: toast("Numero non valido")
            }
            .setNegativeButton("Annulla", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun openPicker(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, req)
    }

    /**
     * A .fm1save from a file: kept with its firmware's snapshots. The firmware: the phone's, or
     * the one inside the file (an exported snapshot carries it).
     */
    private fun importSnapshot(uri: Uri) {
        worker.execute {
            val r = runCatching {
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                val f = Store.readSnapshot(bytes)
                val fw = store.firmwareFor(f)
                    ?: error("serve il firmware \"${f.head.firmware}\", che non è sul telefono né nel file: aprilo da file (la stessa versione), poi importa di nuovo")
                (fw to store.addSnapshot(fw, f.head.name, f.records)).also { runCatching { backup.sync() } }
            }
            main.post {
                r.onFailure { e -> toast("Snapshot non importato: ${e.message}") }
                r.onSuccess { (fw, s) ->
                    AlertDialog.Builder(this)
                        .setTitle("Snapshot importato")
                        .setMessage("\"${s.name}\" per ${fw.name}. Caricarlo adesso? I suoni attuali di ${fw.name} vengono sostituiti.")
                        .setPositiveButton("Carica") { _, _ -> loadSnapshot(fw, s.file.readBytes()) }
                        .setNegativeButton("Più tardi", null)
                        .setOnDismissListener { hideSystemBars() }
                        .show()
                }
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
        private const val REQ_IMPORT = 2
        // (3: WebEditor.REQ_FILES)
        private const val REQ_SNAP_IMPORT = 4
        private const val REQ_EXPORT = 5
        /** The mod slider's usual controllers. */
        private val MOD_CCS = listOf(1 to "Modulation", 2 to "Breath", 7 to "Volume", 11 to "Expression", 74 to "Brightness / Cutoff")
    }
}
