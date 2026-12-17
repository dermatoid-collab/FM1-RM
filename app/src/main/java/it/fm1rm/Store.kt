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

    private fun keyOf(bytes: ByteArray): String =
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
     * The firmwares the APK carries (assets/bundled/bundled.json): known to the store from the
     * first start, read from the APK when played (no copy).
     */
    fun registerBundled() {
        val list = runCatching {
            JSONObject(context.assets.open("bundled/bundled.json").bufferedReader().readText()).getJSONArray("firmwares")
        }.getOrNull() ?: return
        val edit = prefs.edit()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val key = o.getString("sha256").lowercase().take(16)
            val id = o.getString("id")
            val board = if (o.optString("board") == "smk37") 1 else 0
            val catalog = (if (board == 1) "smk37:" else "fm1:") + id
            val fw = Firmware(key, o.getString("name"), o.optString("version"), catalog, board, "bundled/$id.fwsc")
            if (get(key)?.asset == null) writeMeta(fw)
            edit.putString("cat:${fw.catalog}", key)
        }
        edit.apply()
    }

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

    /** The first SMK-37 firmware the APK carries (when M-VAVE's own cannot be had). */
    fun bundledSmk(): Firmware? = all().firstOrNull { it.board == 1 && it.asset != null }

    /** InfeKt's factory sounds were tried (installed, or offered and failed) for package [key]. */
    fun infektTried(key: String) = prefs.getBoolean("infekt_tried:$key", false)
    fun setInfektTried(key: String) = prefs.edit().putBoolean("infekt_tried:$key", true).apply()

    var theme: Int
        get() = prefs.getInt("theme", 0)
        set(v) = prefs.edit().putInt("theme", v).apply()

    var showStatus: Boolean
        get() = prefs.getBoolean("show_status", true)
        set(v) = prefs.edit().putBoolean("show_status", v).apply()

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
