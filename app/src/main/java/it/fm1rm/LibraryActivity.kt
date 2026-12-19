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
    /** the firmware being saved to a file (REQ_SAVE_ONE) */
    private var saving: Store.Firmware? = null

    private val ink = Color.rgb(0xc9, 0xc6, 0xbd)
    private val dim = Color.rgb(0x8a, 0x8c, 0x90)
    private val amber = Color.rgb(0xf2, 0xa3, 0x3a)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        catalog = Catalog(this)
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
        bar.addView(button("Backup") { askBackup() })
        bar.addView(button("Ripristina") { askRestore() })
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
            tab == 2 -> "$all firmware: inclusi nell'app, scaricati, da file o ripristinati · Backup salva tutto in una cartella, Ripristina lo rimette"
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

    private fun open(row: Row) {
        val e = row.entry
        val fw = row.fw
        if (e == null && fw != null) {
            AlertDialog.Builder(this)
                .setTitle(fw.name + if (fw.version.isNotEmpty()) " ${fw.version}" else "")
                .setMessage((if (fw.board == 1) "SMK-37" else "FM-1") + " · " + origin(fw) +
                    if (store.inApp(fw)) "" else "\n\n\"Salva in cartella\" ne mette una copia (.fwsc) dove vuoi tu.")
                .setPositiveButton("Suona") { _, _ -> play(fw) }
                .apply { if (fw.asset == null) setNeutralButton("Elimina") { _, _ -> confirmDelete(fw) } }
                .apply {
                    if (store.inApp(fw)) setNegativeButton("Chiudi", null)
                    else setNegativeButton("Salva in cartella") { _, _ -> saveOne(fw) }
                }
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
                fw?.asset != null -> append("\nIncluso nell'app.")
                fw != null -> append("\nGià sul telefono.")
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
            fw != null -> {
                d.setPositiveButton("Suona") { _, _ -> play(fw) }
                if (!store.inApp(fw)) d.setNegativeButton("Salva in cartella") { _, _ -> saveOne(fw) }
                if (fw.asset == null) d.setNeutralButton("Elimina") { _, _ -> confirmDelete(fw) }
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

    private fun confirmDelete(fw: Store.Firmware) {
        AlertDialog.Builder(this)
            .setMessage("Eliminare ${fw.name} dal telefono? Le patch salvate restano: se lo riscarichi le ritrovi.")
            .setPositiveButton("Elimina") { _, _ ->
                store.delete(fw)
                rebuild()
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun download(e: Catalog.Entry) {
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
                val fw = store.add(bytes, e.name, e.version, e.key, e.board)
                main.post {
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
        fw.catalog != null -> "scaricato dalla libreria"
        else -> "da file o da un backup"
    }

    // ---------------------------------------------------------------- saving and backups

    /** [fw]'s package as a file where the user chooses. */
    private fun saveOne(fw: Store.Firmware) {
        saving = fw
        val name = (fw.name + if (fw.version.isNotEmpty()) " ${fw.version}" else "").replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "$name.fwsc")
        }
        runCatching { startActivityForResult(i, REQ_SAVE_ONE) }.onFailure { toast("Nessuna app per scegliere dove salvare") }
    }

    private fun askBackup() {
        AlertDialog.Builder(this)
            .setTitle("Backup")
            .setMessage("Scegli una cartella (per esempio Download o una chiavetta): ci creo dentro \"FM1-RM backup <data>\" con i firmware tenuti sul telefono, i suoni di ogni firmware e tutti gli snapshot.\n\nDopo aver installato una nuova build, \"Ripristina\" e la stessa cartella rimettono tutto.\n\nI firmware non liberi (per esempio SHRUB o quello M-VAVE) restano per uso tuo: non condividere il backup.")
            .setPositiveButton("Scegli la cartella") { _, _ -> pickTree(REQ_BACKUP) }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun askRestore() {
        AlertDialog.Builder(this)
            .setTitle("Ripristina")
            .setMessage("Scegli la cartella \"FM1-RM backup …\" (o quella che la contiene: prendo il backup più recente). Rimetto i firmware che mancano, i suoni e gli snapshot.\n\nSe un firmware ha già suoni diversi sul telefono, li tengo prima come snapshot \"Prima del ripristino\".")
            .setPositiveButton("Scegli la cartella") { _, _ -> pickTree(REQ_RESTORE) }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun pickTree(req: Int) {
        runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), req) }
            .onFailure { toast("Nessuna app per scegliere una cartella") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_SAVE_ONE -> {
                val fw = saving ?: return
                saving = null
                net.execute {
                    val r = runCatching {
                        contentResolver.openOutputStream(uri, "w")?.use { it.write(store.bytes(fw)) } ?: error("file non scrivibile")
                    }
                    main.post { toast(r.fold({ "${fw.name} salvato" }, { "Non salvato: ${it.message}" })) }
                }
            }
            REQ_BACKUP, REQ_RESTORE -> {
                val restore = requestCode == REQ_RESTORE
                val text = TextView(this).apply { setPadding(dp(24), dp(16), dp(24), 0) }
                val dlg = AlertDialog.Builder(this)
                    .setTitle(if (restore) "Ripristino…" else "Backup…")
                    .setView(text)
                    .setCancelable(false)
                    .show()
                val progress = { s: String -> main.post { text.text = s }; Unit }
                net.execute {
                    val r = runCatching {
                        if (restore) Backup.read(contentResolver, store, uri, progress)
                        else Backup.write(contentResolver, store, uri, progress)
                    }
                    main.post {
                        dlg.dismiss()
                        val msg = r.fold({ b ->
                            buildString {
                                if (restore) {
                                    if (b.folder.isNotEmpty()) append("Da \"${b.folder}\".\n")
                                    append("Firmware rimessi: ${b.firmwares}\nSuoni rimessi: ${b.saves}\nSnapshot aggiunti: ${b.snapshots}")
                                } else {
                                    append("Cartella \"${b.folder}\".\nFirmware: ${b.firmwares}\nSuoni: ${b.saves}\nSnapshot: ${b.snapshots}")
                                }
                                if (b.notes.isNotEmpty()) append("\n\n").append(b.notes.joinToString("\n"))
                            }
                        }, { "Non riuscito: ${it.message}" })
                        AlertDialog.Builder(this)
                            .setTitle(if (restore) "Ripristino" else "Backup")
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                            .show()
                        if (restore) select(2)
                    }
                }
            }
        }
    }

    private fun browse(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private companion object {
        const val REQ_SAVE_ONE = 11
        const val REQ_BACKUP = 12
        const val REQ_RESTORE = 13
    }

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
            val r = rows[position]
            val e = r.entry
            if (e != null) {
                title.text = e.name + if (e.version.isNotEmpty()) "  ${e.version}" else ""
                sub.text = e.author + if (e.license.isNotEmpty()) " · ${e.license.substringBefore(" (")}" else ""
                about.text = e.about
                about.visibility = View.VISIBLE
                badge.text = listOfNotNull(
                    when {
                        r.fw?.asset != null -> "✓ incluso"
                        r.fw != null -> "✓ sul telefono"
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
                badge.text = if (store.current?.key == fw.key) "▶ in uso" else ""
                val entry = fw.catalog?.let { c -> entries.flatMap { it.orEmpty() }.firstOrNull { it.key == c } }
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
            return row
        }
    }
}
