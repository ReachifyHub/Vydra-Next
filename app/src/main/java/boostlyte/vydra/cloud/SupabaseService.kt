package boostlyte.vydra.cloud

import android.content.Context
import android.content.SharedPreferences
import boostlyte.vydra.BuildConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val isError: Boolean = false,
)

sealed interface SupabaseAuthResult {
    data class SignedIn(val session: SupabaseSession) : SupabaseAuthResult
    data class ConfirmationPending(val message: String) : SupabaseAuthResult
    data class Error(val message: String) : SupabaseAuthResult
}

sealed interface SupabaseProfileResult {
    data class Loaded(val profile: UserProfile) : SupabaseProfileResult
    data class AuthRequired(val message: String) : SupabaseProfileResult
    data class Error(val message: String) : SupabaseProfileResult
}

private data class HttpResponse(val code: Int, val body: String)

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
                    SupabaseProfileResult.Loaded(parsed)
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            SupabaseProfileResult.Error(ex.message ?: "Failed to load profile.")
        }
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
                    SupabaseProfileResult.Loaded(parsed)
                }
                else -> SupabaseProfileResult.Error(parseErrorMessage(res.body, res.code))
            }
        }.getOrElse { ex ->
            SupabaseProfileResult.Error(ex.message ?: "Failed to update display name.")
        }
    }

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

    private fun request(
        method: String,
        url: String,
        apiKey: String,
        bearer: String,
        body: String?,
    ): HttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 20_000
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
        private const val PLACEHOLDER_KEY = "YOUR_SUPABASE_PUBLISHABLE_KEY"

        fun parseConfigStatus(rawUrl: String, rawKey: String): SupabaseConfigStatus {
            val url = rawUrl.trim().trimEnd('/')
            val key = rawKey.trim()
            val isPlaceholder = key.equals(PLACEHOLDER_KEY, ignoreCase = true)
            val hasKey = key.isNotEmpty()
            return SupabaseConfigStatus(url = url, hasKey = hasKey, isPlaceholder = isPlaceholder)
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

        internal fun parseErrorMessage(body: String, code: Int): String {
            val parsed = runCatching {
                val j = JSONObject(body)
                j.optString("msg")
                    .ifBlank { j.optString("error_description") }
                    .ifBlank { j.optString("message") }
                    .ifBlank { j.optString("error") }
            }.getOrNull().orEmpty()
            return parsed.ifBlank { "Supabase error ($code)." }
        }
    }
}
