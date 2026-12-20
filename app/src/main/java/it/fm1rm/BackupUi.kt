package it.fm1rm

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast

/** The dialogs around the backup folder, the same from the panel and from the library. */
object BackupUi {
    const val REQ_LINK = 40

    private val main = Handler(Looper.getMainLooper())

    private fun pick(a: Activity) {
        @Suppress("DEPRECATION")
        runCatching { a.startActivityForResult(Backup.linkIntent(), REQ_LINK) }
            .onFailure { Toast.makeText(a, "Nessuna app per scegliere una cartella", Toast.LENGTH_SHORT).show() }
    }

    /** No folder linked: say so, and offer to link one. */
    fun warn(a: Activity, why: String, done: () -> Unit = {}) {
        AlertDialog.Builder(a)
            .setTitle("Cartella di backup non collegata")
            .setMessage("$why\n\nScegli una cartella del telefono (per esempio una nuova cartella \"FM1-RM\" in Documenti o Download): ci tengo i firmware preferiti ★, i loro suoni e gli snapshot. Dopo una nuova installazione, collegando la stessa cartella torna tutto.")
            .setPositiveButton("Collega una cartella") { _, _ -> pick(a) }
            .setNegativeButton("Più tardi", null)
            .setOnDismissListener { done() }
            .show()
    }

    /** The folder: which it is, change it, bring it level now. */
    fun manage(a: Activity, backup: Backup, run: (() -> Unit) -> Unit, done: () -> Unit = {}) {
        run {
            val name = backup.folderName()
            main.post {
                if (name == null) return@post warn(a, "I firmware scaricati restano sul telefono solo finché li usi: tocca ★ per tenere quelli che ti piacciono.", done)
                AlertDialog.Builder(a)
                    .setTitle("Cartella di backup")
                    .setMessage("Collegata: \"$name\".\n\nCi sono i firmware preferiti ★ (solo la build più recente di ognuno), i suoni e gli snapshot. Si aggiorna da sola.")
                    .setPositiveButton("Sincronizza ora") { _, _ -> sync(a, backup, run, done) }
                    .setNeutralButton("Cambia cartella") { _, _ -> pick(a) }
                    .setNegativeButton("Chiudi", null)
                    .setOnDismissListener { done() }
                    .show()
            }
        }
    }

    private fun sync(a: Activity, backup: Backup, run: (() -> Unit) -> Unit, done: () -> Unit) {
        val text = TextView(a).apply { setPadding(48, 32, 48, 0); text = "…" }
        val dlg = AlertDialog.Builder(a).setTitle("Sincronizzo…").setView(text).setCancelable(false).show()
        run {
            val r = runCatching { backup.sync { s -> main.post { text.text = s } } }
            main.post {
                dlg.dismiss()
                val msg = r.fold({ it?.let { x -> "Firmware: ${x.firmwares}\nSuoni: ${x.saves}\nSnapshot: ${x.snapshots}\n(aggiornati o rimessi)" } ?: "La cartella non è più raggiungibile: collegala di nuovo." },
                    { "Non riuscito: ${it.message}" })
                AlertDialog.Builder(a).setTitle("Cartella di backup").setMessage(msg).setPositiveButton("OK", null)
                    .setOnDismissListener { done() }.show()
            }
        }
    }

    /** The folder the user chose ([REQ_LINK]'s result): link it and bring back what it holds. */
    fun linked(a: Activity, backup: Backup, uri: Uri, run: (() -> Unit) -> Unit, done: () -> Unit) {
        val text = TextView(a).apply { setPadding(48, 32, 48, 0); text = "…" }
        val dlg = AlertDialog.Builder(a).setTitle("Collego la cartella…").setView(text).setCancelable(false).show()
        run {
            val r = runCatching { backup.link(uri) { s -> main.post { text.text = s } } }
            main.post {
                dlg.dismiss()
                val msg = r.fold({ x ->
                    buildString {
                        append("Cartella collegata.")
                        if (x.firmwares + x.saves + x.snapshots > 0) {
                            append("\n\nRimessi sul telefono:\nfirmware ${x.firmwares}, suoni ${x.saves}, snapshot ${x.snapshots}.")
                        }
                        append("\n\nDa ora tocca ★ su un firmware per tenerlo: va nella cartella, con i suoi suoni.")
                        if (x.notes.isNotEmpty()) append("\n\n").append(x.notes.joinToString("\n"))
                    }
                }, { "Non riuscito: ${it.message}" })
                AlertDialog.Builder(a).setTitle("Cartella di backup").setMessage(msg).setPositiveButton("OK", null)
                    .setOnDismissListener { done() }.show()
            }
        }
    }
}
