package it.fm1rm

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The firmware library: the FM-1 and SMK-37 catalogs (fm1-emu's, from the FM-1 Firmware Hub,
 * Eriksson's own list and genkigenki's SMK-37 ports), with each firmware's screen, and the
 * packages already on the phone. Choosing one downloads it if needed, makes it the current
 * firmware and goes back to the panel, which boots it.
 */
class LibraryActivity : Activity() {
    private lateinit var store: Store
    private lateinit var catalog: Catalog
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newFixedThreadPool(3)
    private val shots = Executors.newFixedThreadPool(4)
    private val thumbs = LruCache<String, Bitmap>(400)
    private val noShot = HashSet<String>()

    private val entries = arrayOfNulls<List<Catalog.Entry>>(2)
    private var tab = 0
    private var query = ""
    private lateinit var tabs: List<TextView>
    private lateinit var info: TextView
    private val adapter = RowAdapter()

    /** A row: a library entry, or a package on the phone. */
    private data class Row(val entry: Catalog.Entry?, val fw: Store.Firmware?)
    private var rows: List<Row> = emptyList()
    private lateinit var backup: Backup

    private val ink = Color.rgb(0xc9, 0xc6, 0xbd)
    private val dim = Color.rgb(0x8a, 0x8c, 0x90)
    private val amber = Color.rgb(0xf2, 0xa3, 0x3a)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        catalog = Catalog(this)
        backup = Backup(this, store)
        tab = store.libraryTab

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(0x18, 0x19, 0x1b))
            setPadding(dp(12), dp(8), dp(12), 0)
        }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(button("←") { finish() })
        tabs = listOf("FM-1", "SMK-37", "Sul telefono").mapIndexed { i, t ->
            button(t) { select(i) }.also { bar.addView(it) }
        }
        val search = EditText(this).apply {
            hint = "Cerca nome, autore, descrizione"
            setHintTextColor(dim)
            setTextColor(ink)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    rebuild()
                }
            })
        }
        bar.addView(search, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        bar.addView(button("⟳ Aggiorna") { refresh(tab, true) })
        bar.addView(button("Cartella backup") { BackupUi.manage(this, backup, { f -> net.execute(f) }) { rebuild() } })
        root.addView(bar)

        info = TextView(this).apply {
            setTextColor(dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            // (a working link to the Hub, as its licence asks)
            setOnClickListener { if (tab == 0) browse(Catalog.HUB) }
        }
        root.addView(info)

        val list = ListView(this).apply {
            adapter = this@LibraryActivity.adapter
            divider = null
            setOnItemClickListener { _, _, pos, _ -> open(rows[pos]) }
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        for (b in 0..1) entries[b] = catalog.cached(b).takeIf { it.isNotEmpty() }
        select(tab)
        // fresh catalogs each time the library opens (the cached ones until they arrive)
        refresh(0, false)
        refresh(1, false)
    }

    override fun onDestroy() {
        net.shutdownNow()
        shots.shutdownNow()
        super.onDestroy()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun button(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun select(i: Int) {
        tab = i
        store.libraryTab = i
        tabs.forEachIndexed { k, t ->
            t.setTextColor(if (k == i) amber else ink)
            t.setTypeface(null, if (k == i) Typeface.BOLD else Typeface.NORMAL)
        }
        rebuild()
    }

    private fun rebuild() {
        rows = if (tab == 2) {
            store.stock()
            store.all().filter { q -> query.isBlank() || q.name.contains(query, true) }.map { Row(null, it) }
        } else {
            entries[tab].orEmpty().filter { it.matches(query) }.map { Row(it, store.forCatalog(it.key)) }
        }
        val all = if (tab == 2) store.all().size else entries[tab]?.size ?: 0
        info.text = when {
            tab == 2 -> (if (store.backupTree == null) "⚠ Cartella di backup non collegata: tocca \"Cartella backup\". " else "") +
                "V15 (nell'app), i preferiti ★ (anche nella cartella di backup) e quello in uso. Un firmware senza ★ resta solo finché lo usi."
            entries[tab] == null -> "Scarico il catalogo…"
            else -> {
                // (the Hub's licence asks for its name and address where its list is shown)
                val src = if (tab == 1) "porting SMK-37 di genkigenki, elenco di fm1-emu"
                    else "Elenco firmware: The Firmware Hub – thefirmwarehub.com (CC BY 4.0, unito ai test di fm1-emu)"
                val shown = if (rows.size != all) "${rows.size} di $all" else "$all"
                "$shown firmware · $src"
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun refresh(board: Int, loud: Boolean) {
        if (loud) info.text = "Aggiorno il catalogo…"
        net.execute {
            try {
                val e = catalog.refresh(board, loud)
                main.post {
                    entries[board] = e
                    if (tab == board || tab == 2) rebuild()
                    if (loud) toast("Catalogo aggiornato: ${e.size} firmware")
                }
            } catch (ex: Exception) {
                main.post {
                    if (entries[board] == null) info.text = "Catalogo non raggiungibile (${ex.message}). Controlla la connessione e premi Aggiorna."
                    else if (loud) toast("Aggiornamento non riuscito: ${ex.message}")
                }
            }
        }
    }

    // ---------------------------------------------------------------- choosing one

    /** [e] is a newer build than [fw], the one on the phone: it can be downloaded in its place. */
    private fun newer(e: Catalog.Entry, fw: Store.Firmware): Boolean {
        val sha = e.sha256 ?: return false
        return e.downloadable && !store.inApp(fw) && fw.key != sha.lowercase().take(16)
    }

    private fun open(row: Row) {
        val e = row.entry
        val fw = row.fw
        // on the phone, with a newer build in the library: the library's card, to update it
        if (e == null && fw != null) {
            val entry = fw.catalog?.let { c -> entries.flatMap { it.orEmpty() }.firstOrNull { it.key == c } }
            if (entry != null && newer(entry, fw)) return open(Row(entry, fw))
        }
        if (e == null && fw != null) {
            AlertDialog.Builder(this)
                .setTitle(fw.name + if (fw.version.isNotEmpty()) " ${fw.version}" else "")
                .setMessage((if (fw.board == 1) "SMK-37" else "FM-1") + " · " + origin(fw))
                .setPositiveButton("Suona") { _, _ -> play(fw) }
                .apply { if (!store.inApp(fw)) setNeutralButton(starLabel(fw)) { _, _ -> toggleFav(fw) } }
                .setNegativeButton("Chiudi", null)
                .show()
            return
        }
        e ?: return
        val msg = buildString {
            if (e.about.isNotEmpty()) append(e.about).append("\n\n")
            append("Autore: ").append(e.author).append('\n')
            if (e.repo.isNotEmpty()) append(e.repo).append('\n')
            e.problem?.let { append("\n⚠ Nell'emulatore: ").append(it).append('\n') }
            if (e.problem == null && !e.tested) append("\nNon ancora provato nell'emulatore di fm1-emu: potrebbe non funzionare.\n")
            if (e.beta) append("Versione beta.\n")
            if (e.license.isNotEmpty()) append("Licenza: ").append(e.license).append('\n')
            when {
                fw != null && newer(e, fw) -> append("\nSul telefono hai la ${fw.version.ifEmpty { "build precedente" }}: c'è la ${e.version}. " +
                    "Aggiornando, i suoni della ${fw.version} restano in uno snapshot \"Prima dell'aggiornamento\"" +
                    (if (store.backupTree != null) " (anche nella cartella di backup, con il firmware dentro)" else "") + ".")
                fw != null && store.inApp(fw) -> append("\nIncluso nell'app.")
                fw != null && store.isFav(fw) -> append("\n★ Tra i preferiti: sul telefono e nella cartella di backup.")
                fw != null -> append("\nSul telefono finché lo usi: ★ per tenerlo.")
                e.byo -> append("\nFirmware originale M-VAVE: lo scarico dal sito di M-VAVE, per uso sul tuo dispositivo.")
                !e.downloadable -> append("\nQuesto firmware non ha un pacchetto scaricabile: si installa solo dalla pagina dell'autore.")
                else -> append("\nViene scaricato dal sito dell'autore.")
            }
        }
        val d = AlertDialog.Builder(this)
            .setTitle(e.name + if (e.version.isNotEmpty()) " ${e.version}" else "")
            .setMessage(msg)
            .setNegativeButton("Chiudi", null)
        val site = e.repo.ifEmpty { e.installer.orEmpty() }
        when {
            fw != null && newer(e, fw) -> {
                d.setPositiveButton("Aggiorna a ${e.version}") { _, _ -> download(e, fw) }
                d.setNeutralButton("Suona la ${fw.version.ifEmpty { "tua" }}") { _, _ -> play(fw) }
            }
            fw != null -> {
                d.setPositiveButton("Suona") { _, _ -> play(fw) }
                if (!store.inApp(fw)) d.setNeutralButton(starLabel(fw)) { _, _ -> toggleFav(fw) }
                else if (site.isNotEmpty()) d.setNeutralButton("Pagina dell'autore") { _, _ -> browse(site) }
            }
            e.downloadable -> {
                d.setPositiveButton(if (e.byo) "Scarica da M-VAVE" else "Scarica e suona") { _, _ -> download(e) }
                if (site.isNotEmpty()) d.setNeutralButton("Pagina dell'autore") { _, _ -> browse(site) }
            }
            else -> {
                val page = e.installer ?: site
                if (page.isNotEmpty()) d.setPositiveButton("Pagina dell'autore") { _, _ -> browse(page) }
            }
        }
        d.show()
    }

    private fun play(fw: Store.Firmware) {
        store.current = fw
        finish()
    }

    /** Download [e] and play it; [old]: the build it updates, whose sounds are kept as a snapshot first. */
    private fun download(e: Catalog.Entry, old: Store.Firmware? = null) {
        if (!e.downloadable) return
        val cancelled = AtomicBoolean(false)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        val text = TextView(this).apply { setPadding(0, dp(8), 0, 0) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), 0)
            addView(bar)
            addView(text)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Scarico ${e.name}")
            .setView(box)
            .setNegativeButton("Annulla") { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        net.execute {
            try {
                val bytes = catalog.download(e, { n, total ->
                    main.post {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.max = total
                            bar.progress = n
                        }
                        text.text = "${n / 1024} KB" + if (total > 0) " di ${total / 1024} KB" else ""
                    }
                }, { cancelled.get() })
                // the old build's sounds, kept before it gives way (on the phone and in the folder)
                if (old != null) store.save(old)?.let { rec ->
                    store.addSnapshot(old, "Prima dell'aggiornamento a ${e.version}", rec)
                    runCatching { backup.sync() }
                }
                val fw = store.add(bytes, e.name, e.version, e.key, e.board)
                // a new build of a favourite: it takes the old one's place (the newest only)
                val upgraded = store.all().any { it.key != fw.key && store.isFav(it) && Store.sameFirmware(it, fw) } &&
                    runCatching { backup.addFavourite(fw) }.getOrDefault(false)
                main.post {
                    if (upgraded) toast("★ ${fw.name} ${fw.version}: preso il posto della build precedente")
                    dlg.dismiss()
                    play(fw)
                }
            } catch (ex: Exception) {
                main.post {
                    dlg.dismiss()
                    if (!cancelled.get()) {
                        AlertDialog.Builder(this)
                            .setTitle("Download non riuscito")
                            .setMessage("${e.name}:\n${ex.message}\n\nPuoi scaricare il file .fwsc dalla pagina dell'autore e aprirlo con \"Apri firmware da file\".")
                            .setPositiveButton("OK", null)
                            .apply { if (e.repo.isNotEmpty()) setNeutralButton("Pagina dell'autore") { _, _ -> browse(e.repo) } }
                            .show()
                    }
                }
            }
        }
    }

    /** Where a firmware on the phone came from. */
    private fun origin(fw: Store.Firmware) = when {
        store.inApp(fw) -> "incluso nell'app"
        store.isFav(fw) -> "★ preferito · nella cartella di backup"
        else -> "provvisorio: resta finché lo usi, ★ per tenerlo"
    }

    // ---------------------------------------------------------------- favourites

    private fun starLabel(fw: Store.Firmware) = if (store.isFav(fw)) "☆ Togli dai preferiti" else "★ Tieni (preferito)"

    /** ★ / ☆: kept in the backup folder, or not (without a folder: say so, offer one). */
    private fun toggleFav(fw: Store.Firmware) {
        net.execute {
            val r = runCatching {
                when {
                    store.isFav(fw) -> { backup.removeFavourite(fw); false }
                    backup.tree() == null -> null
                    else -> backup.addFavourite(fw)
                }
            }
            main.post {
                r.onFailure { toast("Cartella di backup: ${it.message}") }
                r.onSuccess { on ->
                    when (on) {
                        null -> BackupUi.warn(this, "Per tenere ${fw.name} tra i preferiti ★ serve la cartella di backup.") { rebuild() }
                        true -> toast("★ ${fw.name}: tenuto, nella cartella di backup")
                        false -> toast("☆ ${fw.name}: tolto dai preferiti")
                    }
                }
                rebuild()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == BackupUi.REQ_LINK && resultCode == RESULT_OK && uri != null) {
            BackupUi.linked(this, backup, uri, { f -> net.execute(f) }) { rebuild() }
        }
    }

    private fun browse(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()


    // ---------------------------------------------------------------- the list

    /** A firmware's screen: memory, then the disk cache, then the web. */
    private fun loadShot(e: Catalog.Entry, into: ImageView) {
        val k = e.key
        into.tag = k
        thumbs.get(k)?.let { into.setImageBitmap(it); return }
        into.setImageDrawable(null)
        val url = e.shot
        if (k in noShot || url == null) return
        shots.execute {
            val file = File(cacheDir, "shots/${k.replace(':', '_')}.webp")
            val bmp = try {
                val bytes = if (file.exists()) file.readBytes() else Catalog.fetch(url, 1 shl 20).also {
                    file.parentFile?.mkdirs()
                    file.writeBytes(it)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Exception) {
                null
            }
            main.post {
                if (bmp == null) noShot.add(k) else thumbs.put(k, bmp)
                if (into.tag == k && bmp != null) into.setImageBitmap(bmp)
            }
        }
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = (convertView as? LinearLayout) ?: makeRow()
            val img = v.getChildAt(0) as ImageView
            val col = v.getChildAt(1) as LinearLayout
            val title = col.getChildAt(0) as TextView
            val sub = col.getChildAt(1) as TextView
            val about = col.getChildAt(2) as TextView
            val badge = v.getChildAt(2) as TextView
            val star = v.getChildAt(3) as TextView
            val r = rows[position]
            // ★ on what is on the phone and not in the app: tap to keep it, or not
            val sfw = r.fw?.takeIf { !store.inApp(it) }
            star.visibility = if (sfw != null) View.VISIBLE else View.INVISIBLE
            if (sfw != null) {
                val on = store.isFav(sfw)
                star.text = if (on) "★" else "☆"
                star.setTextColor(if (on) amber else dim)
                star.setOnClickListener { toggleFav(sfw) }
            } else star.setOnClickListener(null)
            val e = r.entry
            if (e != null) {
                title.text = e.name + if (e.version.isNotEmpty()) "  ${e.version}" else ""
                sub.text = e.author + if (e.license.isNotEmpty()) " · ${e.license.substringBefore(" (")}" else ""
                about.text = e.about
                about.visibility = View.VISIBLE
                badge.text = listOfNotNull(
                    when {
                        r.fw != null && newer(e, r.fw) -> "↑ aggiornamento (hai la ${r.fw.version})"
                        r.fw != null && store.inApp(r.fw) -> "✓ incluso"
                        r.fw != null && store.isFav(r.fw) -> "★ preferito"
                        r.fw != null -> "✓ in uso (provvisorio)"
                        !e.downloadable -> "solo dal sito"
                        else -> null
                    },
                    if (e.beta) "beta" else null,
                    when {
                        e.problem != null -> "⚠ problemi noti"
                        !e.tested -> "non ancora testato"
                        else -> null
                    },
                ).joinToString("\n")
                loadShot(e, img)
            } else {
                val fw = r.fw!!
                title.text = fw.name + if (fw.version.isNotEmpty()) "  ${fw.version}" else ""
                sub.text = (if (fw.board == 1) "SMK-37" else "FM-1") + " · " + origin(fw)
                about.visibility = View.GONE
                val entry = fw.catalog?.let { c -> entries.flatMap { it.orEmpty() }.firstOrNull { it.key == c } }
                badge.text = listOfNotNull(
                    if (store.current?.key == fw.key) "▶ in uso" else null,
                    entry?.takeIf { newer(it, fw) }?.let { "↑ c'è la ${it.version}" },
                ).joinToString("\n")
                if (entry != null) loadShot(entry, img) else {
                    img.tag = null
                    img.setImageDrawable(null)
                }
            }
            return v
        }

        private fun makeRow(): LinearLayout {
            val row = LinearLayout(this@LibraryActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            val img = ImageView(this@LibraryActivity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = dp(4).toFloat() }
            }
            row.addView(img, LinearLayout.LayoutParams(dp(72), dp(72)))
            val col = LinearLayout(this@LibraryActivity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this@LibraryActivity).apply {
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(null, Typeface.BOLD)
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this@LibraryActivity).apply {
                setTextColor(dim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this@LibraryActivity).apply {
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12); rightMargin = dp(8) })
            row.addView(TextView(this@LibraryActivity).apply {
                setTextColor(amber)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            row.addView(TextView(this@LibraryActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                gravity = Gravity.CENTER
                isFocusable = false
                setPadding(dp(10), dp(4), dp(6), dp(4))
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            return row
        }
    }
}
