package it.fm1rm

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The backup folder: a folder the user links once (Storage Access Framework, kept across
 * restarts), where the app keeps what it must not lose:
 *
 * - the favourite firmwares (★), the newest build of each only: `<name> <version>.fwsc`;
 * - their sounds and V15's (the flash save): `<name> <version>.flash`, kept up to date;
 * - every snapshot: `<firmware> - <name>.fm1save`;
 * - `fm1rm-backup.json`, the index that ties them together.
 *
 * Firmwares downloaded and not starred stay on the phone only while they play (Store's
 * temporary one). After a new install, linking the same folder brings everything back. All of
 * it runs off the main thread.
 */
class Backup(private val context: Context, private val store: Store) {
    private val cr: ContentResolver = context.contentResolver

    class Result(val firmwares: Int, val saves: Int, val snapshots: Int, val notes: List<String> = emptyList())

    /** The linked folder, while the app may still use it; null when none is (or it was lost). */
    fun tree(): Uri? {
        val s = store.backupTree ?: return null
        val uri = Uri.parse(s)
        val ok = cr.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
        return if (ok) uri else null
    }

    /** The linked folder's name, as the user sees it. */
    fun folderName(): String? {
        val t = tree() ?: return null
        return runCatching {
            cr.query(DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: DocumentsContract.getTreeDocumentId(t).substringAfterLast(':').ifEmpty { "cartella" }
    }

    /**
     * Link [uri] (from [linkIntent]): keep the permission, then bring back what the folder holds
     * (its favourites, sounds and snapshots; an older "FM1-RM backup <date>" inside it too) and
     * put the phone's favourites, sounds and snapshots in it.
     */
    fun link(uri: Uri, progress: (String) -> Unit): Result {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        cr.takePersistableUriPermission(uri, flags)
        store.backupTree?.let { old ->
            if (old != uri.toString()) runCatching { cr.releasePersistableUriPermission(Uri.parse(old), flags) }
        }
        store.backupTree = uri.toString()
        val r = restore(uri, progress)
        sync(progress)
        return r
    }

    // ---------------------------------------------------------------- favourites

    /**
     * Star [fw]: its package and sounds into the folder; an older build of the same firmware
     * there (and on the phone) goes. False without a linked folder.
     */
    fun addFavourite(fw: Store.Firmware): Boolean {
        val t = tree() ?: return false
        val f = Folder(t)
        // the newest build only: the others of the same firmware leave the folder and the phone
        for (o in f.favourites().filter { it.key != fw.key && Store.sameFirmware(it.fw(), fw) }) {
            f.drop(o)
            store.get(o.key)?.let { old ->
                store.setFav(old, false)
                if (store.current?.key != old.key) store.delete(old)
            }
        }
        store.setFav(fw, true)
        f.putFirmware(fw)
        f.putSave(fw)
        f.writeIndex()
        return true
    }

    /** Unstar [fw]: out of the folder (package and sounds); on the phone it stays while it plays. */
    fun removeFavourite(fw: Store.Firmware) {
        store.setFav(fw, false)
        tree()?.let { t ->
            val f = Folder(t)
            f.favourites().firstOrNull { it.key == fw.key }?.let { f.drop(it) }
            f.writeIndex()
        }
        if (store.current?.key != fw.key) store.delete(fw)
    }

    /** [fw]'s sounds into the folder, if it keeps them (a favourite, or V15). */
    fun pushSave(fw: Store.Firmware) {
        if (!store.isFav(fw) && !store.inApp(fw)) return
        val t = tree() ?: return
        val f = Folder(t)
        if (f.putSave(fw)) f.writeIndex()
    }

    /** A snapshot gone from the phone (deleted, or renamed: its new name comes with the next sync). */
    fun forgetSnapshot(s: Store.Snapshot) {
        val t = tree() ?: return
        val f = Folder(t)
        if (f.dropSnapshot(s.key, s.created, s.name)) f.writeIndex()
    }

    // ---------------------------------------------------------------- the whole

    /**
     * Bring the folder and the phone level: the phone's favourites, sounds and snapshots into
     * the folder; the folder's favourites and snapshots the phone lacks onto the phone (sounds
     * too, for a firmware that has none here). Null without a linked folder.
     */
    fun sync(progress: (String) -> Unit = {}): Result? {
        val t = tree() ?: return null
        val f = Folder(t)
        var fws = 0
        var saves = 0
        var snaps = 0
        // the folder's favourites onto the phone (and V15's sounds, for a phone without them)
        for (e in f.favourites(all = true)) {
            if (store.get(e.key) == null) {
                val c = f.child(e.file) ?: continue
                progress(e.name)
                val bytes = read(c.uri)
                if (store.keyOf(bytes) != e.key) continue
                store.add(bytes, e.name, e.version, e.catalog?.takeIf { store.forCatalog(it) == null }, e.board)
                fws++
            }
            store.get(e.key)?.let { fw ->
                if (e.file != null) store.setFav(fw, true)
                if (store.save(fw) == null) f.child(e.save)?.let { store.writeSave(fw, read(it.uri)); saves++ }
            }
        }
        // the phone's favourites and V15's sounds into the folder
        for (fw in store.all().filter { store.isFav(it) || store.inApp(it) }) {
            if (store.isFav(fw) && f.putFirmware(fw)) fws++
            if (f.putSave(fw)) saves++
        }
        // snapshots, both ways
        val phone = store.allSnapshots()
        for (s in phone) if (f.putSnapshot(s)) snaps++
        for (e in f.snapshots()) {
            if (phone.none { it.key == e.key && it.created == e.created && it.name == e.name }) {
                val c = f.child(e.file) ?: continue
                runCatching { Store.readSnapshot(read(c.uri)) }.getOrNull()?.let { if (store.putSnapshot(it)) snaps++ }
            }
        }
        f.writeIndex()
        return Result(fws, saves, snaps)
    }

    /** What the folder holds onto the phone (at link time): the folder's sounds win, the phone's kept as a snapshot. */
    private fun restore(t: Uri, progress: (String) -> Unit): Result {
        val f = Folder(t)
        val notes = ArrayList<String>()
        var fws = 0
        var saves = 0
        var snaps = 0
        // a backup made by an earlier build: "FM1-RM backup <date>" folders, the newest
        val old = if (f.index == null) f.children.filter { it.dir && it.name.startsWith("FM1-RM backup") }.maxByOrNull { it.name } else null
        val src = old?.let { Folder(t, it.id) } ?: f
        for (e in src.favourites(all = true)) {
            progress(e.name)
            var fw = store.get(e.key)
            if (fw == null) {
                val c = src.child(e.file)
                if (c == null) {
                    if (e.file != null) notes.add("${e.name}: il file del firmware manca")
                } else {
                    val bytes = read(c.uri)
                    if (store.keyOf(bytes) != e.key) {
                        notes.add("${e.name}: il file non corrisponde, saltato")
                        continue
                    }
                    fw = store.add(bytes, e.name, e.version, e.catalog?.takeIf { store.forCatalog(it) == null }, e.board)
                    fws++
                }
            }
            if (fw != null && e.file != null) store.setFav(fw, true)
            val sv = src.child(e.save) ?: continue
            if (restoreSave(fw ?: Store.Firmware(e.key, e.name, e.version, null, e.board), read(sv.uri))) saves++
        }
        for (e in src.snapshots()) {
            val c = src.child(e.file) ?: continue
            val sf = runCatching { Store.readSnapshot(read(c.uri)) }.getOrNull() ?: continue
            runCatching { store.firmwareFor(sf) }
            if (store.putSnapshot(sf)) snaps++
        }
        // with no index at all: loose packages and snapshots, all of them kept
        if (f.index == null && old == null) {
            for (c in f.children.filter { !it.dir }) {
                when {
                    c.name.endsWith(".fwsc", true) -> {
                        progress(c.name)
                        val bytes = read(c.uri)
                        val fw = store.get(store.keyOf(bytes)) ?: run {
                            fws++
                            store.add(bytes, c.name.substringBeforeLast('.'), "", null, if (c.name.contains("smk", true)) 1 else 0)
                        }
                        if (!store.inApp(fw)) store.setFav(fw, true)
                    }
                    c.name.endsWith(".fm1save", true) ->
                        runCatching { Store.readSnapshot(read(c.uri)) }.getOrNull()?.let {
                            runCatching { store.firmwareFor(it) }
                            if (store.putSnapshot(it)) snaps++
                        }
                }
            }
        }
        return Result(fws, saves, snaps, notes)
    }

    /** The folder's sounds for [fw]; the phone's, when they differ, kept first as a snapshot. */
    private fun restoreSave(fw: Store.Firmware, rec: ByteArray): Boolean {
        val now = store.save(fw)
        if (now != null && now.contentEquals(rec)) return false
        if (now != null && now.isNotEmpty()) {
            val stamp = SimpleDateFormat("d/M HH:mm", Locale.ITALY).format(Date())
            store.addSnapshot(fw, "Prima del ripristino $stamp", now)
        }
        store.writeSave(fw, rec)
        return true
    }

    private fun read(uri: Uri): ByteArray = cr.openInputStream(uri)?.use { it.readBytes() } ?: error("non riesco a leggere il file")

    // ---------------------------------------------------------------- the folder itself

    private class Child(val uri: Uri, val id: String, val name: String, val dir: Boolean)

    private class Entry(val key: String, val name: String, val version: String, val board: Int, val catalog: String?,
                        val file: String?, val save: String?, val saveSha: String?) {
        fun fw() = Store.Firmware(key, name, version, catalog, board)
    }

    private class Snap(val file: String, val key: String, val created: Long, val name: String)

    /** One folder (the tree's root, or [docId] in it): its files and index, changed in memory, then written. */
    private inner class Folder(val tree: Uri, docId: String = DocumentsContract.getTreeDocumentId(tree)) {
        val dir: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        val children: MutableList<Child> = list(docId)
        val index: JSONObject? = children.firstOrNull { it.name == INDEX }?.let { c ->
            runCatching { JSONObject(String(read(c.uri), Charsets.UTF_8)) }.getOrNull()
        }
        private val fws = ArrayList<Entry>()
        private val snaps = ArrayList<Snap>()
        private var dirty = false

        init {
            val list = index?.optJSONArray("firmwares") ?: JSONArray()
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                fws.add(Entry(o.getString("key"), o.optString("name"), o.optString("version"), o.optInt("board", 0),
                    o.optString("catalog").ifEmpty { null }, o.optString("file").ifEmpty { null },
                    o.optString("save").ifEmpty { null }, o.optString("save_sha").ifEmpty { null }))
            }
            val sl = index?.optJSONArray("snapshots") ?: JSONArray()
            for (i in 0 until sl.length()) {
                // (an earlier build's index lists file names only)
                val o = sl.optJSONObject(i)
                if (o != null) snaps.add(Snap(o.getString("file"), o.getString("key"), o.optLong("created"), o.optString("name")))
                else snaps.add(Snap(sl.getString(i), "", 0, ""))
            }
            if (snaps.any { it.key.isEmpty() }) {
                // read the old entries' heads to know them
                val known = snaps.mapNotNull { s ->
                    if (s.key.isNotEmpty()) s else child(s.file)?.let { c ->
                        runCatching { Store.readSnapshot(read(c.uri)).head }.getOrNull()?.let { Snap(s.file, it.key, it.created, it.name) }
                    }
                }
                snaps.clear()
                snaps.addAll(known)
            }
        }

        /** The firmwares listed: the favourites (with a package here), or all ([all]: an old backup). */
        fun favourites(all: Boolean = false): List<Entry> = fws.filter { all || it.file != null }
        fun snapshots(): List<Snap> = snaps.toList()
        fun child(name: String?): Child? = name?.let { n -> children.firstOrNull { it.name == n && !it.dir } }

        private fun list(id: String): MutableList<Child> {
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

        private fun freeName(base: String, ext: String): String {
            val clean = base.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(80).ifEmpty { "firmware" }
            var n = "$clean.$ext"
            var i = 2
            while (children.any { it.name.equals(n, true) }) n = "$clean ($i).$ext".also { i++ }
            return n
        }

        /** Write [bytes] as [name] (made, or replaced in place); returns the name it has (a provider may change it). */
        private fun write(name: String, bytes: ByteArray, mime: String = BIN): String {
            var made = name
            val uri = child(name)?.uri ?: DocumentsContract.createDocument(cr, dir, mime, name)?.also { u ->
                made = runCatching {
                    cr.query(u, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { q -> if (q.moveToFirst()) q.getString(0) else null }
                }.getOrNull() ?: name
                children.add(Child(u, DocumentsContract.getDocumentId(u), made, false))
            } ?: error("non riesco a scrivere $name nella cartella")
            cr.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("non riesco a scrivere $name")
            return made
        }

        private fun delete(name: String?) {
            val c = child(name) ?: return
            runCatching { DocumentsContract.deleteDocument(cr, c.uri) }
            children.remove(c)
        }

        private fun label(fw: Store.Firmware) = fw.name + if (fw.version.isNotEmpty()) " ${fw.version}" else ""

        private fun entryFor(fw: Store.Firmware): Entry =
            fws.firstOrNull { it.key == fw.key } ?: Entry(fw.key, fw.name, fw.version, fw.board, fw.catalog, null, null, null).also { fws.add(it) }

        private fun replace(old: Entry, file: String? = old.file, save: String? = old.save, sha: String? = old.saveSha) {
            fws[fws.indexOf(old)] = Entry(old.key, old.name, old.version, old.board, old.catalog, file, save, sha)
            dirty = true
        }

        /** [fw]'s package here, unless it is. True when written. */
        fun putFirmware(fw: Store.Firmware): Boolean {
            val e = entryFor(fw)
            if (e.file != null && child(e.file) != null) return false
            replace(e, file = write(freeName(label(fw), "fwsc"), store.bytes(fw)))
            return true
        }

        /** [fw]'s sounds here, when they changed. True when written. */
        fun putSave(fw: Store.Firmware): Boolean {
            val rec = store.save(fw) ?: return false
            val sha = sha(rec)
            val e = entryFor(fw)
            if (e.saveSha == sha && child(e.save) != null) return false
            val name = e.save?.takeIf { child(it) != null } ?: freeName(label(fw), "flash")
            replace(e, save = write(name, rec), sha = sha)
            return true
        }

        /** A favourite out: its package and sounds deleted. */
        fun drop(e: Entry) {
            delete(e.file)
            delete(e.save)
            fws.removeAll { it.key == e.key }
            dirty = true
        }

        fun putSnapshot(s: Store.Snapshot): Boolean {
            if (snaps.any { it.key == s.key && it.created == s.created && it.name == s.name && child(it.file) != null }) return false
            // (with its firmware inside: it can come back even once that build has left the phone)
            val name = write(freeName("${s.firmware} - ${s.name}", "fm1save"), store.exportBytes(s))
            snaps.add(Snap(name, s.key, s.created, s.name))
            dirty = true
            return true
        }

        fun dropSnapshot(key: String, created: Long, name: String): Boolean {
            val s = snaps.firstOrNull { it.key == key && it.created == created && it.name == name } ?: return false
            delete(s.file)
            snaps.remove(s)
            dirty = true
            return true
        }

        fun writeIndex() {
            if (!dirty && index != null) return
            val list = JSONArray()
            for (e in fws) {
                val o = JSONObject().put("key", e.key).put("name", e.name).put("version", e.version).put("board", e.board)
                e.catalog?.let { o.put("catalog", it) }
                e.file?.let { o.put("file", it) }
                e.save?.let { o.put("save", it) }
                e.saveSha?.let { o.put("save_sha", it) }
                list.put(o)
            }
            val sl = JSONArray()
            for (s in snaps) sl.put(JSONObject().put("file", s.file).put("key", s.key).put("created", s.created).put("name", s.name))
            val j = JSONObject().put("format", "fm1rm-backup").put("version", 2).put("updated", System.currentTimeMillis())
                .put("firmwares", list).put("snapshots", sl)
            write(INDEX, j.toString(1).toByteArray(), "application/json")
            dirty = false
        }
    }

    companion object {
        const val INDEX = "fm1rm-backup.json"
        private const val BIN = "application/octet-stream"

        /** Asks the user for the folder: give the result to [link]. */
        fun linkIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)

        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }.take(32)
    }
}
