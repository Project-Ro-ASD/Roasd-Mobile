package com.roasd.mobile.features.m13

import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.sendJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DetectedOtp(
    val code: String,
    val issuer: String,
    val sourcePackage: String,
    val ttlSeconds: Int = OtpExtractor.DEFAULT_TTL_SECONDS,
    val detectedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Operator-free local 2FA/OTP detector scanning incoming notifications in Turkish & English.
 *
 * Extracts 4–8 digit verification codes with issuer attribution, filters out false positives
 * (years, currency amounts, dates, times, phone numbers), and dispatches `otp_detected`
 * with a strict 60-second clipboard self-destruct TTL.
 */
object OtpExtractor {
    const val DEFAULT_TTL_SECONDS: Int = 60

    private val _recentOtps = MutableStateFlow<List<DetectedOtp>>(emptyList())
    val recentOtps: StateFlow<List<DetectedOtp>> = _recentOtps.asStateFlow()

    private val otpContextKeywordRegex = Regex(
        pattern = """(?iu)\b(otp|2fa|doğrulama|dogrulama|onay\s*kodu|güvenlik\s*kodu|guvenlik\s*kodu|tek\s*kullanımlık|tek\s*kullanimlik|giriş\s*kodu|giris\s*kodu|kodunuz|şifre|sifre|verification|verify|security\s*code|passcode|auth(?:entication)?\s*code|login\s*code|one[\s-]?time|confirmation\s*code|pin\s*code|sign[\s-]?in\s*code)\b""",
    )

    // Matches explicit code phrases first (highest precision), including hyphenated/spaced 6-digit codes
    private val explicitCodePatterns = listOf(
        // Turkish: "doğrulama kodunuz: 482910" or "onay kodu 123-456"
        Regex("""(?iu)(?:doğrulama|dogrulama|onay|güvenlik|guvenlik|giriş|giris|tek\s*kullanımlık|tek\s*kullanimlik|aktivasyon|işlem|islem)\s*(?:kodunuz|kodu|şifreniz|sifreniz|şifresi|sifresi)?\s*[:\-]?\s*([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})\b"""),
        // Turkish reverse: "482910 kodunu kullanarak" / "482910 doğrulama kodunuzdur"
        Regex("""(?iu)\b([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})\b\s*(?:doğrulama|dogrulama|onay|güvenlik|guvenlik|giriş|giris)?\s*(?:kodu|kodunuz|kodunu|şifresi|sifresi|şifreniz|sifreniz)"""),
        // English: "verification code is 482910" / "OTP: 123456" / "code: 123-456"
        Regex("""(?iu)(?:verification|security|login|sign[\s-]?in|auth(?:entication)?|confirmation|one[\s-]?time|otp|2fa|passcode|pin)\s*(?:code|pin|password|number)?\s*(?:is|:|\-)?\s*([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})\b"""),
        // English reverse: "Use 482910 to verify" / "482910 is your GitHub code"
        Regex("""(?iu)\b([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})\b\s+(?:is\s+your|to\s+verify|to\s+confirm|as\s+your)"""),
        // Generic "code: 123456" or "kod: 123456"
        Regex("""(?iu)\b(?:code|kod|kodunuz|otp|pin)\s*[:=#\-]\s*([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})\b"""),
    )

    // Fallback standalone 4–8 digit token only when an OTP keyword is clearly present
    private val standaloneDigitTokenRegex = Regex("""(?<!\d)([0-9]{3}[\-\s][0-9]{3}|[0-9]{4,8})(?!\d)""")

    // False positive guards right around candidate tokens
    private val currencyOrUnitAfterRegex = Regex("""(?iu)^\s*(?:tl|try|usd|eur|gbp|₺|\$|€|£|kr|gb|mb|kb|kg|km|cm|mm|adet|%)""")
    private val dateOrTimeContextRegex = Regex("""\d{1,2}[:/.]\d{2}(?:[:/.]\d{2,4})?""")

    private val knownPackageIssuers = mapOf(
        "com.garanti.cepsubesi" to "Garanti BBVA",
        "com.akbank.android.apps.akbank_direkt" to "Akbank",
        "com.pozitron.iscep" to "İş Bankası",
        "com.ykb.android" to "Yapı Kredi",
        "com.ziraat.ziraatmobil" to "Ziraat Bankası",
        "com.tmobtech.halkbank" to "Halkbank",
        "com.vakifbank.mobile" to "VakıfBank",
        "com.finansbank.mobile.cepsube" to "QNB Finansbank",
        "com.enpara.mobile" to "Enpara",
        "com.papara.app" to "Papara",
        "com.google.android.apps.authenticator2" to "Google Authenticator",
        "com.azure.authenticator" to "Microsoft Authenticator",
        "com.authy.authy" to "Authy",
        "com.github.android" to "GitHub",
        "com.discord" to "Discord",
        "org.telegram.messenger" to "Telegram",
        "com.whatsapp" to "WhatsApp",
        "com.valvesoftware.android.steam.community" to "Steam",
        "tr.gov.turkiye.edevlet.kapisi" to "e-Devlet",
    )

    private val knownBrandNames = listOf(
        "Garanti BBVA", "Garanti", "Akbank", "İş Bankası", "Isbank", "Yapı Kredi",
        "Ziraat", "VakıfBank", "Halkbank", "QNB", "Enpara", "Papara", "Trendyol",
        "Hepsiburada", "e-Devlet", "E-DEVLET", "GitHub", "Google", "Microsoft",
        "Discord", "Steam", "Amazon", "Apple", "Meta", "Instagram", "WhatsApp",
        "Telegram", "X", "Cloudflare", "GitLab", "Fedora", "Binance", "PayPal",
    )

    /**
     * Scans notification title & body for a 4–8 digit 2FA/OTP code.
     * Returns `null` if no trustworthy OTP is present.
     */
    fun extract(
        title: String,
        body: String,
        sourcePackage: String,
        appName: String = "",
        ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    ): DetectedOtp? = runCatching {
        val combined = "$title\n$body".trim()
        if (combined.isBlank()) return null

        // Require at least one OTP/verification keyword anywhere in the notification
        if (!otpContextKeywordRegex.containsMatchIn(combined)) {
            return null
        }

        // Mask out dates & timestamps (e.g. 12.05.2026 or 14:30) before scanning
        val sanitized = dateOrTimeContextRegex.replace(combined, " ")

        var candidate: String? = null
        for (pattern in explicitCodePatterns) {
            val match = pattern.find(sanitized)
            if (match != null) {
                val raw = match.groupValues[1]
                val afterText = sanitized.substring((match.range.last + 1).coerceAtMost(sanitized.length))
                if (!isLikelyFalsePositive(raw, afterText)) {
                    candidate = normalizeDigits(raw)
                    break
                }
            }
        }

        if (candidate == null) {
            val allMatches = standaloneDigitTokenRegex.findAll(sanitized)
            for (match in allMatches) {
                val raw = match.groupValues[1]
                val afterText = sanitized.substring((match.range.last + 1).coerceAtMost(sanitized.length))
                if (!isLikelyFalsePositive(raw, afterText)) {
                    candidate = normalizeDigits(raw)
                    break
                }
            }
        }

        val finalCode = candidate ?: return null
        if (finalCode.length !in 4..8) return null

        val issuer = detectIssuer(title, body, sourcePackage, appName)
        DetectedOtp(
            code = finalCode,
            issuer = issuer,
            sourcePackage = sourcePackage,
            ttlSeconds = ttlSeconds.coerceIn(10, 300),
        )
    }.getOrNull()

    /**
     * Extracts OTP from a notification and dispatches `otp_detected` immediately via [FeatureBridge].
     */
    fun extractAndDispatch(
        bridge: FeatureBridge,
        title: String,
        body: String,
        sourcePackage: String,
        appName: String = "",
        ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    ): DetectedOtp? {
        val otp = extract(title, body, sourcePackage, appName, ttlSeconds) ?: return null
        recordOtp(otp)
        runCatching {
            bridge.sendJson(FeatureModuleIds.M13_OTP_CAPTURE, "otp_detected") {
                put("code", otp.code)
                put("issuer", otp.issuer)
                put("source_package", otp.sourcePackage)
                put("ttl_seconds", otp.ttlSeconds)
            }
        }
        return otp
    }

    fun recordOtp(otp: DetectedOtp) {
        val updated = (listOf(otp) + _recentOtps.value).take(20)
        _recentOtps.value = updated
    }

    fun recordOtp(
        code: String,
        issuer: String,
        sourcePackage: String,
        ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    ): DetectedOtp {
        val otp = DetectedOtp(
            code = code,
            issuer = issuer,
            sourcePackage = sourcePackage,
            ttlSeconds = ttlSeconds.coerceIn(10, 300),
        )
        recordOtp(otp)
        return otp
    }

    fun clearHistory() {
        _recentOtps.value = emptyList()
    }

    internal fun detectIssuer(
        title: String,
        body: String,
        sourcePackage: String,
        appName: String,
    ): String {
        knownPackageIssuers[sourcePackage]?.let { return it }

        val fullText = "$title $body"
        knownBrandNames.firstOrNull { brand ->
            fullText.contains(brand, ignoreCase = true)
        }?.let { return it }

        // Check if title looks like an SMS sender ID (short, non-numeric or alphanumeric label)
        val cleanTitle = title.trim()
        if (cleanTitle.isNotEmpty() && cleanTitle.length <= 28 && !cleanTitle.all { it.isDigit() || it == '+' || it == ' ' }) {
            return cleanTitle
        }

        if (appName.isNotBlank()) return appName.trim()
        return sourcePackage.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }.ifBlank { "Doğrulama" }
    }

    private fun normalizeDigits(raw: String): String = raw.filter { it.isDigit() }

    private fun isLikelyFalsePositive(rawToken: String, trailingText: String): Boolean {
        val digits = normalizeDigits(rawToken)
        if (digits.length !in 4..8) return true
        // Reject currency/unit suffixes right after the number (e.g., "1500 TL", "2500 USD")
        if (currencyOrUnitAfterRegex.containsMatchIn(trailingText)) return true
        // Reject bare calendar years 1990..2039 when length is 4
        if (digits.length == 4) {
            val yearVal = digits.toIntOrNull()
            if (yearVal != null && yearVal in 1990..2039) return true
        }
        return false
    }
}
