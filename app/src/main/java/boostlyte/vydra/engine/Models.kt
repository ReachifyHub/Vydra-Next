package boostlyte.vydra.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import boostlyte.vydra.core.KokoroModelFiles
import boostlyte.vydra.core.ModelPackage
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * Downloads the models captions and offline voices need, after the user agreed: each file from
 * its pinned address into the package's folder, checked against its SHA-256 before it is kept.
 * An interrupted file carries on where it stopped. One download at a time; it keeps going while
 * the user moves around the app.
 */
object ModelDownloads {
    /** A download in progress (or just failed: [error]). */
    data class State(
        val id: String,
        val name: String,
        val done: Long,
        val total: Long,
        val error: String? = null,
        val stage: String? = null,
    ) {
        val fraction: Float get() = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
    }

    var state by mutableStateOf<State?>(null)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val busy: Boolean get() = state?.let { it.error == null } == true

    /** Download [pkg]'s missing files; [onDone] runs on success (on a background thread). */
    fun start(pkg: ModelPackage, onDone: () -> Unit = {}) {
        if (busy) return
        state = State(pkg.id, pkg.name, 0, pkg.missing.toLong())
        job = scope.launch {
            try {
                download(pkg)
                state = null
                onDone()
            } catch (e: kotlinx.coroutines.CancellationException) {
                state = null
                throw e
            } catch (e: Exception) {
                state = state?.copy(error = e.message?.takeIf { it.isNotBlank() } ?: "The download failed.")
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        state = null
    }

    /** Forget a failed download's message. */
    fun dismiss() {
        if (state?.error != null) state = null
    }

    private suspend fun download(pkg: ModelPackage) = withContext(Dispatchers.IO) {
        val dir = File(pkg.dir).apply { mkdirs() }
        if (!dir.isDirectory) throw IOException("The app's folder for models can't be used.")
        var done = 0L
        var total = pkg.missing.toLong().coerceAtLeast(1L)
        for (f in pkg.files) {
            if (f.extract && pkg.id in KokoroModelFiles.ALL_MODEL_IDS && KokoroModelFiles.isInstalled(dir)) {
                continue
            }
            val target = File(dir, f.name)
            if (!f.extract && target.isFile && target.length() == f.size.toLong()) continue

            val part = File(dir, f.name + ".part")
            val archiveAlreadyVerified = f.extract && target.isFile && sha256Matches(sha256Hex(target), f.sha256)
            if (!archiveAlreadyVerified) {
                if (f.extract && target.isFile) target.delete()
                val maxAllowedInitial = if (f.extract) (f.size.toLong() * 2L).coerceAtLeast(500_000_000L) else f.size.toLong()
                if (part.length() > maxAllowedInitial) part.delete()

                val sha = MessageDigest.getInstance("SHA-256")
                // what an earlier try left counts towards the checksum
                if (part.isFile) part.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sha.update(buf, 0, n)
                    }
                }
                var have = part.length()
                done += have
                state = state?.copy(done = done)
                val opened = openWithRedirects(f.url, have)
                val conn = opened.conn
                var expectedFileBytes = if (f.extract) -1L else f.size.toLong()
                try {
                    val code = opened.code
                    val append = code == HttpURLConnection.HTTP_PARTIAL && have > 0
                    if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                        throw IOException("The download failed (HTTP $code). Try again later.")
                    }
                    if (!append && have > 0) {
                        // the server started over: so do we
                        done -= have
                        have = 0
                        sha.reset()
                    }
                    val serverTotal = resolveServerTotalBytes(conn, append, have)
                    if (f.extract && serverTotal > 0L) {
                        expectedFileBytes = serverTotal
                        if (pkg.files.size == 1) {
                            total = serverTotal
                            state = state?.copy(total = total, done = done.coerceAtMost(total))
                        }
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(part, append).use { out ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                sha.update(buf, 0, n)
                                have += n
                                done += n
                                val limit = if (expectedFileBytes > 0L) expectedFileBytes else maxAllowedInitial
                                if (have > limit) throw IOException("${f.name} is bigger than expected.")
                                state = state?.copy(done = done.coerceAtMost(total))
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                val hex = sha.digest().joinToString("") { "%02x".format(it) }
                val sizeMatches = if (f.extract) {
                    expectedFileBytes <= 0L || have == expectedFileBytes
                } else {
                    have == f.size.toLong()
                }
                if (!sizeMatches || !sha256Matches(hex, f.sha256)) {
                    part.delete()
                    throw IOException("${f.name} didn't download correctly. Try again.")
                }
                if (!part.renameTo(target)) throw IOException("${f.name} couldn't be saved.")
            }

            if (f.extract) {
                state = state?.copy(done = total, total = total, stage = "Unpacking voices…")
                extractTarBz2(archiveFile = target, destDir = dir, stripPrefix = "${pkg.id}/")
                File(dir, KokoroModelFiles.MARKER_FILE).writeText("ok\n")
                target.delete()
            }
        }
    }

    internal fun extractTarBz2(archiveFile: File, destDir: File, stripPrefix: String = "") {
        destDir.mkdirs()
        val canonicalDest = destDir.canonicalFile
        val destPrefix = canonicalDest.path + File.separator
        val marker = File(destDir, KokoroModelFiles.MARKER_FILE)
        if (marker.isFile) marker.delete()

        BufferedInputStream(FileInputStream(archiveFile), 1 shl 16).use { rawIn ->
            BZip2CompressorInputStream(rawIn).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val entry = tarIn.nextEntry ?: break
                        if (entry.isSymbolicLink || entry.isLink) continue
                        var relName = entry.name.replace('\\', '/').trimStart('/')
                        if (stripPrefix.isNotEmpty() && relName.startsWith(stripPrefix)) {
                            relName = relName.removePrefix(stripPrefix)
                        }
                        if (relName.isBlank() || relName == "." || relName == "./") continue
                        val outFile = File(canonicalDest, relName)
                        val outCanonical = outFile.canonicalFile
                        if (outCanonical != canonicalDest && !outCanonical.path.startsWith(destPrefix)) {
                            throw IOException("Blocked unsafe archive entry: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outCanonical.mkdirs()
                        } else {
                            outCanonical.parentFile?.mkdirs()
                            FileOutputStream(outCanonical).use { out ->
                                while (true) {
                                    val n = tarIn.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveServerTotalBytes(conn: HttpURLConnection, append: Boolean, resumeOffset: Long): Long {
        if (append) {
            val contentRange = conn.getHeaderField("Content-Range")
            if (!contentRange.isNullOrBlank()) {
                val slashIdx = contentRange.lastIndexOf('/')
                if (slashIdx >= 0 && slashIdx + 1 < contentRange.length) {
                    val total = contentRange.substring(slashIdx + 1).trim().toLongOrNull()
                    if (total != null && total > 0L) return total
                }
            }
            val len = conn.contentLengthLong
            return if (len > 0L) resumeOffset + len else -1L
        }
        return conn.contentLengthLong
    }

    private fun sha256Matches(actualHex: String, expectedSpec: String): Boolean {
        val candidates = expectedSpec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (candidates.isEmpty()) return false
        return candidates.any { actualHex.equals(it, ignoreCase = true) }
    }

    private fun sha256Hex(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                sha.update(buf, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private data class OpenedConnection(val conn: HttpURLConnection, val code: Int)

    private fun openWithRedirects(initialUrl: String, rangeStart: Long): OpenedConnection {
        var current = URL(initialUrl)
        for (hop in 0 until 8) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                if (rangeStart > 0) setRequestProperty("Range", "bytes=$rangeStart-")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirect without location header.")
                current = URL(current, loc)
                continue
            }
            return OpenedConnection(conn, code)
        }
        throw IOException("Too many download redirects.")
    }
}

/** "154 MB" */
fun megabytes(bytes: Long): String = "${(bytes + 500_000) / 1_000_000} MB"
