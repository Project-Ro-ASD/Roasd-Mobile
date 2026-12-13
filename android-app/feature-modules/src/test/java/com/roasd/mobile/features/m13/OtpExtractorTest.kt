package com.roasd.mobile.features.m13

import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.InMemoryFeatureBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OtpExtractorTest {

    @Test
    fun extractsTurkishBankOtpAndIssuer() {
        val result = OtpExtractor.extract(
            title = "GARANTI BBVA",
            body = "Tek kullanımlık doğrulama kodunuz: 482910. Güvenliğiniz için paylaşmayınız.",
            sourcePackage = "com.samsung.android.messaging",
            appName = "Mesajlar",
        )

        assertNotNull(result)
        assertEquals("482910", result!!.code)
        assertEquals("Garanti BBVA", result.issuer)
        assertEquals(60, result.ttlSeconds)
    }

    @Test
    fun extractsTurkishReverseOrderAndHyphenatedCode() {
        val result = OtpExtractor.extract(
            title = "e-Devlet",
            body = "739-104 doğrulama kodu ile giriş işleminizi onaylayabilirsiniz.",
            sourcePackage = "tr.gov.turkiye.edevlet.kapisi",
        )

        assertNotNull(result)
        assertEquals("739104", result!!.code)
        assertEquals("e-Devlet", result.issuer)
    }

    @Test
    fun extractsEnglishVerificationCodeAndEightDigitOtp() {
        val github = OtpExtractor.extract(
            title = "GitHub",
            body = "Use 91827364 as your GitHub two-factor verification code.",
            sourcePackage = "com.github.android",
        )
        assertNotNull(github)
        assertEquals("91827364", github!!.code)
        assertEquals("GitHub", github.issuer)

        val google = OtpExtractor.extract(
            title = "Google",
            body = "G-504921 is your Google verification code.",
            sourcePackage = "com.google.android.gms",
        )
        assertNotNull(google)
        assertEquals("504921", google!!.code)
        assertEquals("Google", google.issuer)
    }

    @Test
    fun rejectsNonOtpCurrencyAndCalendarYearMessages() {
        val paymentSms = OtpExtractor.extract(
            title = "Akbank",
            body = "Kartınızdan 1500 TL harcama yapılmıştır. Tarih: 14.05.2026 14:30",
            sourcePackage = "com.akbank.android.apps.akbank_direkt",
        )
        assertNull(paymentSms)

        val yearOnlyWithKeyword = OtpExtractor.extract(
            title = "Bilgilendirme",
            body = "2026 yılı güvenlik doğrulama politikamız güncellendi.",
            sourcePackage = "com.example.news",
        )
        assertNull(yearOnlyWithKeyword)
    }

    @Test
    fun dispatchesExactRustWireJsonWith60sTtl() {
        val bridge = InMemoryFeatureBridge()
        val otp = OtpExtractor.extractAndDispatch(
            bridge = bridge,
            title = "Discord",
            body = "Your Discord security code is 628491",
            sourcePackage = "com.discord",
        )

        assertNotNull(otp)
        assertEquals(1, bridge.sentPayloads.size)
        val (moduleId, type, jsonData) = bridge.sentPayloads.first()
        assertEquals(FeatureModuleIds.M13_OTP_CAPTURE, moduleId)
        assertEquals("otp_detected", type)

        val parsed = JSONObject(jsonData)
        assertEquals("628491", parsed.getString("code"))
        assertEquals("Discord", parsed.getString("issuer"))
        assertEquals("com.discord", parsed.getString("source_package"))
        assertEquals(60, parsed.getInt("ttl_seconds"))
    }

    @Test
    fun recordOtpStoresInRecentOtps() {
        OtpExtractor.clearHistory()
        val recorded = OtpExtractor.recordOtp(
            code = "123456",
            issuer = "GitHub",
            sourcePackage = "com.github.android",
        )
        assertEquals("123456", recorded.code)
        assertEquals(1, OtpExtractor.recentOtps.value.size)
        assertEquals("123456", OtpExtractor.recentOtps.value.first().code)
    }
}
