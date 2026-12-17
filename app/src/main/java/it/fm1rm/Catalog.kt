package it.fm1rm

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The firmware library: the catalogs fm1-emu publishes with its web page, one for the FM-1
 * (the FM-1 Firmware Hub's list and Eriksson's own) and one for the SMK-37 (genkigenki's
 * ports). Fetched fresh when the library opens, kept for offline use. Packages are downloaded
 * from each author's own site, as the web page does.
 */
class Catalog(context: Context) {
    data class Entry(
        val board: Int,
        val id: String,
        val name: String,
        val version: String,
        val author: String,
        val license: String,
        val about: String,
        val repo: String,
        /** the package (.fwsc) to download, if there is one */
        val pkg: String?,
        /** M-VAVE's own firmware: the user's copy, from M-VAVE's download link */
        val byo: Boolean,
        val download: String?,
        /** the author's install page, for firmwares without a package */
        val installer: String?,
    ) {
        val key: String get() = (if (board == 1) "smk37:" else "fm1:") + id
        val shot: String get() = base(board) + "shots/$id.webp"
        /** where its package comes from, if it can be downloaded */
        val source: String? get() = pkg ?: download
        fun matches(q: String) = q.isBlank() || listOf(name, author, about, id).any { it.contains(q, ignoreCase = true) }
    }

    private val dir = File(context.filesDir, "catalog").apply { mkdirs() }

    /** The catalog as last fetched (empty before the first time). */
    fun cached(board: Int): List<Entry> =
        runCatching { parse(board, File(dir, "$board.json").readText()) }.getOrDefault(emptyList())

    /** Fetch the catalog from the web, keep it, return it. Throws on a network failure. */
    fun refresh(board: Int): List<Entry> {
        val text = String(fetch(base(board) + "firmwares.json", 8 shl 20), Charsets.UTF_8)
        val entries = parse(board, text)
        File(dir, "$board.json").writeText(text)
        return entries
    }

    fun age(board: Int): Long = File(dir, "$board.json").let { if (it.exists()) System.currentTimeMillis() - it.lastModified() else -1 }

    private fun parse(board: Int, text: String): List<Entry> {
        val a = JSONObject(text).getJSONArray("firmwares")
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            fun s(k: String) = o.optString(k, "")
            Entry(
                board, s("id"), s("name"), s("version"), s("author"), s("license"), s("about"), s("repo"),
                s("package").ifEmpty { null },
                o.optBoolean("byo", false),
                s("download").ifEmpty { null },
                s("installer").ifEmpty { null },
            )
        }
    }

    companion object {
        fun base(board: Int) =
            if (board == 1) "https://joakimeriksson.github.io/fm1-emu/smk37/" else "https://joakimeriksson.github.io/fm1-emu/"

        /** GET [url] (redirects followed), at most [max] bytes; [progress] in bytes so far. */
        fun fetch(url: String, max: Int, progress: (Int, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }): ByteArray {
            var u = URL(url)
            repeat(6) {
                val c = u.openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "FM1-RM")
                try {
                    val code = c.responseCode
                    if (code in 300..399) {
                        u = URL(u, c.getHeaderField("Location") ?: throw IOException("redirect senza destinazione"))
                        return@repeat
                    }
                    if (code != 200) throw IOException("HTTP $code")
                    val total = c.contentLength
                    if (total > max) throw IOException("file troppo grande")
                    val out = ByteArrayOutputStream(if (total > 0) total else 65536)
                    c.inputStream.use { inp ->
                        val buf = ByteArray(32768)
                        while (true) {
                            if (cancelled()) throw IOException("annullato")
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > max) throw IOException("file troppo grande")
                            progress(out.size(), total)
                        }
                    }
                    return out.toByteArray()
                } finally {
                    c.disconnect()
                }
            }
            throw IOException("troppi redirect")
        }
    }
}
