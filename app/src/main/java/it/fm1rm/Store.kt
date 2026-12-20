package it.fm1rm

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * The firmware packages the app holds and their saves, in its private storage:
 * `packages/<key>.fwsc` (+ `<key>.json`, what it is) and `saves/<key>.flash`, where the key is
 * the start of the package's SHA-256. Each exact package keeps its own save, as on the
 * emulator's web page, and a save is the page's format (flash offset + 4 KiB sector records).
 */
class Store(private val context: Context) {
    /** A package on the phone. [catalog]: its library entry ("fm1:<id>" / "smk37:<id>"), if any. */
    data class Firmware(
        val key: String,
        val name: String,
        val version: String = "",
        val catalog: String? = null,
        val board: Int = 0,
        /** carried in the APK (assets/bundled/<file>): it cannot be deleted */
        val asset: String? = null,
    )

    private val packages = File(context.filesDir, "packages").apply { mkdirs() }
    private val saves = File(context.filesDir, "saves").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("fm1rm", Context.MODE_PRIVATE)

    fun keyOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)

    /** Keep a package (from a file or a download) and return it. */
    fun add(bytes: ByteArray, name: String, version: String = "", catalog: String? = null, board: Int = 0): Firmware {
        val key = keyOf(bytes)
        val f = File(packages, "$key.fwsc")
        if (!f.exists()) writeAtomic(f, bytes)
        val fw = Firmware(key, name, version, catalog, board)
        writeMeta(fw)
        if (catalog != null) prefs.edit().putString("cat:$catalog", key).apply()
        return fw
    }

    private fun writeMeta(fw: Firmware) {
        val j = JSONObject()
            .put("name", fw.name)
            .put("version", fw.version)
            .put("board", fw.board)
        fw.catalog?.let { j.put("catalog", it) }
        fw.asset?.let { j.put("asset", it) }
        File(packages, "${fw.key}.json").writeText(j.toString())
    }

    /** What the package with [key] is, if the phone has it. */
    fun get(key: String): Firmware? {
        val meta = File(packages, "$key.json")
        val j = if (meta.exists()) runCatching { JSONObject(meta.readText()) }.getOrNull() else null
        val asset = j?.optString("asset")?.ifEmpty { null }
        if (asset == null && !File(packages, "$key.fwsc").exists()) return null
        if (j != null) {
            return Firmware(key, j.optString("name", key), j.optString("version"),
                j.optString("catalog").ifEmpty { null }, j.optInt("board", 0), asset)
        }
        val name = File(packages, "$key.name").takeIf { it.exists() }?.readText() ?: key
        return Firmware(key, name)
    }

    /** Every package on the phone, by name. */
    fun all(): List<Firmware> =
        packages.listFiles { f -> f.name.endsWith(".fwsc") || f.name.endsWith(".json") }.orEmpty()
            .map { it.name.substringBeforeLast('.') }.distinct()
            .mapNotNull { get(it) }
            .sortedBy { it.name.lowercase() }

    /**
     * The packages kept on the phone itself (downloaded from the library, opened from a file or
     * restored from a backup): all but those the APK carries and M-VAVE's V15.
     */
    /** True when [fw] comes with the app (carried in the APK, or M-VAVE's V15). */
    fun inApp(fw: Firmware): Boolean = fw.asset != null || fw.key == prefs.getString("stock_key", null)

    fun stored(): List<Firmware> {
        val stock = prefs.getString("stock_key", null)
        return all().filter { it.asset == null && it.key != stock }
    }

    /**
     * The APK carries M-VAVE's V15 only. Earlier builds carried more (assets/bundled): what the
     * phone still knows of those goes (their sounds and snapshots stay, for when they come back
     * from the library or the backup folder).
     */
    fun forgetBundled() {
        val stale = packages.listFiles { f -> f.name.endsWith(".json") }.orEmpty().filter { f ->
            runCatching { JSONObject(f.readText()).optString("asset").isNotEmpty() }.getOrDefault(false)
        }
        if (stale.isEmpty()) return
        val keys = stale.map { it.name.removeSuffix(".json") }.toSet()
        stale.forEach { it.delete() }
        val e = prefs.edit()
        for ((k, v) in prefs.all) if (k.startsWith("cat:") && v in keys) e.remove(k)
        if (prefs.getString("current_key", null) in keys) e.remove("current_key")
        for (b in 0..1) if (prefs.getString("last_board_$b", null) in keys) e.remove("last_board_$b")
        e.apply()
    }

    // ---------------------------------------------------------------- favourites

    private fun favKeys(): Set<String> = prefs.getStringSet("favs", null).orEmpty()

    /** ★: kept on the phone and in the backup folder. */
    fun isFav(fw: Firmware) = fw.key in favKeys()

    fun setFav(fw: Firmware, on: Boolean) {
        val s = favKeys().toMutableSet()
        if (on) s.add(fw.key) else s.remove(fw.key)
        prefs.edit().putStringSet("favs", s).apply()
    }

    /**
     * A firmware not starred stays on the phone only while it is the one in use: the others go
     * (their sounds and snapshots stay). [keep]: the one about to play.
     */
    fun pruneTemporary(keep: String?) {
        for (fw in all()) if (!inApp(fw) && !isFav(fw) && fw.key != keep) delete(fw)
    }

    /** The linked backup folder (a tree URI), see Backup. */
    var backupTree: String?
        get() = prefs.getString("backup_tree", null)
        set(v) = prefs.edit().putString("backup_tree", v).apply()

    /** The package downloaded for library entry [catalog], if the phone has it. */
    fun forCatalog(catalog: String): Firmware? = prefs.getString("cat:$catalog", null)?.let { get(it) }

    fun delete(fw: Firmware) {
        if (fw.asset != null) return
        File(packages, "${fw.key}.fwsc").delete()
        File(packages, "${fw.key}.json").delete()
        File(packages, "${fw.key}.name").delete()
        fw.catalog?.let { prefs.edit().remove("cat:$it").apply() }
        if (prefs.getString("current_key", null) == fw.key) current = null
    }

    /** M-VAVE's V15, carried in the app (the library's "mvave-v15"). */
    fun stock(): Firmware {
        prefs.getString("stock_key", null)?.let { k ->
            get(k)?.let {
                if (it.catalog != null) return it
                // (a package kept before the library existed: tie it to its entry)
                val fw = it.copy(name = STOCK_NAME, version = "V15", catalog = STOCK_CATALOG)
                writeMeta(fw)
                prefs.edit().putString("cat:$STOCK_CATALOG", k).apply()
                return fw
            }
        }
        val bytes = context.assets.open("firmware/FM-1_015.fwsc").use { it.readBytes() }
        val fw = add(bytes, STOCK_NAME, "V15", STOCK_CATALOG, 0)
        prefs.edit().putString("stock_key", fw.key).apply()
        return fw
    }

    fun bytes(fw: Firmware): ByteArray {
        val f = File(packages, "${fw.key}.fwsc")
        if (f.exists()) return f.readBytes()
        val asset = fw.asset ?: get(fw.key)?.asset ?: throw java.io.FileNotFoundException(fw.name)
        return context.assets.open(asset).use { it.readBytes() }
    }

    fun save(fw: Firmware): ByteArray? = File(saves, "${fw.key}.flash").takeIf { it.exists() }?.readBytes()

    fun writeSave(fw: Firmware, records: ByteArray) {
        val f = File(saves, "${fw.key}.flash")
        if (records.isEmpty()) f.delete() else writeAtomic(f, records)
    }

    // ---------------------------------------------------------------- snapshots

    /** A firmware's flash kept under a name: `snapshots/<key>/<file>.fm1save`. */
    data class Snapshot(val file: File, val name: String, val firmware: String, val key: String, val created: Long)

    private val snapshots = File(context.filesDir, "snapshots")

    /** Keep [records] (a save of [fw]) as a snapshot called [name]. */
    fun addSnapshot(fw: Firmware, name: String, records: ByteArray): Snapshot {
        val dir = File(snapshots, fw.key).apply { mkdirs() }
        val now = System.currentTimeMillis()
        val f = File(dir, "$now.fm1save")
        writeAtomic(f, snapshotBytes(fw, name, records, now))
        return Snapshot(f, name, fw.name, fw.key, now)
    }

    /** [fw]'s snapshots, the newest first. */
    fun snapshots(fw: Firmware): List<Snapshot> =
        File(snapshots, fw.key).listFiles { f -> f.name.endsWith(".fm1save") }.orEmpty()
            .mapNotNull { f -> runCatching { readSnapshot(f.readBytes()).head.copy(file = f) }.getOrNull() }
            .sortedByDescending { it.created }

    fun deleteSnapshot(s: Snapshot) = s.file.delete()

    /** Every snapshot kept, of every firmware (those deleted from the phone too). */
    fun allSnapshots(): List<Snapshot> =
        snapshots.listFiles { f -> f.isDirectory }.orEmpty().flatMap { dir ->
            dir.listFiles { f -> f.name.endsWith(".fm1save") }.orEmpty()
                .mapNotNull { f -> runCatching { readSnapshot(f.readBytes()).head.copy(file = f) }.getOrNull() }
        }

    /**
     * Keep a snapshot read from a file (a backup's) unless the phone has it already (the same
     * firmware, name and time). True when it was added.
     */
    fun putSnapshot(f: SnapshotFile): Boolean {
        val dir = File(snapshots, f.head.key)
        val have = dir.listFiles { x -> x.name.endsWith(".fm1save") }.orEmpty().any { x ->
            runCatching { readSnapshot(x.readBytes()).head }.getOrNull()?.let { it.created == f.head.created && it.name == f.head.name } == true
        }
        if (have) return false
        dir.mkdirs()
        var file = File(dir, "${f.head.created}.fm1save")
        var n = 1
        while (file.exists()) file = File(dir, "${f.head.created}-${n++}.fm1save")
        val fw = get(f.head.key) ?: Firmware(f.head.key, f.head.firmware, f.version, f.catalog, f.board)
        writeAtomic(file, snapshotBytes(fw, f.head.name, f.records, f.head.created))
        return true
    }

    fun renameSnapshot(s: Snapshot, name: String) {
        val records = readSnapshot(s.file.readBytes()).records
        val fw = get(s.key) ?: Firmware(s.key, s.firmware)
        writeAtomic(s.file, snapshotBytes(fw, name, records, s.created))
    }

    /**
     * [s] as a file to keep outside the app: the snapshot with its firmware package inside
     * (format 2), so that importing it needs nothing else; without the package (format 1) when
     * the phone no longer has it.
     */
    fun exportBytes(s: Snapshot): ByteArray {
        val records = readSnapshot(s.file.readBytes()).records
        val fw = get(s.key) ?: Firmware(s.key, s.firmware)
        val pkg = runCatching { bytes(fw) }.getOrNull() ?: return snapshotBytes(fw, s.name, records, s.created)
        val j = header(fw, s.name, s.created).put("version", fw.version).put("records", records.size).put("package", pkg.size)
        fw.catalog?.let { j.put("catalog", it) }
        return (MAGIC2 + j.toString() + "\n").toByteArray() + records + pkg
    }

    /**
     * The firmware of an imported snapshot: the phone's, else the one inside the file (format 2),
     * added to the store. Null when neither has it.
     */
    fun firmwareFor(f: SnapshotFile): Firmware? {
        get(f.head.key)?.let { return it }
        val pkg = f.pkg ?: return null
        require(keyOf(pkg) == f.head.key) { "il firmware nel file non corrisponde allo snapshot" }
        // (its library entry only if the phone has none for it yet: a newer version stays the one shown)
        val cat = f.catalog?.takeIf { forCatalog(it) == null }
        return add(pkg, f.head.firmware, f.version, cat, f.board)
    }

    var current: Firmware?
        get() = prefs.getString("current_key", null)?.let { get(it) }
        set(fw) {
            val e = prefs.edit().putString("current_key", fw?.key)
            if (fw != null) e.putString("last_board_${fw.board}", fw.key)
            e.apply()
        }

    /**
     * The firmware to play on [board] (0 FM-1, 1 SMK-37): the last one played there, else V15 for
     * the FM-1 and the first SMK-37 firmware the APK carries.
     */
    fun lastFor(board: Int): Firmware? {
        prefs.getString("last_board_$board", null)?.let { get(it) }?.takeIf { it.board == board }?.let { return it }
        if (board == 0) return stock()
        return forCatalog(SMK_STOCK_CATALOG)
    }


    /** InfeKt's factory sounds were tried (installed, or offered and failed) for package [key]. */
    fun infektTried(key: String) = prefs.getBoolean("infekt_tried:$key", false)
    fun setInfektTried(key: String) = prefs.edit().putBoolean("infekt_tried:$key", true).apply()

    var theme: Int
        get() = prefs.getInt("theme", 0)
        set(v) = prefs.edit().putInt("theme", v).apply()

    /** The FM-1's keyboard: 0 the original pills, 1 piano keys. */
    var keyStyle: Int
        get() = prefs.getInt("key_style", 0)
        set(v) = prefs.edit().putInt("key_style", v).apply()

    /** How a finger turns the knobs: 0 auto, 1 up / down only, 2 around the centre only. */
    var knobMode: Int
        get() = prefs.getInt("knob_mode", 0)
        set(v) = prefs.edit().putInt("knob_mode", v).apply()

    /** FM-1: the controller (CC) the mod slider sends; 1 the mod wheel. */
    var modCc: Int
        get() = prefs.getInt("mod_cc", 1)
        set(v) = prefs.edit().putInt("mod_cc", v).apply()

    var showStatus: Boolean
        get() = prefs.getBoolean("show_status", false)
        set(v) = prefs.edit().putBoolean("show_status", v).apply()

    /** The last address typed for a web editor. */
    var editorUrl: String
        get() = prefs.getString("editor_url", null) ?: "https://shrub.audio/editor/"
        set(v) = prefs.edit().putString("editor_url", v).apply()

    /** The library's last tab (0 FM-1, 1 SMK-37, 2 on the phone). */
    var libraryTab: Int
        get() = prefs.getInt("library_tab", 0)
        set(v) = prefs.edit().putInt("library_tab", v).apply()

    private fun writeAtomic(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    companion object {
        /**
         * A snapshot file (.fm1save): the line `FM1RM-SAVE 1`, a line of JSON (name, firmware's
         * name and key, board, when), then the flash save records (the emulator's web page format).
         */
        private const val MAGIC = "FM1RM-SAVE 1\n"
        /**
         * Format 2 (an exported snapshot): the line `FM1RM-SAVE 2`, the JSON line with also the
         * firmware's version, library entry and the two lengths (`records`, `package`), then the
         * records, then the firmware package (.fwsc) itself.
         */
        private const val MAGIC2 = "FM1RM-SAVE 2\n"

        private fun header(fw: Firmware, name: String, created: Long): JSONObject =
            JSONObject().put("name", name).put("firmware", fw.name).put("key", fw.key)
                .put("board", fw.board).put("created", created)

        fun snapshotBytes(fw: Firmware, name: String, records: ByteArray, created: Long): ByteArray =
            (MAGIC + header(fw, name, created).toString() + "\n").toByteArray() + records

        /** What a .fm1save holds: [pkg] the firmware package, in an exported one (format 2). */
        class SnapshotFile(val head: Snapshot, val records: ByteArray, val pkg: ByteArray?,
                           val version: String, val catalog: String?, val board: Int)

        /** A snapshot file's contents; throws if it is not one. */
        fun readSnapshot(bytes: ByteArray): SnapshotFile {
            val starts = { m: String -> m.toByteArray().let { b -> bytes.size > b.size && bytes.copyOfRange(0, b.size).contentEquals(b) } }
            val v2 = starts(MAGIC2)
            require(v2 || starts(MAGIC)) { "non è uno snapshot FM1-RM (.fm1save)" }
            val m = MAGIC.length
            val nl = (m until bytes.size).firstOrNull { bytes[it] == '\n'.code.toByte() } ?: error("snapshot rovinato")
            val j = JSONObject(String(bytes, m, nl - m, Charsets.UTF_8))
            val head = Snapshot(File(""), j.optString("name"), j.optString("firmware"), j.getString("key"), j.optLong("created"))
            val body = nl + 1
            val (records, pkg) = if (v2) {
                val n = j.getInt("records")
                val p = j.getInt("package")
                require(n >= 0 && p >= 0 && body.toLong() + n + p == bytes.size.toLong()) { "snapshot rovinato" }
                bytes.copyOfRange(body, body + n) to bytes.copyOfRange(body + n, body + n + p)
            } else bytes.copyOfRange(body, bytes.size) to null
            require(records.size % (4096 + 4) == 0) { "snapshot rovinato" }
            return SnapshotFile(head, records, pkg, j.optString("version"), j.optString("catalog").ifEmpty { null }, j.optInt("board", 0))
        }

        /** Two builds of one firmware: the same library entry, or (from files) the same name. */
        fun sameFirmware(a: Firmware, b: Firmware): Boolean =
            a.board == b.board && if (a.catalog != null || b.catalog != null) a.catalog == b.catalog else a.name.equals(b.name, true)

        const val STOCK_NAME = "M-VAVE FM-1 V15"
        const val STOCK_CATALOG = "fm1:mvave-v15"

        /**
         * M-VAVE's SMK-37 Pro firmware 016. Its license is M-VAVE's own, so the APK does not
         * carry it: the app downloads it from M-VAVE's own server, once, and checks it.
         */
        const val SMK_STOCK_NAME = "M-VAVE SMK-37 Pro 016"
        const val SMK_STOCK_CATALOG = "smk37:stock"
        const val SMK_STOCK_URL = "https://yms-file-store.oss-cn-hongkong.aliyuncs.com/software/firmware/SMK-37Pro/SMK-37%20Pro_016.fwsc"
        const val SMK_STOCK_SHA = "2d98ce72530e71d617384963423820536f094501299e2cfec0a8d3c3fb6bcfb0"
    }
}
