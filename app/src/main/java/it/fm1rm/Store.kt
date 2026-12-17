package it.fm1rm

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * The firmware packages the app holds and their saves, in its private storage:
 * `packages/<key>.fwsc` (+ `<key>.name`) and `saves/<key>.flash`, where the key is the start of
 * the package's SHA-256. Each exact package keeps its own save, as on the emulator's web page,
 * and a save is the page's format (flash offset + 4 KiB sector records).
 */
class Store(private val context: Context) {
    data class Firmware(val key: String, val name: String)

    private val packages = File(context.filesDir, "packages").apply { mkdirs() }
    private val saves = File(context.filesDir, "saves").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("fm1rm", Context.MODE_PRIVATE)

    private fun keyOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)

    /** Keep a package (from a file or a download) and return it. */
    fun add(bytes: ByteArray, name: String): Firmware {
        val key = keyOf(bytes)
        val f = File(packages, "$key.fwsc")
        if (!f.exists()) writeAtomic(f, bytes)
        File(packages, "$key.name").writeText(name)
        return Firmware(key, name)
    }

    /** M-VAVE's V15, carried in the app. */
    fun stock(): Firmware {
        val known = prefs.getString("stock_key", null)
        if (known != null && File(packages, "$known.fwsc").exists()) return Firmware(known, STOCK_NAME)
        val bytes = context.assets.open("firmware/FM-1_015.fwsc").use { it.readBytes() }
        val fw = add(bytes, STOCK_NAME)
        prefs.edit().putString("stock_key", fw.key).apply()
        return fw
    }

    fun bytes(fw: Firmware): ByteArray = File(packages, "${fw.key}.fwsc").readBytes()

    fun exists(fw: Firmware) = File(packages, "${fw.key}.fwsc").exists()

    fun save(fw: Firmware): ByteArray? = File(saves, "${fw.key}.flash").takeIf { it.exists() }?.readBytes()

    fun writeSave(fw: Firmware, records: ByteArray) {
        val f = File(saves, "${fw.key}.flash")
        if (records.isEmpty()) f.delete() else writeAtomic(f, records)
    }

    var current: Firmware?
        get() {
            val key = prefs.getString("current_key", null) ?: return null
            val name = File(packages, "$key.name").takeIf { it.exists() }?.readText() ?: key
            return Firmware(key, name).takeIf { exists(it) }
        }
        set(fw) {
            prefs.edit().putString("current_key", fw?.key).apply()
        }

    var theme: Int
        get() = prefs.getInt("theme", 0)
        set(v) = prefs.edit().putInt("theme", v).apply()

    var showStatus: Boolean
        get() = prefs.getBoolean("show_status", true)
        set(v) = prefs.edit().putBoolean("show_status", v).apply()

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
    }
}
