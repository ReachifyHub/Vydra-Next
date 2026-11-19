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
        assertEquals(
            "Insufficient credits",
            SupabaseService.parseErrorMessage("""{"message":"Insufficient credits"}""", 402),
        )
    }

    @Test
    fun creditsParsingAndFormattingWork() {
        assertEquals(500_000L, SupabaseService.parseCreditsRemainingJson("""[{"transcription_credits_remaining":500000}]"""))
        assertEquals(0L, SupabaseService.parseCreditsRemainingJson("""[{"transcription_credits_remaining":0}]"""))
        assertEquals(12_345L, SupabaseService.parseCreditsRemainingJson("""{"credits_remaining":12345}"""))
        assertEquals(null, SupabaseService.parseCreditsRemainingJson("""[]"""))
        assertEquals("500,000", SupabaseService.formatCredits(500_000L))
        assertEquals("5,000", SupabaseService.formatCredits(5_000L))
    }

    @Test
    fun voiceCatalogParsingFiltersActiveAndBuildsStorageUrls() {
        val json = """
            [
              {"id":"af_heart","display_name":"Heart","active":true,"sample_path":"af_heart.mp3"},
              {"id":"am_adam","display_name":"Adam","active":true,"sample_path":null},
              {"id":"old_voice","display_name":"Legacy","active":false,"sample_path":"old.mp3"}
            ]
        """.trimIndent()
        val parsed = SupabaseService.parseVoiceCatalogJson(json)
        assertEquals(2, parsed.size)
        assertEquals("af_heart", parsed[0].id)
        assertEquals("Heart", parsed[0].displayName)
        assertEquals("af_heart.mp3", parsed[0].samplePath)
        assertEquals("am_adam", parsed[1].id)
        assertEquals("Adam", parsed[1].displayName)
        assertEquals(null, parsed[1].samplePath)

        assertEquals(
            "https://rqnbumhburadomrdmzhp.supabase.co/storage/v1/object/public/voice-samples/af_heart.mp3",
            SupabaseService.buildVoiceSampleUrl("https://rqnbumhburadomrdmzhp.supabase.co/", "af_heart.mp3"),
        )
        assertEquals(
            "https://rqnbumhburadomrdmzhp.supabase.co/storage/v1/object/authenticated/voice-samples/kokoro/af_heart.wav",
            SupabaseService.buildVoiceSampleUrl(
                "https://rqnbumhburadomrdmzhp.supabase.co",
                "voice-samples/kokoro/af_heart.wav",
                authenticated = true,
            ),
        )
    }

    @Test
    fun audioExtensionDetectionHandlesHeadersAndMagicBytes() {
        assertEquals("wav", SupabaseService.detectAudioExtension("audio/wav", ByteArray(0)))
        assertEquals("mp3", SupabaseService.detectAudioExtension("audio/mpeg", ByteArray(0)))
        assertEquals("ogg", SupabaseService.detectAudioExtension("audio/ogg", ByteArray(0)))
        assertEquals("opus", SupabaseService.detectAudioExtension("audio/opus", ByteArray(0)))
        assertEquals(null, SupabaseService.detectAudioExtension("audio/x-view", ByteArray(0)))
        assertEquals("wav", SupabaseService.detectAudioExtension("application/octet-stream", "RIFF1234".toByteArray()))
        assertEquals("mp3", SupabaseService.detectAudioExtension("application/octet-stream", "ID3\u0003\u0000".toByteArray()))
        assertEquals("ogg", SupabaseService.detectAudioExtension("", "OggS\u0000".toByteArray()))
        assertEquals("m4a", SupabaseService.detectAudioExtension("", byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())))
        assertEquals("flac", SupabaseService.detectAudioExtension("", "fLaC\u0000".toByteArray()))
        assertEquals("wav", SupabaseService.detectAudioExtension("audio/mpeg", "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray()))
        assertEquals(null, SupabaseService.detectAudioExtensionFromBytes("corrupt-data-1234".toByteArray()))
    }

    @Test
    fun cachedAudioValidationRejectsEmptyTextAndCorruptFiles() {
        val dir = java.nio.file.Files.createTempDirectory("vydra_cache_validation_test").toFile()
        try {
            val emptyFile = java.io.File(dir, "empty.wav").apply { writeBytes(ByteArray(0)) }
            assertFalse(SupabaseService.isValidCachedAudioFile(emptyFile))

            val jsonFile = java.io.File(dir, "err.wav").apply { writeText("""{"error":"not audio"}""") }
            assertFalse(SupabaseService.isValidCachedAudioFile(jsonFile))

            val corruptFile = java.io.File(dir, "corrupt.mp3").apply { writeBytes(ByteArray(64) { 0x11 }) }
            assertFalse(SupabaseService.isValidCachedAudioFile(corruptFile))

            val validWav = java.io.File(dir, "valid.wav").apply {
                writeBytes("RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray())
            }
            assertTrue(SupabaseService.isValidCachedAudioFile(validWav))

            val validMp3 = java.io.File(dir, "valid.mp3").apply {
                writeBytes("ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray())
            }
            assertTrue(SupabaseService.isValidCachedAudioFile(validMp3))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun voicePreviewParsingAndMimeValidationSupportRealAudioAndRejectXView() {
        val json = """
            {
              "sample_url": "https://rqnbumhburadomrdmzhp.supabase.co/storage/v1/object/public/voice-samples/af_heart.wav",
              "content_type": "audio/wav; charset=binary",
              "sample_path": "af_heart.wav"
            }
        """.trimIndent()
        val parsed = SupabaseService.parseVoicePreviewJson(json)
        assertNotNull(parsed)
        assertEquals(
            "https://rqnbumhburadomrdmzhp.supabase.co/storage/v1/object/public/voice-samples/af_heart.wav",
            parsed!!.sampleUrl,
        )
        assertEquals("audio/wav; charset=binary", parsed.contentType)
        assertEquals("af_heart.wav", parsed.samplePath)

        assertEquals("wav", SupabaseService.supportedAudioExtensionForMimeType(parsed.contentType))
        assertEquals("mp3", SupabaseService.supportedAudioExtensionForMimeType("audio/mpeg"))
        assertEquals("ogg", SupabaseService.supportedAudioExtensionForMimeType("audio/ogg"))
        assertEquals("opus", SupabaseService.supportedAudioExtensionForMimeType("audio/opus"))

        assertEquals(null, SupabaseService.supportedAudioExtensionForMimeType("audio/x-view"))
        assertEquals(null, SupabaseService.supportedAudioExtensionForMimeType("text/html"))
        assertEquals(null, SupabaseService.supportedAudioExtensionForMimeType("application/json"))
    }

    @Test
    fun whisperCaptionsParsingSupportsNestedSegmentsWordsAndWrappers() {
        val rawWhisperX = """
            {
              "id": "cap-row-1",
              "project_id": "proj-42",
              "audio_asset_id": "asset-7",
              "language": "en",
              "full_transcript": "Welcome to Vydra. AI learns from 100 examples.",
              "audio_duration_seconds": 6.4,
              "segments": [
                {
                  "start": 0.12,
                  "end": 2.40,
                  "text": "Welcome to Vydra.",
                  "words": [
                    {"word": "Welcome", "start": 0.12, "end": 0.72},
                    {"word": "to", "start": 0.75, "end": 0.95},
                    {"word": "Vydra.", "start": 1.00, "end": 2.40}
                  ]
                },
                {
                  "start": 2.60,
                  "end": 6.20,
                  "text": "AI learns from 100 examples.",
                  "words": [
                    {"word": "AI", "start": 2.60, "end": 3.05},
                    {"word": "learns", "start": 3.10, "end": 3.70},
                    {"word": "from", "start": 3.75, "end": 4.10},
                    {"word": "100"},
                    {"word": "examples.", "start": 4.80, "end": 6.20}
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = SupabaseService.parseWhisperCaptionsJson(rawWhisperX)
        assertNotNull(parsed)
        assertEquals("en", parsed!!.language)
        assertEquals("cap-row-1", parsed.captionRecordId)
        assertEquals("proj-42", parsed.projectId)
        assertEquals("asset-7", parsed.audioAssetId)
        assertEquals(2, parsed.segments.size)
        assertEquals(8, parsed.allWords().size)
        // Unaligned numeral "100" receives interpolated timestamps between "from" and "examples."
        val numeralWord = parsed.segments[1].words[3]
        assertEquals("100", numeralWord.word)
        assertTrue(numeralWord.startSec >= 4.09)
        assertTrue(numeralWord.endSec <= 4.81)

        // Supabase video_captions row envelope with stringified segments array
        val wrappedRow = """
            [
              {
                "id": "vc-99",
                "language": "es",
                "segments": "[{\"start\":0.5,\"end\":2.1,\"text\":\"Hola mundo\",\"words\":[{\"word\":\"Hola\",\"start\":0.5,\"end\":1.1},{\"word\":\"mundo\",\"start\":1.2,\"end\":2.1}]}]"
              }
            ]
        """.trimIndent()
        val parsedWrapped = SupabaseService.parseWhisperCaptionsJson(wrappedRow)
        assertNotNull(parsedWrapped)
        assertEquals("es", parsedWrapped!!.language)
        assertEquals("vc-99", parsedWrapped.captionRecordId)
        assertEquals(2, parsedWrapped.allWords().size)

        // Empty / error responses never return fake captions
        assertEquals(null, SupabaseService.parseWhisperCaptionsJson("""{"error":true,"message":"WhisperX failed"}"""))
        assertEquals(null, SupabaseService.parseWhisperCaptionsJson("{}"))
    }

    @Test
    fun signedStorageUrlResolutionHandlesAllPathShapes() {
        val base = "https://rqnbumhburadomrdmzhp.supabase.co"
        assertEquals(
            "$base/storage/v1/object/sign/captions/u/a.wav?token=xyz",
            SupabaseService.resolveSignedStorageUrl(base, "/object/sign/captions/u/a.wav?token=xyz"),
        )
        assertEquals(
            "$base/storage/v1/object/sign/captions/u/a.wav?token=xyz",
            SupabaseService.resolveSignedStorageUrl(base, "/storage/v1/object/sign/captions/u/a.wav?token=xyz"),
        )
        assertEquals(
            "https://cdn.example.com/signed.wav",
            SupabaseService.resolveSignedStorageUrl(base, "https://cdn.example.com/signed.wav"),
        )
    }
}
