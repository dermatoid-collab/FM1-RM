package it.fm1rm

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * InfeKt-FM1's sounds: its factory banks A and B and Sete's nine wavetables, and any Virus /
 * InfeKt patches from files. The firmware file carries none of them: on a real FM-1 its
 * installer page sends them over USB. Here the emulator does the same (native infekt.rs), on a
 * machine of its own with a USB cable, and the flash it ends with becomes the firmware's save.
 *
 * The banks and waves are InfeKt's makers' (with their sound designers' permission to go with
 * InfeKt), so the app does not carry them: it downloads InfeKt's own installer package from its
 * site, once, or takes the one the user has (the same .zip, from a file).
 */
class InfeKt(private val context: Context) {
    sealed class Job {
        /** [bank] 0..5 = A..F, or null: where each sound's own bank byte says; [slot] 0xFF: on from the last file */
        class Bank(val bank: Int?, val slot: Int, val file: ByteArray) : Job()
        class Wave(val slot: Int, val name: String, val wav: ByteArray) : Job()
    }

    private val dir = File(context.filesDir, "infekt").apply { mkdirs() }
    private val zipFile = File(dir, ZIP_NAME)

    fun haveZip() = zipFile.exists()

    /** The installer package: the one kept, else downloaded from InfeKt's site and checked. */
    fun factoryZip(progress: (Int, Int) -> Unit): ByteArray {
        if (zipFile.exists()) return zipFile.readBytes()
        val bytes = Catalog.fetch(ZIP_URL, 16 shl 20, progress)
        if (Catalog.sha256(bytes) != ZIP_SHA) throw IOException("il pacchetto scaricato non è quello atteso")
        File(dir, "$ZIP_NAME.tmp").apply { writeBytes(bytes); renameTo(zipFile) }
        return bytes
    }

    /**
     * An InfeKt installer package (any version): its factory banks (banks/ *.syx, each sound
     * into the bank its file names) and the wavetables in its installer page.
     */
    fun jobsFromZip(zip: ByteArray): List<Job> {
        val jobs = ArrayList<Job>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                when {
                    e.isDirectory -> {}
                    ("/" + e.name).contains("/banks/") && name.endsWith(".syx", true) -> jobs += Job.Bank(null, 0, z.readBytes())
                    name.equals("infekt-fm1.html", true) -> jobs += wavesOfPage(String(z.readBytes(), Charsets.UTF_8))
                }
            }
        }
        if (jobs.none { it is Job.Bank }) throw IOException("nel .zip non ci sono i banchi di InfeKt (cartella banks)")
        // (bank A before bank B: the file names say which)
        return jobs.sortedBy { if (it is Job.Bank) 0 else 1 }
    }

    /** The waves the installer page carries: its <script id="wavedata"> JSON, base64 WAVs. */
    private fun wavesOfPage(html: String): List<Job> {
        val m = Regex("<script[^>]*id=\"wavedata\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html) ?: return emptyList()
        val waves = runCatching { JSONObject(m.groupValues[1]).getJSONArray("waves") }.getOrNull() ?: return emptyList()
        return (0 until waves.length()).map { waves.getJSONObject(it) }.map {
            Job.Wave(it.getInt("slot"), it.optString("name"), Base64.decode(it.getString("wav"), Base64.DEFAULT))
        }
    }

    /**
     * Files the user chose: an installer .zip; .syx / .mid patches into [bank] (null: where the
     * file says), each file after the last; W<nn>_<name>.wav waves into slot nn.
     */
    fun jobsFromFiles(files: List<Pair<String, ByteArray>>, bank: Int?): List<Job> {
        val jobs = ArrayList<Job>()
        var first = true
        for ((name, bytes) in files) {
            val lower = name.lowercase()
            when {
                lower.endsWith(".zip") -> jobs += jobsFromZip(bytes)
                lower.endsWith(".wav") -> {
                    val w = Regex("^[Ww](\\d{1,2})(?:[_\\- ](.*))?$").find(name.substringBeforeLast('.'))
                        ?: throw IOException("$name: chiamalo W<numero>_<nome>.wav (per esempio W12_vetro.wav), numero da 2 a 63")
                    jobs += Job.Wave(w.groupValues[1].toInt(), w.groupValues[2].ifEmpty { "W" + w.groupValues[1] }, bytes)
                }
                else -> {
                    jobs += Job.Bank(bank, if (first || bank == null) 0 else 0xFF, bytes)
                    first = false
                }
            }
        }
        return jobs
    }

    private fun encode(jobs: List<Job>): ByteArray {
        val out = ByteArrayOutputStream()
        fun len32(n: Int) = out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        for (j in jobs) when (j) {
            is Job.Bank -> {
                out.write(1); out.write(j.bank ?: 0xFF); out.write(j.slot); len32(j.file.size); out.write(j.file)
            }
            is Job.Wave -> {
                val n = j.name.toByteArray(Charsets.US_ASCII).take(32).toByteArray()
                out.write(2); out.write(j.slot); out.write(n.size); out.write(n); len32(j.wav.size); out.write(j.wav)
            }
        }
        return out.toByteArray()
    }

    /**
     * (off the UI thread, with the machine stopped) put [jobs] into [fw]'s flash: its save is
     * replaced by the flash as it ended. Returns what went in.
     */
    fun install(store: Store, fw: Store.Firmware, jobs: List<Job>): String {
        val r = Native.infektInstall(store.bytes(fw), store.save(fw), encode(jobs), 240, 0, true)
        val n = ((r[1].toInt() and 0xFF) shl 8) or (r[2].toInt() and 0xFF)
        val text = String(r, 3, n, Charsets.UTF_8)
        if (r[0].toInt() != 0) throw IOException(text)
        store.writeSave(fw, r.copyOfRange(3 + n, r.size))
        return text
    }

    companion object {
        /** InfeKt-FM1 1.26.0's installer package, from its own site (j0kerpack.github.io/InfeKt-FM1) */
        const val ZIP_NAME = "infekt-fm1_installer_1.26.0.zip"
        const val ZIP_URL = "https://j0kerpack.github.io/InfeKt-FM1/downloads/$ZIP_NAME"
        const val ZIP_SHA = "b30338236563acb83b805f42b9eef2fda4851258bfd3bc1ef71e2887828f576b"
        const val SITE = "https://j0kerpack.github.io/InfeKt-FM1/"

        fun isInfekt(fw: Store.Firmware?) =
            fw != null && (fw.catalog?.startsWith("fm1:infekt") == true || fw.name.contains("infekt", ignoreCase = true))
    }
}
