package boostlyte.vydra.cloud

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateAndBillingTest {

    @Test
    fun parseAndValidateUpdateJsonAcceptsValidVydraManifest() {
        val sampleJson = """
            {
              "latestVersionCode": 2,
              "latestVersionName": "1.0.0-beta1",
              "minSupportedVersionCode": 1,
              "releaseDate": "2026-11-14",
              "apkUrl": "https://www.mediafire.com/file/x66twewuhsvymyz/Vydra.zip/file",
              "changelog": [
                "Faster and more reliable video exports with improved export processing",
                "Bug fixes and performance improvements"
              ],
              "releaseNotesUrl": "/#whats-new",
              "extraUntrustedField": "ignored"
            }
        """.trimIndent()

        val parsed = AppUpdateService.parseAndValidateUpdateJson(sampleJson).getOrThrow()
        assertEquals(2L, parsed.latestVersionCode)
        assertEquals("1.0.0-beta1", parsed.latestVersionName)
        assertEquals(1L, parsed.minSupportedVersionCode)
        assertEquals("2026-11-14", parsed.releaseDate)
        assertEquals("https://www.mediafire.com/file/x66twewuhsvymyz/Vydra.zip/file", parsed.apkUrl)
        assertEquals(2, parsed.changelog.size)
        assertEquals("https://vydra-editor.netlify.app/#whats-new", parsed.releaseNotesUrl)
    }

    @Test
    fun parseAndValidateUpdateJsonRejectsMalformedOrUnsafeFields() {
        val malformed = AppUpdateService.parseAndValidateUpdateJson("{not json")
        assertTrue(malformed.isFailure)

        val stringVersionCode = """
            {
              "latestVersionCode": "2",
              "latestVersionName": "1.0.1",
              "minSupportedVersionCode": 1,
              "apkUrl": "https://vydra-editor.netlify.app/Vydra.apk",
              "changelog": ["Fix"]
            }
        """.trimIndent()
        assertTrue(AppUpdateService.parseAndValidateUpdateJson(stringVersionCode).isFailure)

        val httpApkUrl = """
            {
              "latestVersionCode": 2,
              "latestVersionName": "1.0.1",
              "minSupportedVersionCode": 1,
              "apkUrl": "http://vydra-editor.netlify.app/Vydra.apk",
              "changelog": ["Fix"]
            }
        """.trimIndent()
        assertTrue(AppUpdateService.parseAndValidateUpdateJson(httpApkUrl).isFailure)

        val badReleaseNotesHost = """
            {
              "latestVersionCode": 2,
              "latestVersionName": "1.0.1",
              "minSupportedVersionCode": 1,
              "apkUrl": "https://vydra-editor.netlify.app/Vydra.apk",
              "changelog": ["Fix"],
              "releaseNotesUrl": "https://evil.example/phish"
            }
        """.trimIndent()
        assertTrue(AppUpdateService.parseAndValidateUpdateJson(badReleaseNotesHost).isFailure)

        val nonStringChangelog = """
            {
              "latestVersionCode": 2,
              "latestVersionName": "1.0.1",
              "minSupportedVersionCode": 1,
              "apkUrl": "https://vydra-editor.netlify.app/Vydra.apk",
              "changelog": [123]
            }
        """.trimIndent()
        assertTrue(AppUpdateService.parseAndValidateUpdateJson(nonStringChangelog).isFailure)
    }

    @Test
    fun evaluateRequirementDetectsUpToDateOptionalAndMandatoryUpdates() {
        val info = AppUpdateInfo(
            latestVersionCode = 5L,
            latestVersionName = "1.2.0",
            minSupportedVersionCode = 3L,
            releaseDate = "2026-11-19",
            apkUrl = "https://vydra-editor.netlify.app/Vydra.apk",
            changelog = listOf("Fix"),
            releaseNotesUrl = null,
        )

        assertEquals(UpdateRequirement.UP_TO_DATE, AppUpdateService.evaluateRequirement(info, 5L))
        assertEquals(UpdateRequirement.UP_TO_DATE, AppUpdateService.evaluateRequirement(info, 6L))
        assertEquals(UpdateRequirement.AVAILABLE, AppUpdateService.evaluateRequirement(info, 4L))
        assertEquals(UpdateRequirement.AVAILABLE, AppUpdateService.evaluateRequirement(info, 3L))
        assertEquals(UpdateRequirement.MANDATORY, AppUpdateService.evaluateRequirement(info, 2L))
        assertEquals(UpdateRequirement.MANDATORY, AppUpdateService.evaluateRequirement(info, 1L))
    }

    @Test
    fun buildWhatsAppPurchaseUrlsEncodesEmailAndPackageCodeProperly() {
        val (premiumAppUrl, premiumWebUrl) = AppUpdateService.buildWhatsAppPurchaseUrls(
            email = "creator@example.com",
            pkg = AppUpdateService.PurchasePackage.VYDRA_PREMIUM,
        )
        assertTrue(premiumAppUrl.startsWith("whatsapp://send?phone=2348165913697&text="))
        assertTrue(premiumWebUrl.startsWith("https://wa.me/2348165913697?text="))
        assertTrue(!premiumWebUrl.substringAfter("text=").contains("+"))

        val premiumDecoded = URLDecoder.decode(premiumWebUrl.substringAfter("text="), "UTF-8")
        assertNotNull(premiumDecoded)
        assertTrue(premiumDecoded.contains("VYDRA_PREMIUM_5000"))
        assertTrue(premiumDecoded.contains("My Vydra account email is: creator@example.com"))

        val (_, autoWebUrl) = AppUpdateService.buildWhatsAppPurchaseUrls(
            email = "voice@example.com",
            pkg = AppUpdateService.PurchasePackage.AUTO_ASSEMBLE,
        )
        val autoDecoded = URLDecoder.decode(autoWebUrl.substringAfter("text="), "UTF-8")
        assertNotNull(autoDecoded)
        assertTrue(autoDecoded.contains("VYDRA_AUTO_ASSEMBLE_3000"))
        assertTrue(autoDecoded.contains("My Vydra account email is: voice@example.com"))
    }

    @Test
    fun updateManifestUrlTargetsWebsiteUpdateJson() {
        assertEquals("https://vydra-editor.netlify.app/update.json", AppUpdateService.UPDATE_JSON_URL)
        assertTrue(AppUpdateService.PRIVACY_POLICY_URL.startsWith("https://vydra-editor.netlify.app/"))
        assertTrue(AppUpdateService.TERMS_OF_SERVICE_URL.startsWith("https://vydra-editor.netlify.app/"))
    }
}
