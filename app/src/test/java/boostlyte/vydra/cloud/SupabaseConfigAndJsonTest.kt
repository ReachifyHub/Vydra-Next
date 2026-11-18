package boostlyte.vydra.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SupabaseConfigAndJsonTest {

    @Test
    fun configStatusValidatesUrlAndPublishableKey() {
        val placeholder = SupabaseService.parseConfigStatus(
            rawUrl = "https://rqnbumhburadomrdmzhp.supabase.co/",
            rawKey = "YOUR_SUPABASE_PUBLISHABLE_KEY",
        )
        assertEquals("https://rqnbumhburadomrdmzhp.supabase.co", placeholder.url)
        assertTrue(placeholder.hasKey)
        assertTrue(placeholder.isPlaceholder)
        assertFalse(placeholder.isConfigured)

        val emptyKey = SupabaseService.parseConfigStatus(
            rawUrl = "https://rqnbumhburadomrdmzhp.supabase.co",
            rawKey = "   ",
        )
        assertFalse(emptyKey.hasKey)
        assertFalse(emptyKey.isConfigured)

        val configured = SupabaseService.parseConfigStatus(
            rawUrl = "https://rqnbumhburadomrdmzhp.supabase.co",
            rawKey = "sb_publishable_TuNGrwbWqxVwv8G6t6GxdA_H89LLk8G",
        )
        assertTrue(configured.isConfigured)
    }

    @Test
    fun sessionAndProfileParsingExtractUserDetails() {
        val sessionJson = """
            {
              "access_token": "tok_abc",
              "refresh_token": "ref_xyz",
              "expires_in": 3600,
              "expires_at": 1800000000,
              "user": {
                "id": "u-123",
                "email": "editor@example.com",
                "email_confirmed_at": "2026-11-18T10:15:30Z",
                "created_at": "2026-11-18T10:00:00.123456Z",
                "last_sign_in_at": "2026-11-18T11:00:00Z",
                "user_metadata": {
                  "display_name": "Ada Lovelace"
                }
              }
            }
        """.trimIndent()
        val s = SupabaseService.parseSessionJson(sessionJson, fallbackEmail = "")
        assertNotNull(s)
        assertEquals("tok_abc", s!!.accessToken)
        assertEquals("ref_xyz", s.refreshToken)
        assertEquals(1800000000L, s.expiresAtSec)
        assertEquals("u-123", s.profile.userId)
        assertEquals("editor@example.com", s.profile.email)
        assertEquals("Ada Lovelace", s.profile.displayName)
        assertTrue(s.profile.emailConfirmed)
        assertEquals("AL", s.profile.initials)
        assertFalse(SupabaseService.formatIsoDate(s.profile.createdAt).isBlank())

        val userOnlyJson = """
            {
              "id": "u-456",
              "email": "creator@example.com",
              "created_at": "2026-10-01T08:30:00Z",
              "user_metadata": {
                "full_name": "Sam"
              }
            }
        """.trimIndent()
        val p = SupabaseService.parseUserProfileJson(userOnlyJson)
        assertNotNull(p)
        assertEquals("u-456", p!!.userId)
        assertEquals("Sam", p.displayName)
        assertFalse(p.emailConfirmed)
        assertEquals("SA", p.initials)
    }

    @Test
    fun initialsAndErrorParsingHandleFallbacks() {
        assertEquals("JD", SupabaseService.initialsFor("Jane Doe", "jane@example.com"))
        assertEquals("BO", SupabaseService.initialsFor("", "bob@example.com"))
        assertEquals("VY", SupabaseService.initialsFor("", ""))
        assertEquals(
            "Invalid login credentials",
            SupabaseService.parseErrorMessage("""{"error_description":"Invalid login credentials"}""", 400),
        )
    }
}
