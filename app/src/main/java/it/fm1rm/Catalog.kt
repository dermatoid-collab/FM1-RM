package it.fm1rm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The firmware library.
 *
 * FM-1: the official list, The Firmware Hub's catalog.json (CC BY 4.0, read at most once a day as
 * its rules ask), joined with what fm1-emu's catalog knows from running each firmware in the
 * emulator (which ones it has tested, which it holds back and why, the screen shots) and the few
 * firmwares only fm1-emu lists. Packages come from each maker's own release, checked against the
 * Hub's SHA-256, never from the Hub.
 *
 * SMK-37: fm1-emu's list of genkigenki's ports (the Hub lists SMK-37 firmwares only as links to
 * their makers' installers).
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
        /** the maker's page (its repository) */
        val repo: String,
        /** where the package can come from, tried in order */
        val sources: List<Source>,
        /** the Hub's SHA-256 for the package, when it lists it */
        val sha256: String?,
        /** M-VAVE's own firmware, the user's copy from M-VAVE's link */
        val byo: Boolean,
        /** the maker's install page */
        val installer: String?,
        val beta: Boolean,
        /** fm1-emu runs it (it is in fm1-emu's list) */
        val tested: Boolean,
        /** fm1-emu holds it back: why */
        val problem: String?,
        val shot: String?,
        val installs: Int,
    ) {
        val key: String get() = (if (board == 1) "smk37:" else "fm1:") + id
        val downloadable: Boolean get() = sources.isNotEmpty()
        fun matches(q: String) = q.isBlank() || listOf(name, author, about, id).any { it.contains(q, ignoreCase = true) }
    }

    /**
     * A place to download a package from. [githubTag]: a release whose .fwsc asset is looked up.
     * [page]: the maker's own release page, whose .fwsc links are tried (only with the Hub's SHA-256).
     */
    data class Source(val url: String, val accept: String? = null, val githubTag: Boolean = false, val page: Boolean = false)

    private val dir = File(context.filesDir, "catalog").apply { mkdirs() }

    private fun file(name: String) = File(dir, name)

    private fun read(name: String): String? = file(name).takeIf { it.exists() }?.readText()

    /** The library as last fetched (empty before the first time). */
    fun cached(board: Int): List<Entry> = runCatching { build(board) }.getOrDefault(emptyList())

    /**
     * Fetch what is due and rebuild. The Hub's list at most once a day ([force] or not: its rule),
     * fm1-emu's when [force] or a day old. Throws when nothing could be had at all.
     */
    fun refresh(board: Int, force: Boolean): List<Entry> {
        val errors = mutableListOf<String>()
        fun get(name: String, url: String, maxAgeH: Int) {
            val f = file(name)
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < maxAgeH * 3600_000L) return
            try {
                val text = String(fetch(url, 8 shl 20), Charsets.UTF_8)
                JSONObject(text) // (valid before it replaces the last one)
                f.writeText(text)
            } catch (e: Exception) {
                errors += "${URL(url).host}: ${e.message}"
            }
        }
        if (board == 0) {
            get(HUB_FILE, HUB_CATALOG, 23)
            get(EMU_FM1_FILE, EMU_BASE + "firmwares.json", if (force) 0 else 23)
        } else {
            get(EMU_SMK_FILE, EMU_BASE + "smk37/firmwares.json", if (force) 0 else 23)
        }
        val list = build(board)
        if (list.isEmpty() && errors.isNotEmpty()) throw IOException(errors.joinToString("; "))
        return list
    }

    /** When the Hub's list was last read (ms ago, -1: never). */
    fun hubAge(): Long = file(HUB_FILE).let { if (it.exists()) System.currentTimeMillis() - it.lastModified() else -1 }

    private fun build(board: Int): List<Entry> = if (board == 1) smk() else fm1()

    private fun JSONObject.s(k: String) = if (isNull(k)) "" else optString(k, "")

    private fun fm1(): List<Entry> {
        val emu = read(EMU_FM1_FILE)?.let { JSONObject(it) }
        val emuList = emu?.optJSONArray("firmwares") ?: JSONArray()
        val skipped = emu?.optJSONObject("skipped")
        // fm1-emu's entries by the Hub's id
        val byHub = HashMap<String, JSONObject>()
        for (i in 0 until emuList.length()) emuList.getJSONObject(i).let { o -> o.s("hub").takeIf { it.isNotEmpty() }?.let { byHub[it] = o } }

        val out = ArrayList<Entry>()
        val hub = read(HUB_FILE)?.let { JSONObject(it) }
        val hubList = hub?.optJSONArray("firmwares") ?: JSONArray()
        for (i in 0 until hubList.length()) {
            val o = hubList.getJSONObject(i)
            val devices = o.optJSONArray("devices")
            if (devices != null && (0 until devices.length()).none { devices.getString(it) == "m-vave-fm-1" }) continue
            val id = o.s("id")
            val emuEntry = byHub[id]
            val repoSlug = o.s("repo")
            val pkg = o.s("pkg")
            val tag = o.s("tag")
            val sources = ArrayList<Source>()
            if (pkg.startsWith("http") && !pkg.contains("thefirmwarehub.com")) sources += Source(pkg)
            if (repoSlug.isNotEmpty() && tag.isNotEmpty()) {
                val name = pkg.substringAfterLast('/')
                if (name.endsWith(".fwsc")) sources += Source("https://github.com/$repoSlug/releases/download/$tag/$name")
            }
            val asset = o.s("asset").substringBefore(' ')
            if (repoSlug.isNotEmpty() && asset.isNotEmpty()) {
                sources += Source("https://api.github.com/repos/$repoSlug/releases/assets/$asset", accept = "application/octet-stream")
            }
            if (repoSlug.isNotEmpty() && tag.isNotEmpty()) {
                sources += Source("https://api.github.com/repos/$repoSlug/releases/tags/$tag", githubTag = true)
            }
            // no release asset: the maker's own release page, when it links the package (InfeKt)
            val sha = o.s("sha256")
            val page = o.s("release").ifEmpty { o.s("site") }
            if (sha.isNotEmpty() && page.startsWith("https://") && "github.com" !in URL(page).host && "thefirmwarehub.com" !in page) {
                sources += Source(page, page = true)
            }
            val card = o.s("card")
            val shot = emuEntry?.let { EMU_BASE + "shots/${it.s("id")}.webp" }
                ?: card.takeIf { it.isNotEmpty() }?.let { if (it.startsWith("http")) it else HUB + it }
            out += Entry(
                board = 0,
                id = emuEntry?.s("id") ?: id,
                name = o.s("name"),
                version = o.s("version"),
                author = o.s("author"),
                license = o.s("lic").ifEmpty { emuEntry?.s("license").orEmpty() },
                about = emuEntry?.s("about")?.ifEmpty { null } ?: o.s("what"),
                repo = if (repoSlug.isNotEmpty()) "https://github.com/$repoSlug" else o.s("site"),
                sources = sources,
                sha256 = o.s("sha256").ifEmpty { null },
                byo = false,
                installer = o.s("install").ifEmpty { o.s("site") }.ifEmpty { null },
                beta = o.optBoolean("beta", false),
                tested = emuEntry != null,
                problem = skipped?.optString(id)?.ifEmpty { null },
                shot = shot,
                installs = o.optInt("installs", 0),
            )
        }
        // fm1-emu's own: what the Hub does not list (M-VAVE's own, and a few more)
        for (i in 0 until emuList.length()) {
            val o = emuList.getJSONObject(i)
            if (o.s("hub").isNotEmpty()) continue
            val pkg = o.s("package").ifEmpty { o.s("download") }
            out += Entry(
                0, o.s("id"), o.s("name"), o.s("version"), o.s("author"), o.s("license"), o.s("about"), o.s("repo"),
                if (pkg.isNotEmpty()) listOf(Source(pkg)) else emptyList(),
                null, o.optBoolean("byo", false), o.s("installer").ifEmpty { null },
                beta = false, tested = true, problem = null,
                shot = EMU_BASE + "shots/${o.s("id")}.webp",
                installs = if (o.s("id") == "mvave-v15") Int.MAX_VALUE else 0,
            )
        }
        // SHRUB (Xfer Records): free, not on the Hub. Downloaded from its maker's site when chosen,
        // never shipped in the APK (all rights reserved); no fixed SHA-256, the site has the latest.
        if (out.none { it.id.contains("shrub", ignoreCase = true) }) out += Entry(
            0, "shrub", "SHRUB", "", "Steve Duda (Xfer Records)", "Gratuito, tutti i diritti riservati",
            "Synth a wavetable in stile Serum, con sequencer, basso e batteria. L'ultima versione dal sito " +
                "dell'autore. Al primo avvio c'è solo INIT: i preset arrivano dall'editor SHRUB (☰ → Editor SHRUB, " +
                "sperimentale); salvali poi con ☰ → Snapshot dei suoni.",
            SHRUB_SITE, listOf(Source(SHRUB_PACKAGE)), null, byo = false, installer = SHRUB_SITE + "editor/install",
            beta = false, tested = true, problem = null, shot = null, installs = Int.MAX_VALUE - 1,
        )
        // the most played first
        return out.sortedWith(compareByDescending<Entry> { it.installs }.thenBy { it.name.lowercase() })
    }

    private fun smk(): List<Entry> {
        val a = read(EMU_SMK_FILE)?.let { JSONObject(it).optJSONArray("firmwares") } ?: return emptyList()
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val pkg = o.s("package").ifEmpty { o.s("download") }
            Entry(
                1, o.s("id"), o.s("name"), o.s("version"), o.s("author"), o.s("license"), o.s("about"), o.s("repo"),
                if (pkg.isNotEmpty()) listOf(Source(pkg)) else emptyList(),
                null, o.optBoolean("byo", false), o.s("installer").ifEmpty { null },
                beta = false, tested = true, problem = null,
                shot = EMU_BASE + "smk37/shots/${o.s("id")}.webp",
                installs = 0,
            )
        }
    }

    /**
     * Download [e]'s package: each source in turn until one gives a package whose SHA-256 is the
     * Hub's (when the Hub lists one).
     */
    fun download(e: Entry, progress: (Int, Int) -> Unit, cancelled: () -> Boolean): ByteArray {
        val errors = ArrayList<String>()
        for (s in e.sources) {
            if (cancelled()) throw IOException("annullato")
            try {
                if (s.page) {
                    pageAsset(s.url, e, progress, cancelled, errors)?.let { return it }
                    continue
                }
                val url = if (s.githubTag) releaseAsset(s.url, e.sha256) else s.url
                val bytes = fetch(url, 16 shl 20, progress, cancelled, s.accept)
                val sha = e.sha256
                if (sha != null && sha256(bytes) != sha.lowercase()) {
                    errors += "${URL(url).host}: il file non corrisponde a quello verificato dal Hub"
                    continue
                }
                return bytes
            } catch (ex: Exception) {
                if (cancelled()) throw IOException("annullato")
                errors += "${URL(s.url).host}: ${ex.message}"
            }
        }
        throw IOException(if (errors.isEmpty()) "nessun pacchetto scaricabile" else errors.joinToString("\n"))
    }

    /**
     * The package linked from the maker's release page [page]: its .fwsc links (those naming
     * [e]'s version first), the first whose SHA-256 is the Hub's. Null when none is.
     */
    private fun pageAsset(page: String, e: Entry, progress: (Int, Int) -> Unit, cancelled: () -> Boolean, errors: MutableList<String>): ByteArray? {
        val sha = e.sha256?.lowercase() ?: return null
        val html = String(fetch(page, 2 shl 20), Charsets.UTF_8)
        val links = Regex("""href\s*=\s*["']([^"'#?]+\.fwsc)["']""", RegexOption.IGNORE_CASE).findAll(html)
            .map { URL(URL(page), it.groupValues[1]).toString() }.distinct()
            .sortedByDescending { e.version.isNotEmpty() && it.contains(e.version) }.take(4).toList()
        if (links.isEmpty()) {
            errors += "${URL(page).host}: la pagina dell'autore non ha un link al pacchetto"
            return null
        }
        for (url in links) {
            if (cancelled()) throw IOException("annullato")
            val bytes = fetch(url, 16 shl 20, progress, cancelled)
            if (sha256(bytes) == sha) return bytes
            errors += "${URL(url).host}: il file non corrisponde a quello verificato dal Hub"
        }
        return null
    }

    /** A GitHub release's .fwsc asset (the one with [sha], or the only one). */
    private fun releaseAsset(api: String, sha: String?): String {
        val rel = JSONObject(String(fetch(api, 4 shl 20, accept = "application/vnd.github+json"), Charsets.UTF_8))
        val assets = rel.getJSONArray("assets")
        val fwsc = (0 until assets.length()).map { assets.getJSONObject(it) }.filter { it.optString("name").endsWith(".fwsc") }
        val pick = fwsc.firstOrNull { sha != null && it.optString("digest") == "sha256:${sha.lowercase()}" }
            ?: fwsc.singleOrNull()
            ?: throw IOException("nella release non trovo il pacchetto")
        return pick.getString("browser_download_url")
    }

    companion object {
        const val HUB = "https://thefirmwarehub.com/"
        const val SHRUB_SITE = "https://shrub.audio/"
        const val SHRUB_PACKAGE = SHRUB_SITE + "editor/firmware/SHRUB.fwsc"
        const val HUB_CATALOG = HUB + "catalog.json"
        const val EMU_BASE = "https://joakimeriksson.github.io/fm1-emu/"
        private const val HUB_FILE = "hub.json"
        private const val EMU_FM1_FILE = "emu-fm1.json"
        private const val EMU_SMK_FILE = "emu-smk37.json"
        /** who we are, as the Hub asks of the apps that read its list */
        const val USER_AGENT = "FM1-RM/0.3 (Android FM-1 / SMK-37 emulator app)"

        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /** GET [url] (redirects followed), at most [max] bytes; [progress] in bytes so far. */
        fun fetch(
            url: String,
            max: Int,
            progress: (Int, Int) -> Unit = { _, _ -> },
            cancelled: () -> Boolean = { false },
            accept: String? = null,
        ): ByteArray {
            var u = URL(url)
            repeat(8) {
                val c = u.openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", USER_AGENT)
                // (only to the host it was meant for: a redirect to a download host goes without it)
                if (accept != null && u.host == URL(url).host) c.setRequestProperty("Accept", accept)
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
