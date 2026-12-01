package boostlyte.vydra.cloud

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AppUpdateInfo(
    val latestVersionCode: Long,
    val latestVersionName: String,
    val minSupportedVersionCode: Long,
    val releaseDate: String,
    val apkUrl: String,
    val changelog: List<String>,
    val releaseNotesUrl: String?,
)

enum class UpdateRequirement {
    UP_TO_DATE,
    AVAILABLE,
    MANDATORY,
}

sealed interface UpdateCheckResult {
    data class Success(
        val info: AppUpdateInfo,
        val requirement: UpdateRequirement,
    ) : UpdateCheckResult

    data class Error(val message: String) : UpdateCheckResult
}

sealed interface UpdateDownloadResult {
    data class ApkReady(val file: File) : UpdateDownloadResult
    data class BrowserFallback(val url: String) : UpdateDownloadResult
    data class Error(val message: String) : UpdateDownloadResult
}

object AppUpdateService {
    const val UPDATE_JSON_URL = "https://vydra-editor.netlify.app/update.json"
    private const val EXPECTED_HOST = "vydra-editor.netlify.app"
    private const val EXPECTED_ORIGIN = "https://$EXPECTED_HOST"
    const val PRIVACY_POLICY_URL = "$EXPECTED_ORIGIN/privacy"
    const val TERMS_OF_SERVICE_URL = "$EXPECTED_ORIGIN/terms"
    const val COMMUNITY_WHATSAPP_URL = "https://chat.whatsapp.com/L5LJK0HMcbLI9zS3CX2S38"
    const val PURCHASE_WHATSAPP_PHONE = "2348165913697"

    suspend fun checkForUpdate(currentVersionCode: Long): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val raw = fetchUpdateJson(UPDATE_JSON_URL)
            val parsed = parseAndValidateUpdateJson(raw)
                .getOrElse { ex ->
                    return@withContext UpdateCheckResult.Error(ex.message ?: "Update information was invalid.")
                }
            val requirement = evaluateRequirement(parsed, currentVersionCode)
            UpdateCheckResult.Success(info = parsed, requirement = requirement)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: IOException) {
            UpdateCheckResult.Error("Couldn't check for updates. Check your Internet connection and try again.")
        } catch (ex: Exception) {
            UpdateCheckResult.Error(ex.message?.takeIf { it.isNotBlank() } ?: "Couldn't check for updates.")
        }
    }

    suspend fun downloadUpdatePackage(
        apkUrl: String,
        targetDir: File,
        onProgress: (Float?) -> Unit,
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        val validatedUrl = validateHttpsUrl(apkUrl)
            ?: return@withContext UpdateDownloadResult.Error("The update download link is missing or invalid.")
        targetDir.mkdirs()
        val rawDownload = File(targetDir, "vydra_download.tmp")
        val finalApk = File(targetDir, "vydra-update.apk")
        runCatching { rawDownload.delete() }

        var conn: HttpURLConnection? = null
        try {
            val opened = openFollowingRedirects(validatedUrl)
            conn = opened.connection
            val code = opened.responseCode
            if (code !in 200..299) {
                return@withContext UpdateDownloadResult.Error("Update download failed (HTTP $code).")
            }

            val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
            if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
                return@withContext UpdateDownloadResult.BrowserFallback(validatedUrl)
            }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            onProgress(if (totalBytes > 0L) 0f else null)

            conn.inputStream.use { input ->
                FileOutputStream(rawDownload).use { output ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read > 0) {
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                onProgress((downloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }

            if (!rawDownload.isFile || rawDownload.length() == 0L) {
                runCatching { rawDownload.delete() }
                return@withContext UpdateDownloadResult.Error("Downloaded update file was empty.")
            }

            val header = ByteArray(64)
            val headerLen = runCatching { rawDownload.inputStream().use { it.read(header) } }.getOrDefault(0)
            val headerStr = if (headerLen > 0) {
                String(header, 0, headerLen, Charsets.UTF_8).trimStart().lowercase(Locale.US)
            } else {
                ""
            }
            if (headerStr.startsWith("<!doctype") || headerStr.startsWith("<html")) {
                runCatching { rawDownload.delete() }
                return@withContext UpdateDownloadResult.BrowserFallback(validatedUrl)
            }

            // Verify whether downloaded ZIP archive is directly an APK (has AndroidManifest.xml)
            // or a ZIP wrapper containing a .apk file.
            val inspect = inspectZipOrApk(rawDownload)
            when (inspect) {
                ZipInspectResult.DIRECT_APK -> {
                    runCatching { finalApk.delete() }
                    if (!rawDownload.renameTo(finalApk)) {
                        rawDownload.copyTo(finalApk, overwrite = true)
                        rawDownload.delete()
                    }
                    UpdateDownloadResult.ApkReady(finalApk)
                }
                ZipInspectResult.ZIP_WITH_INNER_APK -> {
                    val extracted = extractApkFromZip(rawDownload, finalApk)
                    runCatching { rawDownload.delete() }
                    if (extracted != null) {
                        UpdateDownloadResult.ApkReady(extracted)
                    } else {
                        UpdateDownloadResult.Error("The downloaded archive did not contain a valid Android APK.")
                    }
                }
                ZipInspectResult.NOT_AN_APK -> {
                    runCatching { rawDownload.delete() }
                    UpdateDownloadResult.Error("The downloaded file is not a valid Android installer package.")
                }
            }
        } catch (ce: CancellationException) {
            runCatching { rawDownload.delete() }
            throw ce
        } catch (ex: IOException) {
            runCatching { rawDownload.delete() }
            UpdateDownloadResult.Error("Download failed. Check your Internet connection and try again.")
        } catch (ex: Exception) {
            runCatching { rawDownload.delete() }
            UpdateDownloadResult.Error(ex.message?.takeIf { it.isNotBlank() } ?: "Update download failed.")
        } finally {
            conn?.disconnect()
        }
    }

    private enum class ZipInspectResult {
        DIRECT_APK,
        ZIP_WITH_INNER_APK,
        NOT_AN_APK,
    }

    private fun inspectZipOrApk(file: File): ZipInspectResult {
        val magic = ByteArray(4)
        val n = runCatching { file.inputStream().use { it.read(magic) } }.getOrDefault(0)
        if (n < 4 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
            return ZipInspectResult.NOT_AN_APK
        }
        var hasManifest = false
        var hasNestedApk = false
        runCatching {
            ZipInputStream(BufferedInputStream(file.inputStream())).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name
                    if (name == "AndroidManifest.xml") {
                        hasManifest = true
                        break
                    }
                    if (!entry.isDirectory && name.lowercase(Locale.US).endsWith(".apk")) {
                        hasNestedApk = true
                    }
                    zis.closeEntry()
                }
            }
        }
        return when {
            hasManifest -> ZipInspectResult.DIRECT_APK
            hasNestedApk -> ZipInspectResult.ZIP_WITH_INNER_APK
            else -> ZipInspectResult.NOT_AN_APK
        }
    }

    private fun extractApkFromZip(zipFile: File, targetApk: File): File? = runCatching {
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory &&
                    !name.contains("..") &&
                    name.lowercase(Locale.US).endsWith(".apk")
                ) {
                    targetApk.parentFile?.mkdirs()
                    FileOutputStream(targetApk).use { out ->
                        zis.copyTo(out, 16_384)
                    }
                    if (targetApk.isFile && targetApk.length() > 0L) {
                        return@runCatching targetApk
                    }
                }
                zis.closeEntry()
            }
        }
        null
    }.getOrNull()

    private data class OpenedResponse(
        val connection: HttpURLConnection,
        val responseCode: Int,
    )

    private fun openFollowingRedirects(
        initialUrl: String,
        accept: String = "*/*",
        readTimeoutMs: Int = 60_000,
        noCache: Boolean = false,
    ): OpenedResponse {
        var current = initialUrl
        for (hop in 0 until 8) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "Vydra-Android")
                if (noCache) {
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
                    setRequestProperty("Pragma", "no-cache")
                }
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                val resolved = resolveHttpsRedirect(current, loc)
                    ?: throw IOException("Blocked unsafe redirect while connecting to update server.")
                current = resolved
                continue
            }
            return OpenedResponse(conn, code)
        }
        throw IOException("Too many redirects while connecting to update server.")
    }

    private fun fetchUpdateJson(url: String): String {
        val validated = validateHttpsUrl(url)
            ?: throw IOException("Invalid update check URL.")
        val opened = openFollowingRedirects(
            initialUrl = validated,
            accept = "application/json",
            readTimeoutMs = 15_000,
            noCache = true,
        )
        val conn = opened.connection
        return try {
            val code = opened.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Update server returned HTTP $code.")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    fun evaluateRequirement(info: AppUpdateInfo, currentVersionCode: Long): UpdateRequirement = when {
        info.minSupportedVersionCode > currentVersionCode -> UpdateRequirement.MANDATORY
        info.latestVersionCode > currentVersionCode -> UpdateRequirement.AVAILABLE
        else -> UpdateRequirement.UP_TO_DATE
    }

    fun parseAndValidateUpdateJson(rawJson: String): Result<AppUpdateInfo> = runCatching {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Update response was empty.")
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Update information was malformed.")

        val latestCode = parseStrictPositiveInt(obj, "latestVersionCode")
            ?: throw IllegalArgumentException("Update JSON is missing a valid integer latestVersionCode.")
        val minCode = parseStrictPositiveInt(obj, "minSupportedVersionCode")
            ?: throw IllegalArgumentException("Update JSON is missing a valid integer minSupportedVersionCode.")

        val latestName = parseStrictString(obj, "latestVersionName")?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Update JSON is missing a valid latestVersionName.")

        val releaseDate = parseStrictString(obj, "releaseDate").orEmpty()

        val rawApkUrl = parseStrictString(obj, "apkUrl")
            ?: throw IllegalArgumentException("Update JSON is missing apkUrl.")
        val apkUrl = validateHttpsUrl(rawApkUrl)
            ?: throw IllegalArgumentException("Update apkUrl must be a valid HTTPS URL.")

        val changelog = parseStrictStringArray(obj, "changelog")
            ?: throw IllegalArgumentException("Update JSON changelog must be an array of strings.")

        val releaseNotesUrl = if (obj.has("releaseNotesUrl") && !obj.isNull("releaseNotesUrl")) {
            val rawNotes = parseStrictString(obj, "releaseNotesUrl")
                ?: throw IllegalArgumentException("Update releaseNotesUrl must be a string.")
            if (rawNotes.isEmpty()) {
                null
            } else {
                validateVydraNotesUrl(rawNotes)
                    ?: throw IllegalArgumentException("Update releaseNotesUrl is not a valid Vydra URL or path.")
            }
        } else {
            null
        }

        AppUpdateInfo(
            latestVersionCode = latestCode,
            latestVersionName = latestName,
            minSupportedVersionCode = minCode,
            releaseDate = releaseDate,
            apkUrl = apkUrl,
            changelog = changelog,
            releaseNotesUrl = releaseNotesUrl,
        )
    }

    private fun parseStrictPositiveInt(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        val parsed = when (value) {
            is Int -> value.toLong()
            is Long -> value
            is Number -> {
                val d = value.toDouble()
                if (!d.isFinite() || d != d.toLong().toDouble()) return null
                d.toLong()
            }
            else -> return null
        }
        return parsed.takeIf { it > 0L }
    }

    private fun parseStrictString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return (value as? String)?.trim()
    }

    private fun parseStrictStringArray(obj: JSONObject, key: String): List<String>? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val arr = obj.opt(key) as? JSONArray ?: return null
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) as? String ?: return null
            val clean = item.trim()
            if (clean.isNotEmpty()) out += clean
        }
        return out
    }

    fun validateHttpsUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val host = uri.host?.trim()?.lowercase(Locale.US) ?: return null
        if (scheme != "https" || host.isEmpty()) return null
        return trimmed
    }

    private fun resolveHttpsRedirect(baseUrl: String, location: String): String? {
        if (location.isEmpty() || location.any { it.isISOControl() }) return null
        val resolved = runCatching { URI(baseUrl).resolve(location).toString() }.getOrNull() ?: return null
        return validateHttpsUrl(resolved)
    }

    fun validateVydraNotesUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        if (trimmed.startsWith("/") && !trimmed.startsWith("//")) {
            val resolved = "$EXPECTED_ORIGIN$trimmed"
            val uri = runCatching { URI(resolved) }.getOrNull() ?: return null
            return if (uri.host.equals(EXPECTED_HOST, ignoreCase = true)) resolved else null
        }
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (scheme != "https" || host != EXPECTED_HOST) return null
        return trimmed
    }

    enum class PurchasePackage(
        val code: String,
        val displayName: String,
        val priceLabel: String,
    ) {
        VYDRA_PREMIUM("VYDRA_PREMIUM_5000", "Vydra Premium", "₦5,000/month"),
        AUTO_ASSEMBLE("VYDRA_AUTO_ASSEMBLE_3000", "Auto Assemble", "₦3,000/month"),
    }

    fun buildPurchaseWhatsAppMessage(
        email: String,
        pkg: PurchasePackage = PurchasePackage.VYDRA_PREMIUM,
    ): String {
        val cleanEmail = email.trim()
        return "Hello, I want to purchase ${pkg.displayName} (${pkg.priceLabel}).\nPackage code: ${pkg.code}\n\nMy Vydra account email is: $cleanEmail"
    }

    /**
     * Returns (appDeepLinkUriString, webFallbackUriString) for WhatsApp chat with prefilled message.
     */
    fun buildWhatsAppPurchaseUrls(
        email: String,
        pkg: PurchasePackage = PurchasePackage.VYDRA_PREMIUM,
    ): Pair<String, String> {
        val message = buildPurchaseWhatsAppMessage(email, pkg)
        val encoded = URLEncoder.encode(message, "UTF-8").replace("+", "%20")
        val appUri = "whatsapp://send?phone=$PURCHASE_WHATSAPP_PHONE&text=$encoded"
        val webUri = "https://wa.me/$PURCHASE_WHATSAPP_PHONE?text=$encoded"
        return appUri to webUri
    }
}
