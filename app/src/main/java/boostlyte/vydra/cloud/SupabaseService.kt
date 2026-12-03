package boostlyte.vydra.cloud

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import boostlyte.vydra.BuildConfig
import boostlyte.vydra.core.TranscriptData
import boostlyte.vydra.core.TranscriptSegment
import boostlyte.vydra.core.TranscriptWord
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.DateFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class SupabaseConfigStatus(
    val url: String,
    val hasKey: Boolean,
    val isPlaceholder: Boolean,
) {
    val isConfigured: Boolean get() = url.isNotBlank() && hasKey && !isPlaceholder
}

data class UserProfile(
    val userId: String,
    val email: String,
    val displayName: String,
    val createdAt: String,
    val lastSignInAt: String,
    val emailConfirmed: Boolean,
) {
    val effectiveName: String
        get() = displayName.trim().ifBlank { email.substringBefore('@').ifBlank { "Vydra User" } }

    val initials: String
        get() = SupabaseService.initialsFor(displayName, email)
}

data class SupabaseSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtSec: Long,
    val profile: UserProfile,
)

data class CreditBalances(
    val ttsCreditsRemaining: Long? = null,
    val autoAssembleCreditsRemaining: Long? = null,
)

data class AccountState(
    val configured: Boolean = false,
    val profile: UserProfile? = null,
    val ttsCreditsRemaining: Long? = null,
    val autoAssembleCreditsRemaining: Long? = null,
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val isError: Boolean = false,
)

data class CatalogVoice(
    val id: String,
    val displayName: String,
    val samplePath: String? = null,
    val active: Boolean = true,
)

sealed interface SupabaseAuthResult {
    data class SignedIn(val session: SupabaseSession) : SupabaseAuthResult
    data class ConfirmationPending(val message: String) : SupabaseAuthResult
    data class Error(val message: String) : SupabaseAuthResult
}

sealed interface SupabaseProfileResult {
    data class Loaded(
        val profile: UserProfile,
        val ttsCreditsRemaining: Long? = null,
        val autoAssembleCreditsRemaining: Long? = null,
    ) : SupabaseProfileResult
    data class AuthRequired(val message: String) : SupabaseProfileResult
    data class Error(val message: String) : SupabaseProfileResult
}

sealed interface VoiceCatalogResult {
    data class Loaded(val voices: List<CatalogVoice>) : VoiceCatalogResult
    data class Error(val message: String) : VoiceCatalogResult
}

sealed interface VoicePreviewResult {
    data class Ready(
        val file: File,
        val generated: Boolean,
        val samplePath: String? = null,
        val contentType: String? = null,
    ) : VoicePreviewResult

    data class Error(val message: String) : VoicePreviewResult
}

data class VoicePreviewPayload(
    val sampleUrl: String?,
    val contentType: String?,
    val samplePath: String?,
    val audioBase64: String?,
)

sealed interface TtsGenerateResult {
    data class Success(val file: File, val ttsCreditsRemaining: Long? = null) : TtsGenerateResult
    data class InsufficientCredits(val message: String) : TtsGenerateResult
    data class AuthRequired(val message: String) : TtsGenerateResult
    data class Error(val message: String) : TtsGenerateResult
}

sealed interface CaptionsGenerateResult {
    data class Success(
        val transcript: TranscriptData,
        val autoAssembleCreditsRemaining: Long? = null,
    ) : CaptionsGenerateResult
    data class InsufficientCredits(val message: String) : CaptionsGenerateResult
    data class AuthRequired(val message: String) : CaptionsGenerateResult
    data class Error(
        val message: String,
        val canFallbackToWav: Boolean = false,
    ) : CaptionsGenerateResult
}

private data class HttpResponse(val code: Int, val body: String)

private data class BinaryHttpResponse(
    val code: Int,
    val contentType: String,
    val bytes: ByteArray,
)

class SupabaseService(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun configStatus(): SupabaseConfigStatus =
        parseConfigStatus(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_PUBLISHABLE_KEY)

    fun currentSession(): SupabaseSession? {
        val token = prefs.getString(KEY_ACCESS_TOKEN, null).orEmpty()
        val userId = prefs.getString(KEY_USER_ID, null).orEmpty()
        if (token.isBlank() || userId.isBlank()) return null
        return SupabaseSession(
            accessToken = token,
            refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null).orEmpty(),
            expiresAtSec = prefs.getLong(KEY_EXPIRES_AT, 0L),
            profile = UserProfile(
                userId = userId,
                email = prefs.getString(KEY_EMAIL, null).orEmpty(),
                displayName = prefs.getString(KEY_DISPLAY_NAME, null).orEmpty(),
                createdAt = prefs.getString(KEY_CREATED_AT, null).orEmpty(),
                lastSignInAt = prefs.getString(KEY_LAST_SIGN_IN, null).orEmpty(),
                emailConfirmed = prefs.getBoolean(KEY_EMAIL_CONFIRMED, false),
            ),
        )
    }

    fun currentProfile(): UserProfile? = currentSession()?.profile

    fun currentTtsCreditsRemaining(): Long? =
        if (currentSession() != null && prefs.contains(KEY_TTS_CREDITS_REMAINING)) {
            prefs.getLong(KEY_TTS_CREDITS_REMAINING, 0L)
        } else {
            null
        }

    fun currentAutoAssembleCreditsRemaining(): Long? =
        if (currentSession() != null && prefs.contains(KEY_AUTO_ASSEMBLE_CREDITS_REMAINING)) {
            prefs.getLong(KEY_AUTO_ASSEMBLE_CREDITS_REMAINING, 0L)
        } else {
            null
        }

    fun currentCreditBalances(): CreditBalances =
        CreditBalances(
            ttsCreditsRemaining = currentTtsCreditsRemaining(),
            autoAssembleCreditsRemaining = currentAutoAssembleCreditsRemaining(),
        )

    suspend fun signOut() {
        val session = currentSession()
        val cfg = configStatus()
        clearLocalSession()
        if (session != null && cfg.isConfigured) {
            withContext(Dispatchers.IO) {
                runCatching {
                    request(
                        method = "POST",
                        url = "${cfg.url}/auth/v1/logout",
                        apiKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim(),
                        bearer = session.accessToken,
                        body = "{}",
                    )
                }
            }
        }
    }

    private fun clearLocalSession() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_ID)
            .remove(KEY_EMAIL)
            .remove(KEY_DISPLAY_NAME)
            .remove(KEY_CREATED_AT)
            .remove(KEY_LAST_SIGN_IN)
            .remove(KEY_EMAIL_CONFIRMED)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_CREDITS_REMAINING)
            .remove(KEY_TTS_CREDITS_REMAINING)
            .remove(KEY_AUTO_ASSEMBLE_CREDITS_REMAINING)
            .apply()
    }

    suspend fun signIn(email: String, password: String): SupabaseAuthResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseAuthResult.Error("Account service is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val trimmedEmail = email.trim()
        val payload = JSONObject()
            .put("email", trimmedEmail)
            .put("password", password)
            .toString()
        runCatching {
            val res = request(
                method = "POST",
                url = "${status.url}/auth/v1/token?grant_type=password",
                apiKey = key,
                bearer = key,
                body = payload,
            )
            if (res.code in 200..299) {
                val session = parseSessionJson(res.body, fallbackEmail = trimmedEmail)
                    ?: return@runCatching SupabaseAuthResult.Error("Invalid sign-in response.")
                saveSession(session)
                fetchCreditBalancesInternal(status.url, key, session)?.let(::saveCreditBalances)
                SupabaseAuthResult.SignedIn(session)
            } else {
                SupabaseAuthResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            SupabaseAuthResult.Error(ex.message ?: "Sign in failed. Check your connection.")
        }
    }

    suspend fun signUp(
        email: String,
        password: String,
        displayName: String = "",
    ): SupabaseAuthResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseAuthResult.Error("Account service is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val trimmedEmail = email.trim()
        val cleanName = displayName.trim()
        val payloadObj = JSONObject()
            .put("email", trimmedEmail)
            .put("password", password)
        if (cleanName.isNotEmpty()) {
            payloadObj.put("data", JSONObject().put("display_name", cleanName))
        }
        runCatching {
            val res = request(
                method = "POST",
                url = "${status.url}/auth/v1/signup",
                apiKey = key,
                bearer = key,
                body = payloadObj.toString(),
            )
            if (res.code in 200..299) {
                val session = parseSessionJson(res.body, fallbackEmail = trimmedEmail, fallbackName = cleanName)
                if (session != null) {
                    saveSession(session)
                    fetchCreditBalancesInternal(status.url, key, session)?.let(::saveCreditBalances)
                    SupabaseAuthResult.SignedIn(session)
                } else {
                    SupabaseAuthResult.ConfirmationPending(
                        "Account created. Check $trimmedEmail to confirm your email, then sign in."
                    )
                }
            } else {
                SupabaseAuthResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            SupabaseAuthResult.Error(ex.message ?: "Sign up failed. Check your connection.")
        }
    }

    suspend fun fetchProfile(): SupabaseProfileResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseProfileResult.Error("Account service is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
            ?: return@withContext SupabaseProfileResult.AuthRequired("Not signed in.")
        val session = ensureFreshSession(status.url, key, existing) ?: run {
            clearLocalSession()
            return@withContext SupabaseProfileResult.AuthRequired("Session expired. Please sign in again.")
        }

        runCatching {
            val res = request(
                method = "GET",
                url = "${status.url}/auth/v1/user",
                apiKey = key,
                bearer = session.accessToken,
                body = null,
            )
            when {
                res.code == 401 || res.code == 403 -> {
                    clearLocalSession()
                    SupabaseProfileResult.AuthRequired("Session expired. Please sign in again.")
                }
                res.code in 200..299 -> {
                    val parsed = parseUserProfileJson(res.body, fallbackEmail = session.profile.email)
                        ?: return@runCatching SupabaseProfileResult.Error("Could not read user profile.")
                    saveSession(session.copy(profile = parsed))
                    val balances = fetchCreditBalancesInternal(status.url, key, session)
                    if (balances != null) saveCreditBalances(balances)
                    SupabaseProfileResult.Loaded(
                        profile = parsed,
                        ttsCreditsRemaining = balances?.ttsCreditsRemaining ?: currentTtsCreditsRemaining(),
                        autoAssembleCreditsRemaining = balances?.autoAssembleCreditsRemaining ?: currentAutoAssembleCreditsRemaining(),
                    )
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            SupabaseProfileResult.Error(ex.message ?: "Failed to load profile.")
        }
    }

    suspend fun fetchCreditBalances(): CreditBalances? = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) return@withContext null
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession() ?: return@withContext null
        val session = ensureFreshSession(status.url, key, existing) ?: return@withContext null
        val balances = fetchCreditBalancesInternal(status.url, key, session)
        if (balances != null) saveCreditBalances(balances)
        balances
    }

    private fun fetchCreditBalancesInternal(
        baseUrl: String,
        apiKey: String,
        session: SupabaseSession,
    ): CreditBalances? {
        val encodedId = URLEncoder.encode(session.profile.userId, "UTF-8")
        val url = "$baseUrl/rest/v1/profiles?id=eq.$encodedId&select=tts_credits_remaining,auto_assemble_credits_remaining"
        val res = runCatching {
            request(
                method = "GET",
                url = url,
                apiKey = apiKey,
                bearer = session.accessToken,
                body = null,
            )
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return parseCreditBalancesJson(res.body)
    }

    suspend fun updateDisplayName(newName: String): SupabaseProfileResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseProfileResult.Error("Account service is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
            ?: return@withContext SupabaseProfileResult.AuthRequired("Not signed in.")
        val session = ensureFreshSession(status.url, key, existing) ?: run {
            clearLocalSession()
            return@withContext SupabaseProfileResult.AuthRequired("Session expired. Please sign in again.")
        }

        val cleanName = newName.trim()
        val body = JSONObject()
            .put("data", JSONObject().put("display_name", cleanName))
            .toString()

        runCatching {
            val res = request(
                method = "PUT",
                url = "${status.url}/auth/v1/user",
                apiKey = key,
                bearer = session.accessToken,
                body = body,
            )
            when {
                res.code == 401 || res.code == 403 -> {
                    clearLocalSession()
                    SupabaseProfileResult.AuthRequired("Session expired. Please sign in again.")
                }
                res.code in 200..299 -> {
                    val parsed = parseUserProfileJson(
                        res.body,
                        fallbackEmail = session.profile.email,
                        fallbackName = cleanName,
                    ) ?: session.profile.copy(displayName = cleanName)
                    saveSession(session.copy(profile = parsed))
                    val balances = fetchCreditBalancesInternal(status.url, key, session)
                    if (balances != null) saveCreditBalances(balances)
                    SupabaseProfileResult.Loaded(
                        profile = parsed,
                        ttsCreditsRemaining = balances?.ttsCreditsRemaining ?: currentTtsCreditsRemaining(),
                        autoAssembleCreditsRemaining = balances?.autoAssembleCreditsRemaining ?: currentAutoAssembleCreditsRemaining(),
                    )
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            SupabaseProfileResult.Error(ex.message ?: "Failed to update display name.")
        }
    }

    suspend fun fetchVoiceCatalog(): VoiceCatalogResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext VoiceCatalogResult.Error("Supabase is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
        val session = if (existing != null) ensureFreshSession(status.url, key, existing) else null
        val url = "${status.url}/rest/v1/voice_catalog?active=eq.true&select=*&order=display_name.asc"

        runCatching {
            var res = request(
                method = "GET",
                url = url,
                apiKey = key,
                bearer = session?.accessToken ?: key,
                body = null,
            )
            if ((res.code == 401 || res.code == 403) && session != null) {
                res = request(
                    method = "GET",
                    url = url,
                    apiKey = key,
                    bearer = key,
                    body = null,
                )
            }
            if (res.code in 200..299) {
                VoiceCatalogResult.Loaded(parseVoiceCatalogJson(res.body))
            } else {
                VoiceCatalogResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            VoiceCatalogResult.Error(ex.message ?: "Failed to load voices.")
        }
    }

    suspend fun fetchVoicePreviewAudio(
        voice: CatalogVoice,
        cacheDir: File,
    ): VoicePreviewResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext VoicePreviewResult.Error("Supabase is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
        val session = if (existing != null) ensureFreshSession(status.url, key, existing) else null
        cacheDir.mkdirs()

        val wasUncached = voice.samplePath.isNullOrBlank()
        // Always invoke voice-preview with only voice_id (never sends custom text or deducts credits).
        val payload = JSONObject().put("voice_id", voice.id).toString()

        runCatching {
            val fnRes = requestBytes(
                method = "POST",
                url = "${status.url}/functions/v1/voice-preview",
                apiKey = key,
                bearer = session?.accessToken ?: key,
                body = payload,
                readTimeoutMs = 45_000,
            )
            if (fnRes.code !in 200..299) {
                val errBody = fnRes.bytes.toString(Charsets.UTF_8)
                return@runCatching VoicePreviewResult.Error(parseErrorMessage(errBody, fnRes.code))
            }

            val bytes = fnRes.bytes
            if (bytes.isEmpty()) {
                return@runCatching VoicePreviewResult.Error("Voice preview returned empty audio.")
            }

            val respContentType = fnRes.contentType.lowercase(Locale.US)
            val looksLikeJson = respContentType.contains("application/json") ||
                respContentType.contains("text/json") ||
                firstNonSpaceByte(bytes) == '{'.code.toByte()

            if (!looksLikeJson) {
                val normalizedMime = normalizeMimeType(fnRes.contentType)
                if (normalizedMime != null && !isGenericBinaryMime(normalizedMime) &&
                    supportedAudioExtensionForMimeType(normalizedMime) == null
                ) {
                    return@runCatching VoicePreviewResult.Error("Unsupported voice preview MIME type: $normalizedMime.")
                }
                if (looksLikeTextPayload(bytes)) {
                    return@runCatching VoicePreviewResult.Error("Voice preview returned invalid audio data.")
                }
                val ext = detectAudioExtensionFromBytes(bytes)
                    ?: supportedAudioExtensionForMimeType(normalizedMime)
                    ?: return@runCatching VoicePreviewResult.Error("Unsupported voice preview audio format.")
                val playableExt = resolvePlayableExtension(ext, bytes)
                val target = previewCacheFile(cacheDir, voice.id, "direct_${voice.id}.$playableExt", playableExt)
                writeAtomic(target, bytes)
                return@runCatching VoicePreviewResult.Ready(
                    file = target,
                    generated = wasUncached,
                    samplePath = voice.samplePath,
                    contentType = normalizedMime,
                )
            }

            val parsed = parseVoicePreviewJson(bytes.toString(Charsets.UTF_8))
                ?: return@runCatching VoicePreviewResult.Error("Invalid voice preview response.")

            val declaredMime = normalizeMimeType(parsed.contentType)
            if (declaredMime != null && supportedAudioExtensionForMimeType(declaredMime) == null) {
                return@runCatching VoicePreviewResult.Error("Unsupported voice preview MIME type: $declaredMime.")
            }
            val declaredExt = supportedAudioExtensionForMimeType(declaredMime)

            if (!parsed.audioBase64.isNullOrBlank()) {
                val cleanB64 = parsed.audioBase64.substringAfter("base64,", parsed.audioBase64)
                val decoded = runCatching { Base64.decode(cleanB64, Base64.DEFAULT) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@runCatching VoicePreviewResult.Error("Invalid base64 voice preview audio.")
                if (looksLikeTextPayload(decoded)) {
                    return@runCatching VoicePreviewResult.Error("Voice preview returned invalid audio data.")
                }
                val ext = detectAudioExtensionFromBytes(decoded)
                    ?: declaredExt
                    ?: return@runCatching VoicePreviewResult.Error("Unsupported voice preview audio format.")
                val playableExt = resolvePlayableExtension(ext, decoded)
                val cacheKey = parsed.samplePath ?: parsed.sampleUrl ?: "b64_${voice.id}.$playableExt"
                val target = previewCacheFile(cacheDir, voice.id, cacheKey, playableExt)
                writeAtomic(target, decoded)
                return@runCatching VoicePreviewResult.Ready(
                    file = target,
                    generated = wasUncached,
                    samplePath = parsed.samplePath ?: voice.samplePath,
                    contentType = declaredMime,
                )
            }

            val targetUrl = parsed.sampleUrl?.let { raw ->
                if (raw.startsWith("/")) "${status.url}$raw" else raw
            } ?: parsed.samplePath?.let { path ->
                buildVoiceSampleUrl(status.url, path, authenticated = false)
            } ?: return@runCatching VoicePreviewResult.Error("Voice preview did not return a playable sample URL.")

            val cacheExts = listOfNotNull(
                declaredExt,
                if (declaredExt == "opus") "ogg" else null,
                "wav",
                "mp3",
                "ogg",
                "m4a",
                "flac",
            ).distinct()
            var existingFile: File? = null
            for (extCandidate in cacheExts) {
                val candidate = previewCacheFile(cacheDir, voice.id, targetUrl, extCandidate)
                if (!candidate.exists()) continue
                if (isValidCachedAudioFile(candidate)) {
                    existingFile = candidate
                    break
                } else {
                    runCatching { candidate.delete() }
                }
            }
            if (existingFile != null) {
                return@runCatching VoicePreviewResult.Ready(
                    file = existingFile,
                    generated = wasUncached,
                    samplePath = parsed.samplePath ?: voice.samplePath,
                    contentType = declaredMime,
                )
            }

            var downloaded = downloadUrl(targetUrl, status.url, key, accessToken = session?.accessToken)
            if ((downloaded == null || downloaded.code !in 200..299 || downloaded.bytes.isEmpty()) &&
                parsed.sampleUrl == null &&
                parsed.samplePath != null &&
                !session?.accessToken.isNullOrBlank()
            ) {
                val authUrl = buildVoiceSampleUrl(status.url, parsed.samplePath, authenticated = true)
                downloaded = downloadUrl(authUrl, status.url, key, accessToken = session?.accessToken)
            }

            if (downloaded == null || downloaded.code !in 200..299 || downloaded.bytes.isEmpty()) {
                val codeMsg = downloaded?.let { " (HTTP ${it.code})" }.orEmpty()
                return@runCatching VoicePreviewResult.Error("Could not download voice preview$codeMsg.")
            }

            val httpMime = normalizeMimeType(downloaded.contentType)
            if (looksLikeTextPayload(downloaded.bytes)) {
                return@runCatching VoicePreviewResult.Error("Voice preview URL did not return audio data.")
            }
            if (declaredMime == null && httpMime != null && !isGenericBinaryMime(httpMime) &&
                supportedAudioExtensionForMimeType(httpMime) == null
            ) {
                return@runCatching VoicePreviewResult.Error("Unsupported voice preview MIME type: $httpMime.")
            }

            val ext = detectAudioExtensionFromBytes(downloaded.bytes)
                ?: declaredExt
                ?: supportedAudioExtensionForMimeType(httpMime)
                ?: detectAudioExtension("", downloaded.bytes, targetUrl)
                ?: return@runCatching VoicePreviewResult.Error("Unsupported voice preview audio format.")
            val playableExt = resolvePlayableExtension(ext, downloaded.bytes)
            val target = previewCacheFile(cacheDir, voice.id, targetUrl, playableExt)
            writeAtomic(target, downloaded.bytes)
            VoicePreviewResult.Ready(
                file = target,
                generated = wasUncached,
                samplePath = parsed.samplePath ?: voice.samplePath,
                contentType = declaredMime ?: httpMime,
            )
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            VoicePreviewResult.Error(ex.message ?: "Failed to load voice preview.")
        }
    }

    suspend fun generateTtsAudio(
        text: String,
        voiceId: String,
        pace: Double,
        pitch: Int,
        outDir: File,
    ): TtsGenerateResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext TtsGenerateResult.Error("Supabase is not configured.")
        }
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return@withContext TtsGenerateResult.Error("Type some text first.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
            ?: return@withContext TtsGenerateResult.AuthRequired("Sign in in Settings to generate speech.")
        val session = ensureFreshSession(status.url, key, existing) ?: run {
            clearLocalSession()
            return@withContext TtsGenerateResult.AuthRequired("Session expired. Please sign in again.")
        }

        val payload = JSONObject()
            .put("text", cleanText)
            .put("voice_id", voiceId)
            .put("speed", pace)
            .put("pace", pace)
            .put("pitch", pitch)
            .toString()

        runCatching {
            val res = requestBytes(
                method = "POST",
                url = "${status.url}/functions/v1/tts-generate",
                apiKey = key,
                bearer = session.accessToken,
                body = payload,
                readTimeoutMs = 60_000,
            )
            when {
                res.code == 402 -> {
                    val bodyText = res.bytes.toString(Charsets.UTF_8)
                    val parsed = parseErrorMessage(bodyText, 402)
                    val lower = parsed.lowercase(Locale.US)
                    val msg = when {
                        parsed.startsWith("Supabase error") -> "Not enough TTS credits to generate speech."
                        "tts" in lower -> parsed
                        "credit" in lower || "insufficient" in lower || "not enough" in lower ->
                            "Not enough TTS credits to generate speech."
                        else -> "Not enough TTS credits to generate speech."
                    }
                    TtsGenerateResult.InsufficientCredits(msg)
                }
                res.code == 401 || res.code == 403 -> {
                    TtsGenerateResult.AuthRequired("Please sign in again to generate speech.")
                }
                res.code in 200..299 -> {
                    val resolved = resolveAudioPayload(
                        baseUrl = status.url,
                        apiKey = key,
                        accessToken = session.accessToken,
                        response = res,
                        fallbackExt = "mp3",
                    ) ?: return@runCatching TtsGenerateResult.Error("Invalid audio returned from TTS service.")

                    val outFile = nextSpeechOutputFile(outDir, resolved.extension)
                    writeAtomic(outFile, resolved.audioBytes)

                    val refreshedTts = resolved.ttsCreditsRemaining
                        ?: fetchCreditBalancesInternal(status.url, key, session)?.ttsCreditsRemaining
                    if (refreshedTts != null) saveTtsCreditsRemaining(refreshedTts)

                    TtsGenerateResult.Success(file = outFile, ttsCreditsRemaining = refreshedTts)
                }
                else -> {
                    val bodyText = res.bytes.toString(Charsets.UTF_8)
                    TtsGenerateResult.Error(parseErrorMessage(bodyText, res.code))
                }
            }
        }.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            TtsGenerateResult.Error(ex.message ?: "Failed to generate speech.")
        }
    }

    private data class PreparedUploadAudio(
        val file: File,
        val mimeType: String,
        val extension: String,
        val shouldDeleteTempFile: Boolean,
    )

    private sealed interface StorageUploadOutcome {
        data class Success(val signedUrl: String, val objectPath: String) : StorageUploadOutcome
        data class Failure(val message: String, val authFailed: Boolean = false) : StorageUploadOutcome
    }

    /**
     * Resolves a local file or `content://` URI to a local temporary file, determines the real audio
     * MIME type and extension, uploads to the private `"transcription-uploads"` bucket (no upsert,
     * unique path per request), creates a signed URL, and invokes `transcribe-whisper` (FREE).
     */
    suspend fun transcribeCaptions(
        audioPathOrUri: String,
        audioDurationSeconds: Double,
        projectId: String,
        audioAssetId: String,
        language: String = "auto",
        model: String = "",
        mimeHint: String? = null,
        isCancelled: () -> Boolean = { false },
        onStage: (Double, String) -> Unit = { _, _ -> },
    ): CaptionsGenerateResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext CaptionsGenerateResult.Error("Caption service is not configured.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession() ?: run {
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = "Storage authentication failed: no local Supabase session exists",
                httpStatus = null,
                errorCode = "no_session",
                errorMessage = "User is not signed in",
                uploadPath = "",
                mimeType = mimeHint.orEmpty(),
                fileSizeBytes = 0L,
                hasAuthSession = false,
                upsert = false,
            )
            return@withContext CaptionsGenerateResult.AuthRequired("Sign in in Settings to generate captions.")
        }
        val session = ensureFreshSession(status.url, key, existing) ?: run {
            clearLocalSession()
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = "Storage authentication failed: session expired and could not be refreshed",
                httpStatus = 401,
                errorCode = "session_expired",
                errorMessage = "Session expired",
                uploadPath = "",
                mimeType = mimeHint.orEmpty(),
                fileSizeBytes = 0L,
                hasAuthSession = false,
                upsert = false,
            )
            return@withContext CaptionsGenerateResult.AuthRequired("Session expired. Please sign in again.")
        }
        if (isCancelled()) return@withContext CaptionsGenerateResult.Error("cancelled")

        val preparedResult = prepareAudioForCaptionUpload(audioPathOrUri, mimeHint)
        val prepared = preparedResult.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            val msg = ex.message ?: "Audio URI could not be read."
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = msg,
                httpStatus = null,
                errorCode = "audio_prepare_failed",
                errorMessage = msg,
                uploadPath = "",
                mimeType = mimeHint.orEmpty(),
                fileSizeBytes = 0L,
                hasAuthSession = session.accessToken.isNotBlank(),
                upsert = false,
            )
            return@withContext CaptionsGenerateResult.Error(msg)
        }

        try {
            if (isCancelled()) return@withContext CaptionsGenerateResult.Error("cancelled")
            onStage(0.28, "Generating")

            var activeSession = session
            var uploadOutcome = uploadAudioAndSignForTranscription(
                baseUrl = status.url,
                apiKey = key,
                session = activeSession,
                prepared = prepared,
                projectId = projectId,
            )

            // Retry once with refreshed token if Storage returned 401/expired JWT
            if (uploadOutcome is StorageUploadOutcome.Failure && uploadOutcome.authFailed) {
                val refreshed = forceRefreshSession(status.url, key, activeSession)
                if (refreshed != null) {
                    activeSession = refreshed
                    uploadOutcome = uploadAudioAndSignForTranscription(
                        baseUrl = status.url,
                        apiKey = key,
                        session = activeSession,
                        prepared = prepared,
                        projectId = projectId,
                    )
                }
            }

            val (signedAudioUrl, uploadedPath) = when (uploadOutcome) {
                is StorageUploadOutcome.Success -> uploadOutcome.signedUrl to uploadOutcome.objectPath
                is StorageUploadOutcome.Failure -> {
                    if (uploadOutcome.authFailed) {
                        return@withContext CaptionsGenerateResult.AuthRequired(uploadOutcome.message)
                    }
                    return@withContext CaptionsGenerateResult.Error(uploadOutcome.message)
                }
            }

            if (isCancelled()) return@withContext CaptionsGenerateResult.Error("cancelled")
            onStage(0.50, "Generating")

            val cleanLang = language.trim().lowercase(Locale.US)
            val bodyObj = JSONObject()
                .put("audioUrl", signedAudioUrl)
                .put("audioDurationSeconds", audioDurationSeconds.coerceAtLeast(0.1))
                .put("projectId", projectId)
                .put("audioAssetId", audioAssetId)
            if (cleanLang.isNotEmpty() && cleanLang != "auto" && cleanLang != "detect") {
                bodyObj.put("language", cleanLang)
            }
            if (model.isNotBlank()) {
                bodyObj.put("speechModel", if (model == "whisper-base") "faster" else "more_accurate")
            }

            val payloadJson = bodyObj.toString()
            val retryDelaysMs = longArrayOf(2_500L, 4_000L)

            runCatching {
                var res = request(
                    method = "POST",
                    url = "${status.url}/functions/v1/transcribe-whisper",
                    apiKey = key,
                    bearer = activeSession.accessToken,
                    body = payloadJson,
                    readTimeoutMs = 180_000,
                )
                for ((attemptIdx, backoffMs) in retryDelaysMs.withIndex()) {
                    if (isCancelled()) return@runCatching CaptionsGenerateResult.Error("cancelled")
                    if (res.code !in setOf(502, 503, 504)) break
                    val providerStatus = parseProviderStatusInt(res.body)
                    if (providerStatus != null && providerStatus in 400..499 && providerStatus != 429) {
                        break
                    }
                    onStage(0.55 + attemptIdx * 0.08, "Generating")
                    delay(backoffMs)
                    if (isCancelled()) return@runCatching CaptionsGenerateResult.Error("cancelled")
                    res = request(
                        method = "POST",
                        url = "${status.url}/functions/v1/transcribe-whisper",
                        apiKey = key,
                        bearer = activeSession.accessToken,
                        body = payloadJson,
                        readTimeoutMs = 180_000,
                    )
                }

                if (isCancelled()) return@runCatching CaptionsGenerateResult.Error("cancelled")
                when {
                    res.code == 402 -> {
                        val parsed = parseErrorMessage(res.body, 402)
                        val lower = parsed.lowercase(Locale.US)
                        val msg = when {
                            "tts" in lower -> "Not enough Auto Assemble credits."
                            parsed.startsWith("Supabase error") -> "Not enough Auto Assemble credits."
                            "auto assemble" in lower -> parsed
                            else -> "Not enough Auto Assemble credits."
                        }
                        CaptionsGenerateResult.InsufficientCredits(msg)
                    }
                    res.code == 401 || res.code == 403 -> {
                        val (errCode, errMsg) = parseSupabaseStorageError(res.code, res.body)
                        logCaptionDiagnostic(
                            level = Log.ERROR,
                            message = "WhisperX Edge Function auth failed",
                            httpStatus = res.code,
                            errorCode = errCode,
                            errorMessage = errMsg,
                            uploadPath = uploadedPath,
                            mimeType = prepared.mimeType,
                            fileSizeBytes = prepared.file.length(),
                            hasAuthSession = activeSession.accessToken.isNotBlank(),
                            upsert = false,
                        )
                        CaptionsGenerateResult.AuthRequired("Please sign in again to generate captions.")
                    }
                    res.code in 200..299 -> {
                        val parsed = parseWhisperCaptionsJson(
                            body = res.body,
                            fallbackLanguage = if (cleanLang.isEmpty() || cleanLang == "auto") "en" else cleanLang,
                            fallbackDurationSec = audioDurationSeconds,
                            projectId = projectId,
                            audioAssetId = audioAssetId,
                        )
                        if (parsed == null || (parsed.segments.isEmpty() && parsed.fullTranscript.isBlank())) {
                            CaptionsGenerateResult.Error("Caption generation failed: No spoken speech or valid timestamps were returned.")
                        } else {
                            val responseAaCredits = parseTranscribedAutoAssembleCredits(res.body)
                            val refreshedAaCredits = responseAaCredits
                                ?: fetchCreditBalancesInternal(status.url, key, activeSession)?.autoAssembleCreditsRemaining
                            if (refreshedAaCredits != null) saveAutoAssembleCreditsRemaining(refreshedAaCredits)
                            CaptionsGenerateResult.Success(parsed, refreshedAaCredits)
                        }
                    }
                    else -> {
                        val (errCode, errMsg) = parseSupabaseStorageError(res.code, res.body)
                        val signedPathPrefix = signedAudioUrl.substringBefore('?')
                        val diagMsg = buildString {
                            append(errMsg)
                            append(" | signedUrlPrefix=").append(signedPathPrefix)
                            if (res.body.isNotBlank()) {
                                append(" | raw=").append(res.body.trim().take(300))
                            }
                        }
                        val categorized = classifyStorageFailure(
                            stage = "WHISPERX",
                            httpCode = res.code,
                            supabaseErrorCode = errCode,
                            supabaseErrorMessage = errMsg,
                            fallbackDetail = "HTTP ${res.code}",
                        )
                        logCaptionDiagnostic(
                            level = Log.ERROR,
                            message = categorized,
                            httpStatus = res.code,
                            errorCode = errCode,
                            errorMessage = diagMsg,
                            uploadPath = uploadedPath,
                            mimeType = prepared.mimeType,
                            fileSizeBytes = prepared.file.length(),
                            hasAuthSession = activeSession.accessToken.isNotBlank(),
                            upsert = false,
                        )
                        val providerStatus = parseProviderStatusInt(res.body)
                        CaptionsGenerateResult.Error(
                            message = categorized,
                            canFallbackToWav = prepared.extension != "wav" && providerStatus !in setOf(401, 403),
                        )
                    }
                }
            }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                val detail = ex.message ?: "Network error during caption generation"
                val categorized = "Caption generation failed: $detail"
                logCaptionDiagnostic(
                    level = Log.ERROR,
                    message = categorized,
                    httpStatus = null,
                    errorCode = ex.javaClass.simpleName,
                    errorMessage = detail,
                    uploadPath = uploadedPath,
                    mimeType = prepared.mimeType,
                    fileSizeBytes = prepared.file.length(),
                    hasAuthSession = activeSession.accessToken.isNotBlank(),
                    upsert = false,
                )
                CaptionsGenerateResult.Error(categorized)
            }
        } finally {
            if (prepared.shouldDeleteTempFile) {
                runCatching { prepared.file.delete() }
            }
        }
    }

    private fun prepareAudioForCaptionUpload(
        audioPathOrUri: String,
        mimeHint: String?,
    ): Result<PreparedUploadAudio> = runCatching {
        val raw = audioPathOrUri.trim()
        if (raw.isEmpty()) {
            throw IllegalArgumentException("Audio URI could not be read: source path is empty.")
        }

        if (raw.startsWith("content://", ignoreCase = true)) {
            val uri = Uri.parse(raw)
            val resolver = appContext.contentResolver
            val resolverMime = runCatching { resolver.getType(uri) }.getOrNull()
            val displayName = queryContentDisplayName(uri)
            val tmpDir = File(appContext.cacheDir, "caption_uploads").apply { mkdirs() }
            val tempFile = File(tmpDir, "uri_audio_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.tmp")
            try {
                resolver.openInputStream(uri)?.use { input ->
                    tempFile.outputStream().use { output -> input.copyTo(output, 16_384) }
                } ?: throw IOException("Audio URI could not be read: ContentResolver returned null stream.")

                if (!tempFile.isFile || tempFile.length() == 0L) {
                    throw IOException("Audio URI could not be read: copied audio stream was empty.")
                }

                val header = readFileHeader(tempFile, 64)
                val spec = resolveAudioUploadSpec(
                    fileNameOrPath = displayName.ifBlank { uri.lastPathSegment.orEmpty() },
                    contentResolverMime = resolverMime ?: mimeHint,
                    bytesHeader = header,
                ) ?: throw IllegalArgumentException(
                    "Invalid MIME type: Unsupported audio format (${resolverMime ?: displayName.ifBlank { "unknown" }})."
                )

                val renamed = File(tmpDir, "${tempFile.nameWithoutExtension}.${spec.extension}")
                val finalFile = if (tempFile.renameTo(renamed)) renamed else tempFile
                PreparedUploadAudio(
                    file = finalFile,
                    mimeType = spec.mimeType,
                    extension = spec.extension,
                    shouldDeleteTempFile = true,
                )
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                throw t
            }
        } else {
            val file = File(raw)
            if (!file.isFile || !file.canRead() || file.length() == 0L) {
                throw IOException("Audio URI could not be read: prepared voiceover file is missing or empty.")
            }
            val header = readFileHeader(file, 64)
            val spec = resolveAudioUploadSpec(
                fileNameOrPath = file.name,
                contentResolverMime = mimeHint,
                bytesHeader = header,
            ) ?: throw IllegalArgumentException(
                "Invalid MIME type: Unsupported audio format (${mimeHint ?: file.extension.ifBlank { "unknown" }})."
            )
            PreparedUploadAudio(
                file = file,
                mimeType = spec.mimeType,
                extension = spec.extension,
                shouldDeleteTempFile = false,
            )
        }
    }

    private fun queryContentDisplayName(uri: Uri): String =
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull().orEmpty()

    private fun readFileHeader(file: File, maxBytes: Int): ByteArray =
        runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else if (read == buf.size) buf else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))

    private fun uploadAudioAndSignForTranscription(
        baseUrl: String,
        apiKey: String,
        session: SupabaseSession,
        prepared: PreparedUploadAudio,
        projectId: String,
    ): StorageUploadOutcome {
        val objectPath = buildTranscriptionUploadPath(
            userId = session.profile.userId,
            projectId = projectId,
            extension = prepared.extension,
        )
        val encodedPath = objectPath.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val bucket = TRANSCRIPTION_UPLOAD_BUCKET
        val uploadUrl = "$baseUrl/storage/v1/object/$bucket/$encodedPath"
        val fileSize = prepared.file.length()
        val hasAuthSession = session.accessToken.isNotBlank()
        val useUpsert = false

        logCaptionDiagnostic(
            level = Log.INFO,
            message = "Starting Supabase Storage upload",
            httpStatus = null,
            errorCode = null,
            errorMessage = null,
            uploadPath = objectPath,
            mimeType = prepared.mimeType,
            fileSizeBytes = fileSize,
            hasAuthSession = hasAuthSession,
            upsert = useUpsert,
        )

        val uploadRes = try {
            uploadFileBinary(
                url = uploadUrl,
                apiKey = apiKey,
                bearer = session.accessToken,
                contentType = prepared.mimeType,
                file = prepared.file,
                upsert = useUpsert,
            )
        } catch (ex: IOException) {
            val detail = ex.message ?: "Network I/O error"
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = "Storage upload threw IOException",
                httpStatus = null,
                errorCode = ex.javaClass.simpleName,
                errorMessage = detail,
                uploadPath = objectPath,
                mimeType = prepared.mimeType,
                fileSizeBytes = fileSize,
                hasAuthSession = hasAuthSession,
                upsert = useUpsert,
            )
            return StorageUploadOutcome.Failure("Upload failed: $detail")
        }

        if (uploadRes.code !in 200..299) {
            val (errCode, errMsg) = parseSupabaseStorageError(uploadRes.code, uploadRes.body)
            val categorized = classifyStorageFailure(
                stage = "UPLOAD",
                httpCode = uploadRes.code,
                supabaseErrorCode = errCode,
                supabaseErrorMessage = errMsg,
                fallbackDetail = "HTTP ${uploadRes.code}",
            )
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = categorized,
                httpStatus = uploadRes.code,
                errorCode = errCode,
                errorMessage = errMsg,
                uploadPath = objectPath,
                mimeType = prepared.mimeType,
                fileSizeBytes = fileSize,
                hasAuthSession = hasAuthSession,
                upsert = useUpsert,
            )
            val authFailed = uploadRes.code == 401 ||
                categorized.startsWith("Storage authentication failed")
            return StorageUploadOutcome.Failure(categorized, authFailed = authFailed)
        }

        val signEndpoint = "$baseUrl/storage/v1/object/sign/$bucket/$encodedPath"
        val signRes = try {
            request(
                method = "POST",
                url = signEndpoint,
                apiKey = apiKey,
                bearer = session.accessToken,
                body = JSONObject().put("expiresIn", 3600).toString(),
            )
        } catch (ex: IOException) {
            val detail = ex.message ?: "Network I/O error"
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = "Signed URL request threw IOException",
                httpStatus = null,
                errorCode = ex.javaClass.simpleName,
                errorMessage = detail,
                uploadPath = objectPath,
                mimeType = prepared.mimeType,
                fileSizeBytes = fileSize,
                hasAuthSession = hasAuthSession,
                upsert = useUpsert,
            )
            return StorageUploadOutcome.Failure("Signed URL creation failed: $detail")
        }

        if (signRes.code !in 200..299) {
            val (errCode, errMsg) = parseSupabaseStorageError(signRes.code, signRes.body)
            val categorized = classifyStorageFailure(
                stage = "SIGN",
                httpCode = signRes.code,
                supabaseErrorCode = errCode,
                supabaseErrorMessage = errMsg,
                fallbackDetail = "HTTP ${signRes.code}",
            )
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = categorized,
                httpStatus = signRes.code,
                errorCode = errCode,
                errorMessage = errMsg,
                uploadPath = objectPath,
                mimeType = prepared.mimeType,
                fileSizeBytes = fileSize,
                hasAuthSession = hasAuthSession,
                upsert = useUpsert,
            )
            return StorageUploadOutcome.Failure(
                message = categorized,
                authFailed = signRes.code == 401 || categorized.startsWith("Storage authentication failed"),
            )
        }

        val signObj = runCatching { JSONObject(signRes.body.trim()) }.getOrNull()
        val rawSigned = signObj?.optString("signedURL", "")?.ifBlank { signObj.optString("signedUrl", "") }?.trim().orEmpty()
        if (rawSigned.isEmpty()) {
            val errMsg = "Supabase returned an empty signedURL payload."
            logCaptionDiagnostic(
                level = Log.ERROR,
                message = "Signed URL creation failed: empty response",
                httpStatus = signRes.code,
                errorCode = "empty_signed_url",
                errorMessage = errMsg,
                uploadPath = objectPath,
                mimeType = prepared.mimeType,
                fileSizeBytes = fileSize,
                hasAuthSession = hasAuthSession,
                upsert = useUpsert,
            )
            return StorageUploadOutcome.Failure("Signed URL creation failed: $errMsg")
        }

        val resolvedSignedUrl = resolveSignedStorageUrl(baseUrl, rawSigned)
        logCaptionDiagnostic(
            level = Log.INFO,
            message = "Storage upload and signed URL succeeded",
            httpStatus = signRes.code,
            errorCode = null,
            errorMessage = null,
            uploadPath = objectPath,
            mimeType = prepared.mimeType,
            fileSizeBytes = fileSize,
            hasAuthSession = hasAuthSession,
            upsert = useUpsert,
        )
        return StorageUploadOutcome.Success(signedUrl = resolvedSignedUrl, objectPath = objectPath)
    }

    private fun uploadFileBinary(
        url: String,
        apiKey: String,
        bearer: String,
        contentType: String,
        file: File,
        upsert: Boolean,
    ): HttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 90_000
            doOutput = true
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("x-upsert", if (upsert) "true" else "false")
        }
        return try {
            file.inputStream().use { input ->
                conn.outputStream.use { output -> input.copyTo(output, 16_384) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun logCaptionDiagnostic(
        level: Int,
        message: String,
        httpStatus: Int?,
        errorCode: String?,
        errorMessage: String?,
        uploadPath: String,
        mimeType: String,
        fileSizeBytes: Long,
        hasAuthSession: Boolean,
        upsert: Boolean,
    ) {
        val summary = buildString {
            append(message)
            append(" | bucket=").append(TRANSCRIPTION_UPLOAD_BUCKET)
            append(" | httpStatus=").append(httpStatus?.toString() ?: "none")
            append(" | errorCode=").append(errorCode ?: "none")
            append(" | errorMessage=").append(errorMessage?.take(300) ?: "none")
            append(" | uploadPath=").append(uploadPath.ifBlank { "none" })
            append(" | mimeType=").append(mimeType.ifBlank { "none" })
            append(" | fileSizeBytes=").append(fileSizeBytes)
            append(" | hasAuthSession=").append(hasAuthSession)
            append(" | upsert=").append(upsert)
        }
        runCatching {
            when (level) {
                Log.ERROR -> Log.e(TAG_CAPTION_UPLOAD, summary)
                else -> Log.i(TAG_CAPTION_UPLOAD, summary)
            }
        }
    }

    private data class ResolvedAudio(
        val audioBytes: ByteArray,
        val extension: String,
        val samplePath: String? = null,
        val ttsCreditsRemaining: Long? = null,
    )

    private fun resolveAudioPayload(
        baseUrl: String,
        apiKey: String,
        accessToken: String?,
        response: BinaryHttpResponse,
        fallbackExt: String,
    ): ResolvedAudio? {
        val bytes = response.bytes
        if (bytes.isEmpty()) return null
        val ct = response.contentType.lowercase(Locale.US)
        val looksLikeJson = ct.contains("application/json") || ct.contains("text/json") ||
            firstNonSpaceByte(bytes) == '{'.code.toByte()

        if (!looksLikeJson) {
            val ext = detectAudioExtension(ct, bytes) ?: fallbackExt
            return ResolvedAudio(audioBytes = bytes, extension = ext)
        }

        val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: return null
        val credits = extractTtsCreditsFromObject(json, allowGenericFallback = true)
        val samplePath = json.optString("sample_path", "").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }
        val formatHint = json.optString("format", "")
            .ifBlank { json.optString("mime_type", "") }
            .ifBlank { json.optString("content_type", "") }

        val b64 = json.optString("audio_base64", "")
            .ifBlank { json.optString("audio", "") }
            .trim()
        if (b64.isNotEmpty()) {
            val cleanB64 = b64.substringAfter("base64,", b64)
            val decoded = runCatching { Base64.decode(cleanB64, Base64.DEFAULT) }.getOrNull()
            if (decoded != null && decoded.isNotEmpty()) {
                val ext = detectAudioExtension(formatHint, decoded) ?: fallbackExt
                return ResolvedAudio(decoded, ext, samplePath, credits)
            }
        }

        val audioUrl = json.optString("sample_url", "")
            .ifBlank { json.optString("audio_url", "") }
            .ifBlank { json.optString("signed_url", "") }
            .ifBlank { json.optString("public_url", "") }
            .ifBlank { json.optString("url", "") }
            .trim()
        if (audioUrl.isNotEmpty()) {
            val resolvedUrl = if (audioUrl.startsWith("/")) "$baseUrl$audioUrl" else audioUrl
            val downloaded = downloadUrl(resolvedUrl, baseUrl, apiKey, accessToken)
            if (downloaded != null && downloaded.code in 200..299 && downloaded.bytes.isNotEmpty()) {
                val ext = detectAudioExtension(downloaded.contentType.ifBlank { formatHint }, downloaded.bytes, resolvedUrl) ?: fallbackExt
                return ResolvedAudio(downloaded.bytes, ext, samplePath, credits)
            }
        }

        if (samplePath != null) {
            val downloaded = downloadSampleFromStorage(baseUrl, apiKey, accessToken, samplePath)
            if (downloaded != null && downloaded.bytes.isNotEmpty()) {
                val ext = detectAudioExtension(downloaded.contentType.ifBlank { formatHint }, downloaded.bytes, samplePath) ?: fallbackExt
                return ResolvedAudio(downloaded.bytes, ext, samplePath, credits)
            }
        }
        return null
    }

    private fun downloadSampleFromStorage(
        baseUrl: String,
        apiKey: String,
        accessToken: String?,
        samplePath: String,
    ): BinaryHttpResponse? {
        val publicUrl = buildVoiceSampleUrl(baseUrl, samplePath, authenticated = false)
        val first = downloadUrl(publicUrl, baseUrl, apiKey, accessToken = null)
        if (first != null && first.code in 200..299 && first.bytes.isNotEmpty()) {
            return first
        }
        if (!accessToken.isNullOrBlank() && !samplePath.startsWith("http")) {
            val authUrl = buildVoiceSampleUrl(baseUrl, samplePath, authenticated = true)
            val second = downloadUrl(authUrl, baseUrl, apiKey, accessToken)
            if (second != null && second.code in 200..299 && second.bytes.isNotEmpty()) {
                return second
            }
        }
        return null
    }

    private fun downloadUrl(
        url: String,
        baseUrl: String,
        apiKey: String,
        accessToken: String?,
    ): BinaryHttpResponse? = runCatching {
        val sameHost = url.startsWith(baseUrl)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 30_000
            if (sameHost) {
                setRequestProperty("apikey", apiKey)
                if (!accessToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $accessToken")
                }
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val data = stream?.use { it.readBytes() } ?: ByteArray(0)
            BinaryHttpResponse(code, conn.contentType.orEmpty(), data)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun ensureFreshSession(baseUrl: String, apiKey: String, session: SupabaseSession): SupabaseSession? {
        val nowSec = System.currentTimeMillis() / 1000L
        if (session.expiresAtSec <= 0L || session.expiresAtSec > nowSec + 60L) {
            return session
        }
        return forceRefreshSession(baseUrl, apiKey, session) ?: session
    }

    private fun forceRefreshSession(baseUrl: String, apiKey: String, session: SupabaseSession): SupabaseSession? {
        if (session.refreshToken.isBlank()) return null
        val payload = JSONObject().put("refresh_token", session.refreshToken).toString()
        val res = runCatching {
            request(
                method = "POST",
                url = "$baseUrl/auth/v1/token?grant_type=refresh_token",
                apiKey = apiKey,
                bearer = apiKey,
                body = payload,
            )
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val refreshed = parseSessionJson(
            res.body,
            fallbackEmail = session.profile.email,
            fallbackName = session.profile.displayName,
        ) ?: return null
        saveSession(refreshed)
        return refreshed
    }

    private fun saveSession(session: SupabaseSession) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putLong(KEY_EXPIRES_AT, session.expiresAtSec)
            .putString(KEY_USER_ID, session.profile.userId)
            .putString(KEY_EMAIL, session.profile.email)
            .putString(KEY_DISPLAY_NAME, session.profile.displayName)
            .putString(KEY_CREATED_AT, session.profile.createdAt)
            .putString(KEY_LAST_SIGN_IN, session.profile.lastSignInAt)
            .putBoolean(KEY_EMAIL_CONFIRMED, session.profile.emailConfirmed)
            .apply()
    }

    private fun saveCreditBalances(balances: CreditBalances) {
        val editor = prefs.edit()
        balances.ttsCreditsRemaining?.let { editor.putLong(KEY_TTS_CREDITS_REMAINING, it) }
        balances.autoAssembleCreditsRemaining?.let { editor.putLong(KEY_AUTO_ASSEMBLE_CREDITS_REMAINING, it) }
        editor.apply()
    }

    private fun saveTtsCreditsRemaining(credits: Long) {
        prefs.edit().putLong(KEY_TTS_CREDITS_REMAINING, credits).apply()
    }

    private fun saveAutoAssembleCreditsRemaining(credits: Long) {
        prefs.edit().putLong(KEY_AUTO_ASSEMBLE_CREDITS_REMAINING, credits).apply()
    }

    private fun request(
        method: String,
        url: String,
        apiKey: String,
        bearer: String,
        body: String?,
        readTimeoutMs: Int = 20_000,
    ): HttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = readTimeoutMs
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } catch (ex: IOException) {
            throw ex
        } finally {
            conn.disconnect()
        }
    }

    private fun requestBytes(
        method: String,
        url: String,
        apiKey: String,
        bearer: String,
        body: String?,
        readTimeoutMs: Int = 30_000,
    ): BinaryHttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Accept", "*/*")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            BinaryHttpResponse(code, conn.contentType.orEmpty(), bytes)
        } catch (ex: IOException) {
            throw ex
        } finally {
            conn.disconnect()
        }
    }

    private fun previewCacheFile(cacheDir: File, voiceId: String, samplePath: String, extOverride: String? = null): File {
        val safeVoice = voiceId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val ext = extOverride ?: samplePath.substringAfterLast('.', "").lowercase(Locale.US)
            .takeIf { it in setOf("mp3", "wav", "ogg", "oga", "m4a", "aac", "flac") }
            ?: "mp3"
        val hash = samplePath.hashCode().toUInt().toString(16)
        return File(cacheDir, "${safeVoice}_$hash.$ext")
    }

    private fun nextSpeechOutputFile(dir: File, ext: String): File {
        dir.mkdirs()
        val cleanExt = ext.trimStart('.').lowercase(Locale.US).ifBlank { "mp3" }
        var n = 1
        while (true) {
            val candidate = File(dir, "Speech $n.$cleanExt")
            val anyExisting = listOf("wav", "mp3", "m4a", "ogg", "aac", "flac").any {
                File(dir, "Speech $n.$it").exists()
            }
            if (!candidate.exists() && !anyExisting) return candidate
            n++
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    companion object {
        const val TRANSCRIPTION_UPLOAD_BUCKET = "transcription-uploads"
        private const val TAG_CAPTION_UPLOAD = "VydraCaptionUpload"
        private const val PREFS_NAME = "vydra_supabase"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_EMAIL = "email"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_CREATED_AT = "created_at"
        private const val KEY_LAST_SIGN_IN = "last_sign_in"
        private const val KEY_EMAIL_CONFIRMED = "email_confirmed"
        private const val KEY_EXPIRES_AT = "expires_at_sec"
        private const val KEY_CREDITS_REMAINING = "credits_remaining"
        private const val KEY_TTS_CREDITS_REMAINING = "tts_credits_remaining"
        private const val KEY_AUTO_ASSEMBLE_CREDITS_REMAINING = "auto_assemble_credits_remaining"
        private const val PLACEHOLDER_KEY = "YOUR_SUPABASE_PUBLISHABLE_KEY"

        data class AudioUploadSpec(
            val extension: String,
            val mimeType: String,
        )

        private val TRANSCRIPTION_ALLOWED_MIMES = setOf(
            "audio/mp3",
            "audio/mpeg",
            "audio/mp4",
            "audio/aac",
            "audio/m4a",
            "audio/x-m4a",
            "audio/wav",
            "audio/x-wav",
            "audio/ogg",
            "audio/opus",
            "audio/webm",
            "audio/flac",
            "audio/3gpp",
        )

        fun buildTranscriptionUploadPath(
            userId: String,
            projectId: String,
            extension: String,
            timestampMs: Long = System.currentTimeMillis(),
            uniqueSuffix: String = UUID.randomUUID().toString().take(6),
        ): String {
            val cleanUser = userId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "user" }
            val cleanProj = projectId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "project" }
            val cleanExt = extension.trimStart('.').lowercase(Locale.US).ifBlank { "wav" }
            val suffix = uniqueSuffix.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
            val leaf = if (suffix.isNotEmpty()) "${timestampMs}_$suffix.$cleanExt" else "$timestampMs.$cleanExt"
            return "$cleanUser/$cleanProj/$leaf"
        }

        fun canonicalAudioMimeForExtension(ext: String): String? = when (ext.trimStart('.').lowercase(Locale.US)) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/m4a"
            "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "webm", "weba" -> "audio/webm"
            "flac" -> "audio/flac"
            "3gp", "3gpp" -> "audio/3gpp"
            else -> null
        }

        fun resolveAudioUploadSpec(
            fileNameOrPath: String,
            contentResolverMime: String?,
            bytesHeader: ByteArray = ByteArray(0),
        ): AudioUploadSpec? {
            val normalizedMime = normalizeMimeType(contentResolverMime)
            // Ignore bogus/invalid MIME types like audio/x-view or generic binary placeholders.
            val trustedExplicitMime = normalizedMime?.takeIf {
                it in TRANSCRIPTION_ALLOWED_MIMES ||
                    it == "audio/wave" ||
                    it == "audio/vnd.wave" ||
                    it == "application/ogg" ||
                    it == "audio/x-flac"
            }

            if (normalizedMime != null &&
                !isGenericBinaryMime(normalizedMime) &&
                trustedExplicitMime == null
            ) {
                return null
            }

            val extFromBytes = detectAudioExtensionFromBytes(bytesHeader)
            val extFromName = fileNameOrPath.substringBefore('?').substringAfterLast('.', "")
                .lowercase(Locale.US)
                .takeIf { it in setOf("mp3", "m4a", "mp4", "aac", "wav", "ogg", "oga", "opus", "webm", "weba", "flac", "3gp", "3gpp") }
            val extFromMime = supportedAudioExtensionForMimeType(trustedExplicitMime)

            val chosenExt = when {
                extFromBytes != null -> {
                    // Preserve .m4a when container is ISO ftyp MP4 audio, or .3gp if named .3gp, or .opus when OggS + opus
                    if (extFromBytes == "m4a" && extFromName in setOf("m4a", "mp4", "3gp", "3gpp")) extFromName!!
                    else if (extFromBytes == "ogg" && (extFromName == "opus" || trustedExplicitMime == "audio/opus")) "opus"
                    else extFromBytes
                }
                extFromMime != null -> extFromMime
                extFromName != null -> extFromName
                else -> return null
            }

            val chosenMime = when {
                trustedExplicitMime in TRANSCRIPTION_ALLOWED_MIMES -> {
                    // Only keep the declared MIME if it agrees with detected bytes (e.g. don't label WAV bytes audio/mpeg)
                    if (extFromBytes == null ||
                        supportedAudioExtensionForMimeType(trustedExplicitMime) == chosenExt ||
                        (chosenExt == "m4a" && trustedExplicitMime in setOf("audio/mp4", "audio/m4a", "audio/x-m4a")) ||
                        (chosenExt == "opus" && trustedExplicitMime in setOf("audio/opus", "audio/ogg"))
                    ) {
                        trustedExplicitMime!!
                    } else {
                        canonicalAudioMimeForExtension(chosenExt) ?: return null
                    }
                }
                trustedExplicitMime == "audio/wave" || trustedExplicitMime == "audio/vnd.wave" -> "audio/wav"
                trustedExplicitMime == "application/ogg" -> if (chosenExt == "opus") "audio/opus" else "audio/ogg"
                trustedExplicitMime == "audio/x-flac" -> "audio/flac"
                else -> canonicalAudioMimeForExtension(chosenExt) ?: return null
            }

            return AudioUploadSpec(extension = chosenExt, mimeType = chosenMime)
        }

        private fun parseProviderStatusInt(rawBody: String): Int? {
            val obj = runCatching { JSONObject(rawBody.trim()) }.getOrNull() ?: return null
            for (k in listOf("providerStatus", "provider_status", "upstream_status", "upstreamStatus")) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.optInt(k, -1)
                    if (v in 100..599) return v
                }
            }
            return null
        }

        fun parseSupabaseStorageError(httpCode: Int, rawBody: String): Pair<String, String> {
            val trimmed = rawBody.trim()
            if (trimmed.isEmpty()) return httpCode.toString() to ""
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null) {
                val errCode = obj.optString("error", "")
                    .ifBlank { obj.optString("code", "") }
                    .ifBlank { obj.optString("statusCode", "") }
                    .trim()
                    .ifBlank { httpCode.toString() }
                val primaryMsg = obj.optString("message", "")
                    .ifBlank { obj.optString("msg", "") }
                    .ifBlank { obj.optString("error_description", "") }
                    .ifBlank { obj.optString("details", "") }
                    .ifBlank { obj.optString("detail", "") }
                    .ifBlank { obj.optString("reason", "") }
                    .ifBlank { obj.optString("whisperx_error", "") }
                    .ifBlank { obj.optString("upstream_error", "") }
                    .ifBlank { obj.optString("upstreamError", "") }
                    .ifBlank { obj.optString("body", "") }
                    .ifBlank { obj.optString("hint", "") }
                    .trim()
                val upstreamStatus = obj.optString("providerStatus", "")
                    .ifBlank { obj.optString("provider_status", "") }
                    .ifBlank { obj.optString("upstream_status", "") }
                    .ifBlank { obj.optString("upstreamStatus", "") }
                    .ifBlank { obj.optString("status", "") }
                    .trim()
                    .takeIf { it.isNotEmpty() && it != httpCode.toString() }
                val errMsg = when {
                    primaryMsg.isNotEmpty() && upstreamStatus != null && upstreamStatus !in primaryMsg ->
                        "$primaryMsg [upstream $upstreamStatus]"
                    primaryMsg.isNotEmpty() -> primaryMsg
                    upstreamStatus != null -> "$errCode [upstream $upstreamStatus]"
                    else -> obj.optString("error", "").trim()
                }
                return errCode to errMsg
            }
            return httpCode.toString() to trimmed.take(240)
        }

        fun classifyStorageFailure(
            stage: String,
            httpCode: Int,
            supabaseErrorCode: String,
            supabaseErrorMessage: String,
            fallbackDetail: String = "",
        ): String {
            val codeLower = supabaseErrorCode.lowercase(Locale.US)
            val msgLower = supabaseErrorMessage.lowercase(Locale.US)
            val detail = supabaseErrorMessage.ifBlank {
                supabaseErrorCode.takeIf { it.isNotBlank() && it != httpCode.toString() }.orEmpty()
            }.ifBlank { fallbackDetail }
            val suffix = if (detail.isNotBlank()) " ($detail)" else ""

            return when {
                httpCode == 401 ||
                    "jwt expired" in msgLower ||
                    "invalid jwt" in msgLower ||
                    "invalid_token" in codeLower ||
                    "not authenticated" in msgLower -> "Storage authentication failed$suffix"

                httpCode == 409 ||
                    codeLower == "duplicate" ||
                    "already exists" in msgLower ||
                    "duplicate" in msgLower -> "Storage object already exists$suffix"

                httpCode == 415 ||
                    codeLower == "invalidmimetype" ||
                    "mime type" in msgLower ||
                    "content-type" in msgLower ||
                    "not supported" in msgLower && "mime" in msgLower -> "Invalid MIME type$suffix"

                httpCode == 403 ||
                    codeLower == "unauthorized" ||
                    codeLower == "accessdenied" ||
                    "row-level security" in msgLower ||
                    "permission" in msgLower ||
                    "policy" in msgLower -> "Storage permission denied$suffix"

                stage == "SIGN" -> "Signed URL creation failed$suffix"
                stage == "WHISPERX" -> "Caption generation failed$suffix"
                else -> "Upload failed$suffix"
            }
        }

        fun parseConfigStatus(rawUrl: String, rawKey: String): SupabaseConfigStatus {
            val url = rawUrl.trim().trimEnd('/')
            val key = rawKey.trim()
            val isPlaceholder = key.equals(PLACEHOLDER_KEY, ignoreCase = true)
            val hasKey = key.isNotEmpty()
            return SupabaseConfigStatus(url = url, hasKey = hasKey, isPlaceholder = isPlaceholder)
        }

        fun formatCredits(credits: Long): String =
            NumberFormat.getIntegerInstance(Locale.US).format(credits)

        fun parseCreditBalancesJson(body: String): CreditBalances? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            val obj = if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                if (arr.length() == 0) return null
                arr.optJSONObject(0) ?: return null
            } else {
                runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            }
            val tts = extractTtsCreditsFromObject(obj, allowGenericFallback = false)
            val aa = extractAutoAssembleCreditsFromObject(obj, allowGenericFallback = false)
            if (tts == null && aa == null) return null
            return CreditBalances(ttsCreditsRemaining = tts, autoAssembleCreditsRemaining = aa)
        }

        internal fun parseTranscribedAutoAssembleCredits(body: String): Long? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            val obj = if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                if (arr.length() == 0) return null
                arr.optJSONObject(0) ?: return null
            } else {
                runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            }
            return extractAutoAssembleCreditsFromObject(obj, allowGenericFallback = true)
        }

        private fun extractLongFromKeys(obj: JSONObject, keys: List<String>): Long? {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.optLong(k, Long.MIN_VALUE)
                    if (v != Long.MIN_VALUE) return v
                }
            }
            return null
        }

        private fun extractTtsCreditsFromObject(obj: JSONObject, allowGenericFallback: Boolean): Long? {
            val primary = listOf("tts_credits_remaining", "ttsCreditsRemaining")
            extractLongFromKeys(obj, primary)?.let { return it }
            if (allowGenericFallback) {
                extractLongFromKeys(obj, listOf("credits_remaining", "remaining_credits"))?.let { return it }
            }
            return null
        }

        private fun extractAutoAssembleCreditsFromObject(obj: JSONObject, allowGenericFallback: Boolean): Long? {
            val primary = listOf("auto_assemble_credits_remaining", "autoAssembleCreditsRemaining")
            extractLongFromKeys(obj, primary)?.let { return it }
            if (allowGenericFallback) {
                extractLongFromKeys(obj, listOf("credits_remaining", "remaining_credits"))?.let { return it }
            }
            return null
        }

        fun parseVoiceCatalogJson(body: String): List<CatalogVoice> {
            val arr = runCatching { JSONArray(body.trim()) }.getOrNull() ?: return emptyList()
            val out = ArrayList<CatalogVoice>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val active = if (obj.has("active") && !obj.isNull("active")) obj.optBoolean("active", true) else true
                if (!active) continue
                val id = obj.optString("id", "").trim()
                    .ifBlank { obj.optString("voice_id", "").trim() }
                if (id.isEmpty()) continue
                val displayName = obj.optString("display_name", "").trim()
                    .ifBlank { obj.optString("name", "").trim() }
                    .ifBlank { id }
                val samplePath = obj.optString("sample_path", "").trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                out += CatalogVoice(
                    id = id,
                    displayName = displayName,
                    samplePath = samplePath,
                    active = active,
                )
            }
            return out
        }

        fun buildVoiceSampleUrl(
            baseUrl: String,
            samplePath: String,
            authenticated: Boolean = false,
        ): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val raw = samplePath.trim()
            if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                return raw
            }
            var rel = raw.trimStart('/')
            if (rel.startsWith("voice-samples/")) {
                rel = rel.removePrefix("voice-samples/")
            }
            val encodedPath = rel.split('/').filter { it.isNotEmpty() }
                .joinToString("/") { seg ->
                    URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
                }
            val accessType = if (authenticated) "authenticated" else "public"
            return "$cleanBase/storage/v1/object/$accessType/voice-samples/$encodedPath"
        }

        fun parseVoicePreviewJson(body: String): VoicePreviewPayload? {
            val json = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return null
            fun optNonNull(vararg keys: String): String? {
                for (k in keys) {
                    val v = json.optString(k, "").trim()
                    if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
                }
                return null
            }
            return VoicePreviewPayload(
                sampleUrl = optNonNull("sample_url", "audio_url", "signed_url", "public_url", "url"),
                contentType = optNonNull("content_type", "mime_type", "contentType", "mimeType"),
                samplePath = optNonNull("sample_path", "samplePath"),
                audioBase64 = optNonNull("audio_base64", "audio"),
            )
        }

        fun normalizeMimeType(raw: String?): String? =
            raw?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.US)
                ?.takeIf { it.isNotEmpty() }

        private fun isGenericBinaryMime(mime: String): Boolean =
            mime == "application/octet-stream" || mime == "binary/octet-stream"

        fun supportedAudioExtensionForMimeType(mimeType: String?): String? {
            val normalized = normalizeMimeType(mimeType) ?: return null
            return when (normalized) {
                "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "wav"
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/ogg", "application/ogg" -> "ogg"
                "audio/opus" -> "opus"
                "audio/m4a", "audio/x-m4a" -> "m4a"
                "audio/mp4" -> "mp4"
                "audio/aac" -> "aac"
                "audio/webm" -> "webm"
                "audio/flac", "audio/x-flac" -> "flac"
                "audio/3gpp" -> "3gp"
                else -> null
            }
        }

        private fun resolvePlayableExtension(ext: String, bytes: ByteArray): String {
            // Opus streams inside an Ogg container are safest as .ogg for Android MediaPlayer across API levels.
            if (ext == "opus" && bytes.size >= 4 &&
                bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
                bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
            ) {
                return "ogg"
            }
            return ext
        }

        private fun looksLikeTextPayload(bytes: ByteArray): Boolean {
            val first = firstNonSpaceByte(bytes) ?: return true
            return first == '{'.code.toByte() || first == '<'.code.toByte() || first == '['.code.toByte()
        }

        internal fun isValidCachedAudioFile(file: File): Boolean {
            if (!file.isFile || file.length() < 12L) return false
            val head = ByteArray(32)
            val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
            if (n < 12) return false
            val slice = if (n == head.size) head else head.copyOf(n)
            if (looksLikeTextPayload(slice)) return false
            return detectAudioExtensionFromBytes(slice) != null
        }

        internal fun detectAudioExtensionFromBytes(bytes: ByteArray): String? {
            if (bytes.size >= 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                if (b0 == 'R'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == 'F'.code) {
                    val isWave = bytes.size < 12 || (
                        bytes[8] == 'W'.code.toByte() &&
                            bytes[9] == 'A'.code.toByte() &&
                            bytes[10] == 'V'.code.toByte() &&
                            bytes[11] == 'E'.code.toByte()
                        )
                    if (isWave) return "wav"
                }
                if (b0 == 'I'.code && b1 == 'D'.code && b2 == '3'.code) return "mp3"
                if (b0 == 0xFF && (b1 and 0xF6) == 0xF0) return "aac"
                if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "mp3"
                if (b0 == 'O'.code && b1 == 'g'.code && b2 == 'g'.code && b3 == 'S'.code) {
                    // Check for OpusHead inside first page
                    val ascii = bytes.copyOfRange(0, minOf(bytes.size, 48)).toString(Charsets.ISO_8859_1)
                    return if (ascii.contains("OpusHead")) "opus" else "ogg"
                }
                if (b0 == 'f'.code && b1 == 'L'.code && b2 == 'a'.code && b3 == 'C'.code) return "flac"
                if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return "webm"
                if (bytes.size >= 8 &&
                    bytes[4] == 'f'.code.toByte() &&
                    bytes[5] == 't'.code.toByte() &&
                    bytes[6] == 'y'.code.toByte() &&
                    bytes[7] == 'p'.code.toByte()
                ) {
                    return "m4a"
                }
            }
            return null
        }

        internal fun detectAudioExtension(
            contentType: String,
            bytes: ByteArray,
            pathHint: String = "",
        ): String? {
            detectAudioExtensionFromBytes(bytes)?.let { return it }
            supportedAudioExtensionForMimeType(contentType)?.let { return it }
            val cleanHint = pathHint.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
            if (cleanHint in setOf("wav", "mp3", "ogg", "oga", "opus", "m4a", "mp4", "aac", "webm", "flac", "3gp", "3gpp")) return cleanHint
            return null
        }

        private fun firstNonSpaceByte(bytes: ByteArray): Byte? {
            for (i in 0 until minOf(bytes.size, 64)) {
                val b = bytes[i]
                if (b != ' '.code.toByte() && b != '\n'.code.toByte() && b != '\r'.code.toByte() && b != '\t'.code.toByte()) {
                    return b
                }
            }
            return null
        }

        fun parseSessionJson(
            body: String,
            fallbackEmail: String,
            fallbackName: String = "",
        ): SupabaseSession? {
            val j = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val token = j.optString("access_token", "")
            if (token.isBlank()) return null
            val refresh = j.optString("refresh_token", "")
            val expiresIn = j.optLong("expires_in", 3600L)
            val expiresAt = j.optLong("expires_at", (System.currentTimeMillis() / 1000L) + expiresIn)
            val userObj = j.optJSONObject("user") ?: return null
            val profile = parseUserObject(userObj, fallbackEmail, fallbackName) ?: return null
            return SupabaseSession(
                accessToken = token,
                refreshToken = refresh,
                expiresAtSec = expiresAt,
                profile = profile,
            )
        }

        fun parseUserProfileJson(
            body: String,
            fallbackEmail: String = "",
            fallbackName: String = "",
        ): UserProfile? {
            val j = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val userObj = j.optJSONObject("user") ?: j
            return parseUserObject(userObj, fallbackEmail, fallbackName)
        }

        private fun parseUserObject(
            userObj: JSONObject,
            fallbackEmail: String,
            fallbackName: String,
        ): UserProfile? {
            val userId = userObj.optString("id", "")
            if (userId.isBlank()) return null
            val email = userObj.optString("email", fallbackEmail).ifBlank { fallbackEmail }
            val meta = userObj.optJSONObject("user_metadata")
            val name = meta?.optString("display_name", "")
                ?.ifBlank { meta.optString("full_name", "") }
                ?.ifBlank { meta.optString("name", "") }
                .orEmpty()
                .ifBlank { fallbackName }
            val createdAt = userObj.optString("created_at", "")
            val lastSignIn = userObj.optString("last_sign_in_at", "")
            val confirmed = userObj.optString("email_confirmed_at", "").isNotBlank() ||
                userObj.optString("confirmed_at", "").isNotBlank()
            return UserProfile(
                userId = userId,
                email = email,
                displayName = name,
                createdAt = createdAt,
                lastSignInAt = lastSignIn,
                emailConfirmed = confirmed,
            )
        }

        fun initialsFor(displayName: String, email: String): String {
            val clean = displayName.trim()
            if (clean.isNotEmpty()) {
                val parts = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    return (parts[0].first().uppercase() + parts[1].first().uppercase())
                }
                return clean.take(2).uppercase()
            }
            val handle = email.substringBefore('@').trim()
            return handle.take(2).uppercase().ifBlank { "VY" }
        }

        fun formatIsoDate(iso: String): String {
            val clean = iso.trim()
            if (clean.isEmpty()) return ""
            val trimmedFrac = clean.replace(Regex("\\.\\d+"), "")
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
            )
            for (p in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(p, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(trimmedFrac)
                }.getOrNull()
                if (parsed != null) {
                    return DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault()).format(parsed)
                }
            }
            return clean.substringBefore('T')
        }

        internal fun resolveSignedStorageUrl(baseUrl: String, rawSigned: String): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val raw = rawSigned.trim()
            return when {
                raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
                raw.startsWith("/storage/v1") -> "$cleanBase$raw"
                raw.startsWith("/") -> "$cleanBase/storage/v1$raw"
                else -> "$cleanBase/storage/v1/$raw"
            }
        }

        fun parseWhisperCaptionsJson(
            body: String,
            fallbackLanguage: String = "en",
            fallbackDurationSec: Double = 0.0,
            projectId: String = "",
            audioAssetId: String = "",
        ): TranscriptData? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            val rootObj: JSONObject = when {
                trimmed.startsWith("[") -> {
                    val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                    if (arr.length() == 0) return null
                    arr.optJSONObject(0) ?: return null
                }
                else -> runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            }

            // Unwrap nested envelopes such as {"caption": {...}}, {"data": {...}}, {"result": {...}}
            val payload = listOf("caption", "captions", "transcription", "result", "data", "whisperx")
                .firstNotNullOfOrNull { key ->
                    when (val child = rootObj.opt(key)) {
                        is JSONObject -> child
                        is JSONArray -> child.optJSONObject(0)
                        else -> null
                    }
                } ?: rootObj

            if (payload.optBoolean("error", false) && !payload.has("segments")) return null

            fun optArray(obj: JSONObject, vararg keys: String): JSONArray? {
                for (k in keys) {
                    if (!obj.has(k) || obj.isNull(k)) continue
                    when (val v = obj.opt(k)) {
                        is JSONArray -> return v
                        is String -> {
                            val s = v.trim()
                            if (s.startsWith("[")) {
                                runCatching { JSONArray(s) }.getOrNull()?.let { return it }
                            }
                        }
                    }
                }
                return null
            }

            fun parseDoubleOpt(obj: JSONObject, vararg keys: String): Double? {
                for (k in keys) {
                    if (!obj.has(k) || obj.isNull(k)) continue
                    val d = obj.optDouble(k, Double.NaN)
                    if (d.isFinite()) return if (k.endsWith("_ms", true)) d / 1000.0 else d
                }
                return null
            }

            fun parseWordList(arr: JSONArray?, fallbackStart: Double, fallbackEnd: Double): List<TranscriptWord> {
                if (arr == null || arr.length() == 0) return emptyList()
                val raw = mutableListOf<Triple<String, Double?, Double?>>()
                for (i in 0 until arr.length()) {
                    val jw = arr.optJSONObject(i) ?: continue
                    val token = jw.optString("word", "")
                        .ifBlank { jw.optString("text", "") }
                        .ifBlank { jw.optString("token", "") }
                        .trim()
                    if (token.isEmpty()) continue
                    val s = parseDoubleOpt(jw, "start", "startSec", "start_sec", "start_seconds", "start_ms")
                    val e = parseDoubleOpt(jw, "end", "endSec", "end_sec", "end_seconds", "end_ms")
                    raw += Triple(token, s, e)
                }
                if (raw.isEmpty()) return emptyList()

                // Interpolate any unaligned tokens (e.g. numerals/punctuation without alignment timestamps in WhisperX)
                val out = ArrayList<TranscriptWord>(raw.size)
                var prevEnd = fallbackStart.coerceAtLeast(0.0)
                for (i in raw.indices) {
                    val (token, sOpt, eOpt) = raw[i]
                    val nextKnownStart = ((i + 1) until raw.size)
                        .firstNotNullOfOrNull { idx -> raw[idx].second ?: raw[idx].third }
                        ?: fallbackEnd.coerceAtLeast(prevEnd + 0.05)
                    val s = (sOpt ?: prevEnd).coerceAtLeast(0.0)
                    val defaultDur = ((nextKnownStart - s) / 2.0).coerceIn(0.04, 0.35)
                    val e = (eOpt ?: (s + defaultDur)).coerceAtLeast(s + 0.01)
                    out += TranscriptWord(word = token, startSec = s, endSec = e)
                    prevEnd = e
                }
                return out
            }

            val topLevelWords = parseWordList(
                optArray(payload, "words", "word_timestamps", "wordTimestamps", "word_segments"),
                0.0,
                fallbackDurationSec,
            )

            val segArr = optArray(payload, "segments", "segment_timestamps", "segmentTimestamps", "chunks")
            val parsedSegments = mutableListOf<TranscriptSegment>()
            if (segArr != null) {
                for (i in 0 until segArr.length()) {
                    val js = segArr.optJSONObject(i) ?: continue
                    val rawStart = parseDoubleOpt(js, "start", "startSec", "start_sec", "start_seconds", "start_ms")
                    val rawEnd = parseDoubleOpt(js, "end", "endSec", "end_sec", "end_seconds", "end_ms")
                    val nestedWords = parseWordList(
                        optArray(js, "words", "word_timestamps", "wordTimestamps"),
                        rawStart ?: 0.0,
                        rawEnd ?: fallbackDurationSec,
                    )
                    val segStart = (rawStart ?: nestedWords.firstOrNull()?.startSec ?: 0.0).coerceAtLeast(0.0)
                    val segEnd = (rawEnd ?: nestedWords.lastOrNull()?.endSec ?: (segStart + 0.5)).coerceAtLeast(segStart + 0.01)
                    val segText = js.optString("text", "")
                        .ifBlank { nestedWords.joinToString(" ") { it.word } }
                        .trim()
                    if (segText.isEmpty() && nestedWords.isEmpty()) continue

                    val segWords = if (nestedWords.isNotEmpty()) {
                        nestedWords
                    } else {
                        topLevelWords.filter { it.endSec > segStart - 0.02 && it.startSec < segEnd + 0.02 }
                    }
                    parsedSegments += TranscriptSegment(
                        startSec = segStart,
                        endSec = segEnd,
                        text = segText,
                        words = segWords,
                    )
                }
            }

            if (parsedSegments.isEmpty() && topLevelWords.isNotEmpty()) {
                val segText = payload.optString("full_transcript", "")
                    .ifBlank { payload.optString("transcript", "") }
                    .ifBlank { payload.optString("text", "") }
                    .ifBlank { topLevelWords.joinToString(" ") { it.word } }
                    .trim()
                parsedSegments += TranscriptSegment(
                    startSec = topLevelWords.first().startSec,
                    endSec = topLevelWords.last().endSec,
                    text = segText,
                    words = topLevelWords,
                )
            }

            val fullText = payload.optString("full_transcript", "")
                .ifBlank { payload.optString("fullTranscript", "") }
                .ifBlank { payload.optString("transcript", "") }
                .ifBlank { payload.optString("text", "") }
                .ifBlank { parsedSegments.joinToString(" ") { it.text } }
                .trim()

            if (parsedSegments.isEmpty() && fullText.isEmpty()) return null

            val lang = payload.optString("language", "")
                .ifBlank { rootObj.optString("language", "") }
                .ifBlank { fallbackLanguage }
                .trim()
            val dur = parseDoubleOpt(payload, "audio_duration_seconds", "audioDurationSeconds", "duration")
                ?: fallbackDurationSec
            val recId = payload.optString("id", "")
                .ifBlank { rootObj.optString("caption_id", "") }
                .ifBlank { rootObj.optString("id", "") }
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", true) }
            val resolvedProj = payload.optString("project_id", "")
                .ifBlank { payload.optString("projectId", "") }
                .ifBlank { projectId }
            val resolvedAsset = payload.optString("audio_asset_id", "")
                .ifBlank { payload.optString("audioAssetId", "") }
                .ifBlank { audioAssetId }

            return TranscriptData(
                language = lang,
                fullTranscript = fullText,
                audioDurationSeconds = dur.coerceAtLeast(parsedSegments.lastOrNull()?.endSec ?: 0.0),
                projectId = resolvedProj,
                audioAssetId = resolvedAsset,
                captionRecordId = recId,
                segments = parsedSegments,
            )
        }

        internal fun parseErrorMessage(body: String, code: Int): String {
            val parsed = runCatching {
                val j = JSONObject(body)
                j.optString("msg")
                    .ifBlank { j.optString("error_description") }
                    .ifBlank { j.optString("message") }
                    .ifBlank { j.optString("error") }
                    .ifBlank { j.optString("details") }
            }.getOrNull().orEmpty()
            return parsed.ifBlank { "Supabase error ($code)." }
        }
    }
}
