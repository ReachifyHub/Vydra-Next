package boostlyte.vydra.cloud

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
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
import kotlinx.coroutines.Dispatchers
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

data class AccountState(
    val configured: Boolean = false,
    val profile: UserProfile? = null,
    val creditsRemaining: Long? = null,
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
    data class Loaded(val profile: UserProfile, val creditsRemaining: Long? = null) : SupabaseProfileResult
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
    data class Success(val file: File, val creditsRemaining: Long? = null) : TtsGenerateResult
    data class InsufficientCredits(val message: String) : TtsGenerateResult
    data class AuthRequired(val message: String) : TtsGenerateResult
    data class Error(val message: String) : TtsGenerateResult
}

sealed interface CaptionsGenerateResult {
    data class Success(val transcript: TranscriptData) : CaptionsGenerateResult
    data class AuthRequired(val message: String) : CaptionsGenerateResult
    data class Error(val message: String) : CaptionsGenerateResult
}

private data class HttpResponse(val code: Int, val body: String)

private data class BinaryHttpResponse(
    val code: Int,
    val contentType: String,
    val bytes: ByteArray,
)

class SupabaseService(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    fun currentCreditsRemaining(): Long? =
        if (currentSession() != null && prefs.contains(KEY_CREDITS_REMAINING)) {
            prefs.getLong(KEY_CREDITS_REMAINING, 0L)
        } else {
            null
        }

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
            .apply()
    }

    suspend fun signIn(email: String, password: String): SupabaseAuthResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseAuthResult.Error("Supabase is not configured.")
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
                    ?: return@runCatching SupabaseAuthResult.Error("Invalid auth response from Supabase.")
                saveSession(session)
                fetchCreditsRemainingInternal(status.url, key, session)?.let(::saveCreditsRemaining)
                SupabaseAuthResult.SignedIn(session)
            } else {
                SupabaseAuthResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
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
            return@withContext SupabaseAuthResult.Error("Supabase is not configured.")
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
                    fetchCreditsRemainingInternal(status.url, key, session)?.let(::saveCreditsRemaining)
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
            SupabaseAuthResult.Error(ex.message ?: "Sign up failed. Check your connection.")
        }
    }

    suspend fun fetchProfile(): SupabaseProfileResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseProfileResult.Error("Supabase is not configured.")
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
                    val credits = fetchCreditsRemainingInternal(status.url, key, session)
                    if (credits != null) saveCreditsRemaining(credits)
                    SupabaseProfileResult.Loaded(parsed, credits ?: currentCreditsRemaining())
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            SupabaseProfileResult.Error(ex.message ?: "Failed to load profile.")
        }
    }

    suspend fun fetchCreditsRemaining(): Long? = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) return@withContext null
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession() ?: return@withContext null
        val session = ensureFreshSession(status.url, key, existing) ?: return@withContext null
        val credits = fetchCreditsRemainingInternal(status.url, key, session)
        if (credits != null) saveCreditsRemaining(credits)
        credits
    }

    private fun fetchCreditsRemainingInternal(
        baseUrl: String,
        apiKey: String,
        session: SupabaseSession,
    ): Long? {
        val encodedId = URLEncoder.encode(session.profile.userId, "UTF-8")
        val url = "$baseUrl/rest/v1/profiles?id=eq.$encodedId&select=transcription_credits_remaining"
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
        return parseCreditsRemainingJson(res.body)
    }

    suspend fun updateDisplayName(newName: String): SupabaseProfileResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext SupabaseProfileResult.Error("Supabase is not configured.")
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
                    val credits = fetchCreditsRemainingInternal(status.url, key, session)
                    if (credits != null) saveCreditsRemaining(credits)
                    SupabaseProfileResult.Loaded(parsed, credits ?: currentCreditsRemaining())
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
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
                    val msg = if (parsed.startsWith("Supabase error")) {
                        "Insufficient credits to generate speech."
                    } else {
                        parsed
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

                    val updatedCredits = resolved.creditsRemaining
                        ?: fetchCreditsRemainingInternal(status.url, key, session)
                    if (updatedCredits != null) saveCreditsRemaining(updatedCredits)

                    TtsGenerateResult.Success(file = outFile, creditsRemaining = updatedCredits)
                }
                else -> {
                    val bodyText = res.bytes.toString(Charsets.UTF_8)
                    TtsGenerateResult.Error(parseErrorMessage(bodyText, res.code))
                }
            }
        }.getOrElse { ex ->
            TtsGenerateResult.Error(ex.message ?: "Failed to generate speech.")
        }
    }

    /**
     * Uploads [audioFile] to Supabase Storage to obtain an accessible [audioUrl] and invokes
     * the existing `transcribe-whisper` Edge Function (WhisperX + `video_captions`).
     * Captions are FREE: never deducts transcription credits.
     */
    suspend fun transcribeCaptions(
        audioFile: File,
        audioDurationSeconds: Double,
        projectId: String,
        audioAssetId: String,
        language: String = "auto",
        model: String = "whisper-small",
        isCancelled: () -> Boolean = { false },
        onStage: (Double, String) -> Unit = { _, _ -> },
    ): CaptionsGenerateResult = withContext(Dispatchers.IO) {
        val status = configStatus()
        if (!status.isConfigured) {
            return@withContext CaptionsGenerateResult.Error("Supabase is not configured.")
        }
        if (!audioFile.isFile || audioFile.length() == 0L) {
            return@withContext CaptionsGenerateResult.Error("Prepared voiceover audio file is missing or empty.")
        }
        val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        val existing = currentSession()
            ?: return@withContext CaptionsGenerateResult.AuthRequired("Sign in in Settings to generate captions.")
        val session = ensureFreshSession(status.url, key, existing) ?: run {
            clearLocalSession()
            return@withContext CaptionsGenerateResult.AuthRequired("Session expired. Please sign in again.")
        }
        if (isCancelled()) return@withContext CaptionsGenerateResult.Error("cancelled")

        onStage(0.28, "Uploading audio for captions…")
        val uploadedUrl = uploadAudioForTranscription(
            baseUrl = status.url,
            apiKey = key,
            session = session,
            audioFile = audioFile,
            projectId = projectId,
        ) ?: return@withContext CaptionsGenerateResult.Error(
            "Could not upload voiceover audio to Supabase Storage. Check your connection and storage bucket permissions."
        )
        if (isCancelled()) return@withContext CaptionsGenerateResult.Error("cancelled")

        onStage(0.50, "Transcribing with WhisperX…")
        val cleanLang = language.trim().lowercase(Locale.US)
        val bodyObj = JSONObject()
            .put("audioUrl", uploadedUrl)
            .put("audioDurationSeconds", audioDurationSeconds.coerceAtLeast(0.1))
            .put("projectId", projectId)
            .put("audioAssetId", audioAssetId)
        if (cleanLang.isNotEmpty() && cleanLang != "auto" && cleanLang != "detect") {
            bodyObj.put("language", cleanLang)
        }
        if (model.isNotBlank()) {
            bodyObj.put("speechModel", if (model == "whisper-base") "faster" else "more_accurate")
        }

        runCatching {
            val res = request(
                method = "POST",
                url = "${status.url}/functions/v1/transcribe-whisper",
                apiKey = key,
                bearer = session.accessToken,
                body = bodyObj.toString(),
                readTimeoutMs = 180_000,
            )
            if (isCancelled()) return@runCatching CaptionsGenerateResult.Error("cancelled")
            when {
                res.code == 401 || res.code == 403 -> {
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
                        CaptionsGenerateResult.Error("WhisperX returned no spoken speech or valid timestamps.")
                    } else {
                        CaptionsGenerateResult.Success(parsed)
                    }
                }
                else -> {
                    CaptionsGenerateResult.Error(parseErrorMessage(res.body, res.code))
                }
            }
        }.getOrElse { ex ->
            CaptionsGenerateResult.Error(ex.message ?: "Online caption transcription failed.")
        }
    }

    private fun uploadAudioForTranscription(
        baseUrl: String,
        apiKey: String,
        session: SupabaseSession,
        audioFile: File,
        projectId: String,
    ): String? {
        val buckets = discoverUploadBuckets(baseUrl, apiKey, session.accessToken)
        val ext = audioFile.extension.lowercase(Locale.US).ifBlank { "wav" }
        val mime = when (ext) {
            "m4a", "mp4" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            else -> "audio/wav"
        }
        val safeProj = projectId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "project" }
        val objectPath = "${session.profile.userId}/captions/${safeProj}/voiceover_${System.currentTimeMillis()}.$ext"
        val encodedPath = objectPath.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

        for (bucket in buckets) {
            val encodedBucket = URLEncoder.encode(bucket, "UTF-8").replace("+", "%20")
            val uploadUrl = "$baseUrl/storage/v1/object/$encodedBucket/$encodedPath"
            val code = uploadFileBinary(
                url = uploadUrl,
                apiKey = apiKey,
                bearer = session.accessToken,
                contentType = mime,
                file = audioFile,
            )
            if (code in 200..299) {
                val signed = createSignedStorageUrl(baseUrl, apiKey, session.accessToken, encodedBucket, encodedPath)
                if (signed != null) return signed
                return "$baseUrl/storage/v1/object/public/$encodedBucket/$encodedPath"
            }
        }
        return null
    }

    private fun discoverUploadBuckets(baseUrl: String, apiKey: String, bearer: String): List<String> {
        val preferred = listOf(
            "caption-audio",
            "captions",
            "voiceovers",
            "audio",
            "media",
            "uploads",
            "videos",
            "transcriptions",
            "projects",
            "assets",
        )
        val discovered = runCatching {
            val res = request(
                method = "GET",
                url = "$baseUrl/storage/v1/bucket",
                apiKey = apiKey,
                bearer = bearer,
                body = null,
            )
            if (res.code !in 200..299) return@runCatching emptyList<String>()
            val arr = JSONArray(res.body.trim())
            val names = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val n = obj.optString("id", "").ifBlank { obj.optString("name", "") }.trim()
                if (n.isNotEmpty() && !n.equals("voice-samples", ignoreCase = true)) {
                    names += n
                }
            }
            names
        }.getOrDefault(emptyList())

        val rankedDiscovered = discovered.sortedBy { name ->
            val l = name.lowercase(Locale.US)
            when {
                "caption" in l || "transcrib" in l -> 0
                "voiceover" in l || "audio" in l -> 1
                "media" in l || "upload" in l -> 2
                else -> 3
            }
        }
        return (rankedDiscovered + preferred).distinct()
    }

    private fun createSignedStorageUrl(
        baseUrl: String,
        apiKey: String,
        bearer: String,
        encodedBucket: String,
        encodedPath: String,
    ): String? {
        val signEndpoint = "$baseUrl/storage/v1/object/sign/$encodedBucket/$encodedPath"
        val res = runCatching {
            request(
                method = "POST",
                url = signEndpoint,
                apiKey = apiKey,
                bearer = bearer,
                body = JSONObject().put("expiresIn", 3600).toString(),
            )
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body.trim()) }.getOrNull() ?: return null
        val raw = obj.optString("signedURL", "").ifBlank { obj.optString("signedUrl", "") }.trim()
        if (raw.isEmpty()) return null
        return resolveSignedStorageUrl(baseUrl, raw)
    }

    private fun uploadFileBinary(
        url: String,
        apiKey: String,
        bearer: String,
        contentType: String,
        file: File,
    ): Int = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 90_000
            doOutput = true
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("x-upsert", "true")
        }
        try {
            file.inputStream().use { input ->
                conn.outputStream.use { output -> input.copyTo(output, 16_384) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            runCatching { stream?.use { it.readBytes() } }
            code
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(-1)

    private data class ResolvedAudio(
        val audioBytes: ByteArray,
        val extension: String,
        val samplePath: String? = null,
        val creditsRemaining: Long? = null,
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
        val credits = extractCreditsFromObject(json)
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
        if (session.refreshToken.isBlank()) return session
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

    private fun saveCreditsRemaining(credits: Long) {
        prefs.edit().putLong(KEY_CREDITS_REMAINING, credits).apply()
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
        private const val PLACEHOLDER_KEY = "YOUR_SUPABASE_PUBLISHABLE_KEY"

        fun parseConfigStatus(rawUrl: String, rawKey: String): SupabaseConfigStatus {
            val url = rawUrl.trim().trimEnd('/')
            val key = rawKey.trim()
            val isPlaceholder = key.equals(PLACEHOLDER_KEY, ignoreCase = true)
            val hasKey = key.isNotEmpty()
            return SupabaseConfigStatus(url = url, hasKey = hasKey, isPlaceholder = isPlaceholder)
        }

        fun formatCredits(credits: Long): String =
            NumberFormat.getIntegerInstance(Locale.US).format(credits)

        fun parseCreditsRemainingJson(body: String): Long? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                if (arr.length() == 0) return null
                val obj = arr.optJSONObject(0) ?: return null
                return extractCreditsFromObject(obj)
            }
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            return extractCreditsFromObject(obj)
        }

        private fun extractCreditsFromObject(obj: JSONObject): Long? {
            val keys = listOf("transcription_credits_remaining", "credits_remaining", "remaining_credits")
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.optLong(k, Long.MIN_VALUE)
                    if (v != Long.MIN_VALUE) return v
                }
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
                "audio/mp4", "audio/m4a", "audio/aac", "audio/x-m4a" -> "m4a"
                "audio/flac", "audio/x-flac" -> "flac"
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
                if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "mp3"
                if (b0 == 'O'.code && b1 == 'g'.code && b2 == 'g'.code && b3 == 'S'.code) return "ogg"
                if (b0 == 'f'.code && b1 == 'L'.code && b2 == 'a'.code && b3 == 'C'.code) return "flac"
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
            if (cleanHint in setOf("wav", "mp3", "ogg", "oga", "opus", "m4a", "aac", "flac")) return cleanHint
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
