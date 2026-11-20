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
        val split = SupabaseService.parseCreditBalancesJson(
            """[{"tts_credits_remaining":350000,"auto_assemble_credits_remaining":150000}]""",
        )
        assertNotNull(split)
        assertEquals(350_000L, split!!.ttsCreditsRemaining)
        assertEquals(150_000L, split.autoAssembleCreditsRemaining)

        val zeroed = SupabaseService.parseCreditBalancesJson(
            """[{"tts_credits_remaining":0,"auto_assemble_credits_remaining":0}]""",
        )
        assertNotNull(zeroed)
        assertEquals(0L, zeroed!!.ttsCreditsRemaining)
        assertEquals(0L, zeroed.autoAssembleCreditsRemaining)

        // Legacy transcription_credits_remaining alone is ignored for split profile balances
        assertEquals(
            null,
            SupabaseService.parseCreditBalancesJson("""[{"transcription_credits_remaining":500000}]"""),
        )
        assertEquals(
            149_990L,
            SupabaseService.parseTranscribedAutoAssembleCredits("""{"auto_assemble_credits_remaining":149990}"""),
        )
        assertEquals(null, SupabaseService.parseCreditBalancesJson("""[]"""))
        assertEquals("350,000", SupabaseService.formatCredits(350_000L))
        assertEquals("150,000", SupabaseService.formatCredits(150_000L))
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

    @Test
    fun buildTranscriptionUploadPathIsUniqueAndUsesExpectedFormat() {
        assertEquals("transcription-uploads", SupabaseService.TRANSCRIPTION_UPLOAD_BUCKET)
        val p1 = SupabaseService.buildTranscriptionUploadPath(
            userId = "user-abc/1",
            projectId = "proj 42",
            extension = ".M4A",
            timestampMs = 1731900000123L,
            uniqueSuffix = "ab12cd",
        )
        val p2 = SupabaseService.buildTranscriptionUploadPath(
            userId = "user-abc/1",
            projectId = "proj 42",
            extension = ".M4A",
            timestampMs = 1731900000123L,
            uniqueSuffix = "ef34gh",
        )
        assertEquals("user-abc_1/proj_42/1731900000123_ab12cd.m4a", p1)
        assertEquals("user-abc_1/proj_42/1731900000123_ef34gh.m4a", p2)
        assertFalse(p1 == p2)
    }

    @Test
    fun resolveAudioUploadSpecHandlesAllowedMimesExtensionsAndHeaders() {
        val m4aHeader = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val mp3Header = "ID3\u0003\u0000\u0000\u0000".toByteArray()
        val wavHeader = "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray()
        val oggHeader = "OggS\u0000\u0002\u0000\u0000".toByteArray()
        val opusHeader = "OggS\u0000\u0002\u0000\u0000\u0000\u0000OpusHead".toByteArray()
        val flacHeader = "fLaC\u0000\u0000\u0000".toByteArray()
        val aacHeader = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())
        val webmHeader = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("m4a", "audio/x-m4a"),
            SupabaseService.resolveAudioUploadSpec("voiceover.m4a", "audio/x-m4a", m4aHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("m4a", "audio/m4a"),
            SupabaseService.resolveAudioUploadSpec("content://com.android.providers/123", "application/octet-stream", m4aHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("mp3", "audio/mpeg"),
            SupabaseService.resolveAudioUploadSpec("speech.mp3", null, mp3Header),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("wav", "audio/wav"),
            SupabaseService.resolveAudioUploadSpec("speech.wav", "audio/wav", wavHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("wav", "audio/wav"),
            // Mismatched audio/mpeg header on real WAV bytes is corrected to audio/wav
            SupabaseService.resolveAudioUploadSpec("speech.wav", "audio/mpeg", wavHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("ogg", "audio/ogg"),
            SupabaseService.resolveAudioUploadSpec("clip.ogg", "application/ogg", oggHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("opus", "audio/opus"),
            SupabaseService.resolveAudioUploadSpec("clip.opus", null, opusHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("flac", "audio/flac"),
            SupabaseService.resolveAudioUploadSpec("clip.flac", "audio/x-flac", flacHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("aac", "audio/aac"),
            SupabaseService.resolveAudioUploadSpec("clip.aac", "audio/aac", aacHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("webm", "audio/webm"),
            SupabaseService.resolveAudioUploadSpec("clip.webm", "audio/webm", webmHeader),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("3gp", "audio/3gpp"),
            SupabaseService.resolveAudioUploadSpec("recording.3gp", "audio/3gpp", ByteArray(0)),
        )
        assertEquals(
            SupabaseService.Companion.AudioUploadSpec("mp4", "audio/mp4"),
            SupabaseService.resolveAudioUploadSpec("voice.mp4", "audio/mp4", m4aHeader),
        )

        // Unsupported MIME types are cleanly rejected
        assertEquals(null, SupabaseService.resolveAudioUploadSpec("bad.html", "text/html", ByteArray(0)))
        assertEquals(null, SupabaseService.resolveAudioUploadSpec("bad.bin", "audio/x-view", ByteArray(0)))
        assertEquals(null, SupabaseService.resolveAudioUploadSpec("unknown", null, "not audio".toByteArray()))
    }

    @Test
    fun storageErrorsAreParsedAndCategorizedClearly() {
        val (permCode, permMsg) = SupabaseService.parseSupabaseStorageError(
            403,
            """{"statusCode":"403","error":"Unauthorized","message":"new row violates row-level security policy"}""",
        )
        assertEquals("Unauthorized", permCode)
        assertEquals("new row violates row-level security policy", permMsg)
        assertTrue(
            SupabaseService.classifyStorageFailure("UPLOAD", 403, permCode, permMsg)
                .startsWith("Storage permission denied"),
        )

        val (authCode, authMsg) = SupabaseService.parseSupabaseStorageError(
            401,
            """{"error":"invalid_token","message":"JWT expired"}""",
        )
        assertTrue(
            SupabaseService.classifyStorageFailure("UPLOAD", 401, authCode, authMsg)
                .startsWith("Storage authentication failed"),
        )

        val (dupCode, dupMsg) = SupabaseService.parseSupabaseStorageError(
            409,
            """{"statusCode":"409","error":"Duplicate","message":"The resource already exists"}""",
        )
        assertTrue(
            SupabaseService.classifyStorageFailure("UPLOAD", 409, dupCode, dupMsg)
                .startsWith("Storage object already exists"),
        )

        val (mimeCode, mimeMsg) = SupabaseService.parseSupabaseStorageError(
            415,
            """{"statusCode":"415","error":"InvalidMimeType","message":"mime type text/plain is not supported"}""",
        )
        assertTrue(
            SupabaseService.classifyStorageFailure("UPLOAD", 415, mimeCode, mimeMsg)
                .startsWith("Invalid MIME type"),
        )

        assertTrue(
            SupabaseService.classifyStorageFailure("SIGN", 500, "500", "signing error")
                .startsWith("Signed URL creation failed"),
        )
        val (wxCode, wxMsg) = SupabaseService.parseSupabaseStorageError(
            502,
            """{"error":"whisperx_failed","detail":"ffmpeg decode failed","upstream_status":"500"}""",
        )
        assertEquals("whisperx_failed", wxCode)
        assertEquals("ffmpeg decode failed [upstream 500]", wxMsg)
        assertEquals(
            "Caption generation failed (ffmpeg decode failed [upstream 500])",
            SupabaseService.classifyStorageFailure("WHISPERX", 502, wxCode, wxMsg),
        )

        val (wx422Code, wx422Msg) = SupabaseService.parseSupabaseStorageError(
            502,
            """{"error":"whisperx_failed","code":"whisperx_failed","providerStatus":422,"jobId":"50799be1"}""",
        )
        assertEquals("whisperx_failed", wx422Code)
        assertEquals("whisperx_failed [upstream 422]", wx422Msg)
        val classified422 = SupabaseService.classifyStorageFailure("WHISPERX", 502, wx422Code, wx422Msg)
        assertTrue(classified422.startsWith("Caption generation failed"))
        assertTrue(classified422.contains("upstream 422"))
        assertTrue(
            SupabaseService.classifyStorageFailure("UPLOAD", 500, "500", "internal error")
                .startsWith("Upload failed"),
        )
    }
}
