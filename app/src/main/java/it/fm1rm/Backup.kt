package it.fm1rm

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A backup of everything the app keeps, in a folder the user picks (Storage Access Framework):
 * a new folder `FM1-RM backup <date>` holding the firmware packages kept on the phone (.fwsc),
 * each firmware's sounds (its flash save, .flash: the bundled firmwares' too), every snapshot
 * (.fm1save) and `fm1rm-backup.json`, the index that ties them together. Restoring reads such a
 * folder back (or the newest one inside the folder picked; or, with no index, any .fwsc and
 * .fm1save files there), after a fresh install for one.
 */
object Backup {
    const val INDEX = "fm1rm-backup.json"
    private const val BIN = "application/octet-stream"

    class Result(val firmwares: Int, val saves: Int, val snapshots: Int, val folder: String, val notes: List<String> = emptyList())

    // ---------------------------------------------------------------- writing

    /** Write the backup into a new folder inside [tree]; [progress] gets what is being written. */
    fun write(cr: ContentResolver, store: Store, tree: Uri, progress: (String) -> Unit): Result {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(Date())
        val name = "FM1-RM backup $stamp"
        val dir = DocumentsContract.createDocument(cr, treeRoot(tree), Document.MIME_TYPE_DIR, name)
            ?: error("non riesco a creare la cartella")
        val used = HashSet<String>()
        fun unique(base: String, ext: String): String {
            val clean = base.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(80).ifEmpty { "firmware" }
            var n = "$clean.$ext"
            var i = 2
            while (!used.add(n.lowercase())) n = "$clean ($i).$ext".also { i++ }
            return n
        }
        val list = JSONArray()
        var pkgs = 0
        var saves = 0
        val stored = store.stored().map { it.key }.toSet()
        for (fw in store.all()) {
            val label = fw.name + if (fw.version.isNotEmpty()) " ${fw.version}" else ""
            val o = JSONObject().put("key", fw.key).put("name", fw.name).put("version", fw.version).put("board", fw.board)
            fw.catalog?.let { o.put("catalog", it) }
            if (fw.key in stored) {
                progress(label)
                val file = unique(label, "fwsc")
                put(cr, dir, file, store.bytes(fw))
                o.put("file", file)
                pkgs++
            }
            store.save(fw)?.let { rec ->
                val file = unique(label, "flash")
                put(cr, dir, file, rec)
                o.put("save", file)
                saves++
            }
            if (o.has("file") || o.has("save")) list.put(o)
        }
        val snaps = JSONArray()
        for (s in store.allSnapshots()) {
            progress("snapshot ${s.name}")
            val file = unique("${s.firmware} - ${s.name}", "fm1save")
            put(cr, dir, file, s.file.readBytes())
            snaps.put(file)
        }
        val index = JSONObject()
            .put("format", "fm1rm-backup").put("version", 1).put("created", System.currentTimeMillis())
            .put("firmwares", list).put("snapshots", snaps)
        put(cr, dir, INDEX, index.toString(1).toByteArray(), "application/json")
        return Result(pkgs, saves, snaps.length(), name)
    }

    private fun put(cr: ContentResolver, dir: Uri, name: String, bytes: ByteArray, mime: String = BIN) {
        val uri = DocumentsContract.createDocument(cr, dir, mime, name) ?: error("non riesco a scrivere $name")
        cr.openOutputStream(uri, "w")?.use { it.write(bytes) } ?: error("non riesco a scrivere $name")
    }

    // ---------------------------------------------------------------- reading

    private class Child(val uri: Uri, val id: String, val name: String, val dir: Boolean)

    /** Restore from [tree]: a backup folder, a folder of backups (the newest), or loose files. */
    fun read(cr: ContentResolver, store: Store, tree: Uri, progress: (String) -> Unit): Result {
        var here = children(cr, tree, DocumentsContract.getTreeDocumentId(tree))
        var folder = ""
        if (here.none { it.name == INDEX }) {
            // a folder of backups: the newest (their names carry the date)
            val sub = here.filter { it.dir && it.name.startsWith("FM1-RM backup") }.maxByOrNull { it.name }
            if (sub != null) {
                here = children(cr, tree, sub.id)
                folder = sub.name
            }
        }
        val byName = here.associateBy { it.name }
        val index = byName[INDEX]?.let { JSONObject(String(readAll(cr, it.uri), Charsets.UTF_8)) }
        val notes = ArrayList<String>()
        var pkgs = 0
        var saves = 0
        var snaps = 0
        if (index != null) {
            val list = index.optJSONArray("firmwares") ?: JSONArray()
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val key = o.getString("key")
                val name = o.optString("name", key)
                progress(name)
                var fw = store.get(key)
                if (fw == null) {
                    val c = byName[o.optString("file")]
                    if (c == null) {
                        if (o.has("file")) notes.add("$name: il file del firmware manca")
                        else notes.add("$name: firmware non incluso (era nell'app): i suoni restano per quando torna")
                    } else {
                        val bytes = readAll(cr, c.uri)
                        if (store.keyOf(bytes) != key) {
                            notes.add("$name: il file del firmware non corrisponde, saltato")
                            continue
                        }
                        val cat = o.optString("catalog").ifEmpty { null }?.takeIf { store.forCatalog(it) == null }
                        fw = store.add(bytes, name, o.optString("version"), cat, o.optInt("board", 0))
                        pkgs++
                    }
                }
                val sv = byName[o.optString("save")]
                if (sv != null) {
                    val rec = readAll(cr, sv.uri)
                    val target = fw ?: Store.Firmware(key, name, o.optString("version"), null, o.optInt("board", 0))
                    if (restoreSave(store, target, rec)) saves++
                }
            }
            val list2 = index.optJSONArray("snapshots") ?: JSONArray()
            for (i in 0 until list2.length()) {
                val c = byName[list2.getString(i)] ?: continue
                if (putSnapshot(store, cr, c, notes)) snaps++
            }
        } else {
            // no index: whatever firmwares and snapshots lie there
            for (c in here.filter { !it.dir }) {
                when {
                    c.name.endsWith(".fwsc", true) -> {
                        progress(c.name)
                        val bytes = readAll(cr, c.uri)
                        if (store.get(store.keyOf(bytes)) == null) {
                            val board = if (c.name.contains("smk", true)) 1 else 0
                            store.add(bytes, c.name.substringBeforeLast('.'), "", null, board)
                            pkgs++
                        }
                    }
                    c.name.endsWith(".fm1save", true) -> if (putSnapshot(store, cr, c, notes)) snaps++
                }
            }
        }
        return Result(pkgs, saves, snaps, folder, notes)
    }

    /**
     * Put a backup's sounds back for [fw]. Sounds the phone has that differ from them are kept
     * first, as a snapshot "Prima del ripristino". True when something changed.
     */
    private fun restoreSave(store: Store, fw: Store.Firmware, rec: ByteArray): Boolean {
        val now = store.save(fw)
        if (now != null && now.contentEquals(rec)) return false
        if (now != null && now.isNotEmpty()) {
            val stamp = SimpleDateFormat("d/M HH:mm", Locale.ITALY).format(Date())
            store.addSnapshot(fw, "Prima del ripristino $stamp", now)
        }
        store.writeSave(fw, rec)
        return true
    }

    private fun putSnapshot(store: Store, cr: ContentResolver, c: Child, notes: MutableList<String>): Boolean {
        val f = runCatching { Store.readSnapshot(readAll(cr, c.uri)) }.getOrElse {
            notes.add("${c.name}: ${it.message}")
            return false
        }
        // (an exported one carries its firmware: add it when the phone lacks it)
        runCatching { store.firmwareFor(f) }
        return store.putSnapshot(f)
    }

    private fun treeRoot(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun children(cr: ContentResolver, tree: Uri, id: String): List<Child> {
        val q = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val out = ArrayList<Child>()
        cr.query(q, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val doc = c.getString(0)
                out.add(Child(DocumentsContract.buildDocumentUriUsingTree(tree, doc), doc, c.getString(1) ?: "", c.getString(2) == Document.MIME_TYPE_DIR))
            }
        }
        return out
    }

    private fun readAll(cr: ContentResolver, uri: Uri): ByteArray =
        cr.openInputStream(uri)?.use { it.readBytes() } ?: error("non riesco a leggere il file")
}
