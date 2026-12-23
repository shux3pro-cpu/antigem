package ai.antigem.license

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Offline Ed25519 license verification, 24-hour trial gate, key deactivation,
 * and single-use owner-signed trial reset tokens for Arcode.
 */
object LicenseManager {
    private const val PREFS_NAME = "arcode_license_prefs"
    private const val KEY_LICENSE_TOKEN = "license_token"
    private const val KEY_TRIAL_START_MS = "trial_start_ms"
    private const val KEY_TRIAL_RESET_OVERRIDE_MS = "trial_reset_override_ms"
    private const val KEY_LAST_SEEN_MS = "last_seen_ms"
    private const val KEY_USED_RESET_NONCES = "used_reset_nonces"

    const val TRIAL_DURATION_MS = 24L * 60L * 60L * 1000L

    // Ed25519 public key (32 bytes hex) — private key stays offline with the owner.
    private const val PUBLIC_KEY_HEX =
        "ccf3e6a491bfecc767138ec38f39c188581c7b96ca5389e8280843ba349834ae"

    private val publicKeyBytes: ByteArray by lazy { hexToBytes(PUBLIC_KEY_HEX) }

    sealed interface LicenseStatus {
        val deviceId: String

        data class Activated(
            override val deviceId: String,
            val label: String,
            val expiresAtSec: Long
        ) : LicenseStatus

        data class Trial(
            override val deviceId: String,
            val remainingMs: Long
        ) : LicenseStatus

        data class Expired(
            override val deviceId: String,
            val reason: String
        ) : LicenseStatus
    }

    sealed interface ActivationResult {
        data class Success(val status: LicenseStatus.Activated) : ActivationResult
        data class ResetSuccess(val status: LicenseStatus.Trial) : ActivationResult
        data class Error(val message: String) : ActivationResult
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown"
        val raw = "$androidId:${context.packageName}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.take(6).joinToString("") { "%02X".format(it) }
        return "${hex.substring(0, 4)}-${hex.substring(4, 8)}-${hex.substring(8, 12)}"
    }

    fun getStatus(context: Context): LicenseStatus {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val devId = getDeviceId(context)

        val savedToken = prefs.getString(KEY_LICENSE_TOKEN, null)
        if (!savedToken.isNullOrBlank()) {
            val verified = parseAndVerifyLicense(savedToken, devId)
            if (verified is ActivationResult.Success) {
                return verified.status
            }
        }

        val now = System.currentTimeMillis()
        val lastSeen = prefs.getLong(KEY_LAST_SEEN_MS, 0L)
        if (lastSeen > 0L && now + 300_000L < lastSeen) {
            return LicenseStatus.Expired(devId, "System clock moved backwards. Enter a license key to continue.")
        }
        if (now > lastSeen) {
            prefs.edit().putLong(KEY_LAST_SEEN_MS, now).apply()
        }

        val resetOverride = prefs.getLong(KEY_TRIAL_RESET_OVERRIDE_MS, 0L)
        val trialStart = if (resetOverride > 0L) {
            resetOverride
        } else {
            val installTime = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
            }.getOrDefault(now)

            var stored = prefs.getLong(KEY_TRIAL_START_MS, 0L)
            if (stored <= 0L) {
                stored = minOf(now, installTime)
                prefs.edit().putLong(KEY_TRIAL_START_MS, stored).apply()
            } else if (installTime in 1L until stored) {
                stored = installTime
                prefs.edit().putLong(KEY_TRIAL_START_MS, stored).apply()
            }
            stored
        }

        val elapsed = (now - trialStart).coerceAtLeast(0L)
        val remaining = TRIAL_DURATION_MS - elapsed
        return if (remaining > 0L) {
            LicenseStatus.Trial(devId, remaining)
        } else {
            LicenseStatus.Expired(devId, "Your 24-hour trial has ended. Enter a license key or reset token.")
        }
    }

    fun activate(context: Context, rawKey: String): ActivationResult {
        val trimmed = rawKey.trim()
        val devId = getDeviceId(context)
        if (trimmed.startsWith("ARCODE-RESET-")) {
            return applyResetToken(context, trimmed, devId)
        }
        val result = parseAndVerifyLicense(trimmed, devId)
        if (result is ActivationResult.Success) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LICENSE_TOKEN, trimmed)
                .apply()
        }
        return result
    }

    fun deactivate(context: Context): LicenseStatus {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LICENSE_TOKEN)
            .apply()
        return getStatus(context)
    }

    private fun applyResetToken(context: Context, token: String, deviceId: String): ActivationResult {
        val body = token.removePrefix("ARCODE-RESET-")
        val dotIndex = body.indexOf('.')
        if (dotIndex <= 0 || dotIndex >= body.length - 1) {
            return ActivationResult.Error("Malformed reset token.")
        }
        val payloadBytes = decodeBase64Url(body.substring(0, dotIndex))
            ?: return ActivationResult.Error("Invalid reset token payload.")
        val sigBytes = decodeBase64Url(body.substring(dotIndex + 1))
            ?: return ActivationResult.Error("Invalid reset token signature.")

        if (!Ed25519Verifier.verify(payloadBytes, sigBytes, publicKeyBytes)) {
            return ActivationResult.Error("Invalid reset token signature.")
        }

        return try {
            val json = JSONObject(String(payloadBytes, Charsets.UTF_8))
            if (json.optInt("v", 0) != 1 || json.optString("type", "") != "reset") {
                return ActivationResult.Error("Unsupported reset token.")
            }
            val hwid = json.optString("hwid", "")
            if (hwid != "*" && !hwid.equals(deviceId, ignoreCase = true)) {
                return ActivationResult.Error("This reset token is bound to another device ($hwid).")
            }
            val nonce = json.optString("nonce", "")
            if (nonce.isBlank()) {
                return ActivationResult.Error("Missing reset token nonce.")
            }
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val used = prefs.getStringSet(KEY_USED_RESET_NONCES, emptySet())?.toMutableSet() ?: mutableSetOf()
            if (nonce in used) {
                return ActivationResult.Error("This reset token has already been used on this device.")
            }
            used.add(nonce)
            val now = System.currentTimeMillis()
            prefs.edit()
                .remove(KEY_LICENSE_TOKEN)
                .putLong(KEY_TRIAL_RESET_OVERRIDE_MS, now)
                .putLong(KEY_LAST_SEEN_MS, now)
                .putStringSet(KEY_USED_RESET_NONCES, used)
                .apply()
            ActivationResult.ResetSuccess(LicenseStatus.Trial(deviceId, TRIAL_DURATION_MS))
        } catch (_: Exception) {
            ActivationResult.Error("Corrupted reset token payload.")
        }
    }

    private fun parseAndVerifyLicense(token: String, deviceId: String): ActivationResult {
        if (!token.startsWith("ARCODE-")) {
            return ActivationResult.Error("Invalid key format (must start with ARCODE-).")
        }
        val body = token.removePrefix("ARCODE-")
        val dotIndex = body.indexOf('.')
        if (dotIndex <= 0 || dotIndex >= body.length - 1) {
            return ActivationResult.Error("Malformed license key.")
        }

        val payloadBytes = decodeBase64Url(body.substring(0, dotIndex))
            ?: return ActivationResult.Error("Invalid license payload encoding.")
        val sigBytes = decodeBase64Url(body.substring(dotIndex + 1))
            ?: return ActivationResult.Error("Invalid license signature encoding.")

        if (!Ed25519Verifier.verify(payloadBytes, sigBytes, publicKeyBytes)) {
            return ActivationResult.Error("Invalid license signature.")
        }

        return try {
            val json = JSONObject(String(payloadBytes, Charsets.UTF_8))
            val version = json.optInt("v", 0)
            if (version != 1) {
                return ActivationResult.Error("Unsupported license version.")
            }
            val hwid = json.optString("hwid", "")
            if (hwid != "*" && !hwid.equals(deviceId, ignoreCase = true)) {
                return ActivationResult.Error("This key is bound to another device ($hwid).")
            }
            val exp = json.optLong("exp", 0L)
            val nowSec = System.currentTimeMillis() / 1000L
            if (exp > 0L && nowSec > exp) {
                return ActivationResult.Error("This license key has expired.")
            }
            val label = json.optString("id", "licensed")
            ActivationResult.Success(LicenseStatus.Activated(deviceId, label, exp))
        } catch (_: Exception) {
            ActivationResult.Error("Corrupted license payload.")
        }
    }

    private fun decodeBase64Url(input: String): ByteArray? = runCatching {
        Base64.decode(input, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }.getOrNull()

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val out = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            out[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }
}
