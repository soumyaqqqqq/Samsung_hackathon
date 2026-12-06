package com.friday.node.utils

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM encryption backed by AndroidKeyStore (with read-only legacy PBKDF2 migration)
 * plus canonical JSON HMAC-SHA256 signing for Hub communication.
 */
object CryptoUtils {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "friday_local_db_aes_key"
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val TAG_LENGTH_BIT = 128
    private const val IV_LENGTH_BYTE = 12

    // Read-only legacy parameters used prior to AndroidKeyStore migration.
    private const val LEGACY_PASSPHRASE = "friday_secure_passphrase_2026"
    private const val LEGACY_SALT = "friday_salt_2026"
    private const val DEFAULT_HMAC_SECRET = "friday-dev-secret-change-in-prod"
    private const val PREFS_NAME = "friday_settings"
    private const val PREF_HMAC_SECRET = "hub_hmac_secret"

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun getLegacyKey(): SecretKey {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(LEGACY_PASSPHRASE.toCharArray(), LEGACY_SALT.toByteArray(Charsets.UTF_8), 10000, 256)
        val tmp = factory.generateSecret(spec)
        return SecretKeySpec(tmp.encoded, "AES")
    }

    private fun decryptWithKey(cipherText: String, key: SecretKey): String? {
        if (!cipherText.startsWith("[ENC]")) return cipherText
        val combined = Base64.decode(cipherText.substring(5), Base64.NO_WRAP)
        if (combined.size <= IV_LENGTH_BYTE) return null
        val iv = combined.copyOfRange(0, IV_LENGTH_BYTE)
        val encryptedBytes = combined.copyOfRange(IV_LENGTH_BYTE, combined.size)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BIT, iv))
        return String(cipher.doFinal(encryptedBytes), Charsets.UTF_8)
    }

    fun encrypt(plainText: String): String {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encryptedBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(iv.size + encryptedBytes.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encryptedBytes, 0, combined, iv.size, encryptedBytes.size)

        return "[ENC]" + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decryptOrNull(cipherText: String): String? {
        if (!cipherText.startsWith("[ENC]")) return cipherText
        try {
            return decryptWithKey(cipherText, getOrCreateKey())
        } catch (_: Exception) {
            // Fall through to legacy PBKDF2 read fallback for pre-migration rows.
        }
        return try {
            decryptWithKey(cipherText, getLegacyKey())
        } catch (_: Exception) {
            null
        }
    }

    fun decrypt(cipherText: String): String {
        return decryptOrNull(cipherText) ?: ""
    }

    fun getHubHmacSecret(context: Context?): String {
        val saved = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(PREF_HMAC_SECRET, null)
        return if (!saved.isNullOrBlank()) saved else DEFAULT_HMAC_SECRET
    }

    fun isUsingDefaultHubSecret(context: Context?): Boolean =
        getHubHmacSecret(context) == DEFAULT_HMAC_SECRET

    fun setHubHmacSecret(context: Context, secret: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_HMAC_SECRET, secret.trim())
            .apply()
    }

    /** Serialize JSONObject recursively with sorted keys and compact separators matching Python json.dumps. */
    fun canonicalJson(obj: JSONObject): String {
        val sb = StringBuilder()
        appendCanonicalValue(sb, obj)
        return sb.toString()
    }

    private fun appendCanonicalValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> sb.append("null")
            is JSONObject -> {
                sb.append('{')
                val keys = value.keys().asSequence().toList().sorted()
                keys.forEachIndexed { idx, key ->
                    if (idx > 0) sb.append(',')
                    sb.append(JSONObject.quote(key).replace("\\/", "/"))
                    sb.append(':')
                    appendCanonicalValue(sb, value.get(key))
                }
                sb.append('}')
            }
            is JSONArray -> {
                sb.append('[')
                for (i in 0 until value.length()) {
                    if (i > 0) sb.append(',')
                    appendCanonicalValue(sb, value.get(i))
                }
                sb.append(']')
            }
            is String -> sb.append(JSONObject.quote(value).replace("\\/", "/"))
            is Double -> sb.append(pythonFloatRepr(value))
            is Float -> sb.append(pythonFloatRepr(value.toDouble()))
            // Desktop org.json parses decimals as BigDecimal; hub floats must still match Python repr.
            is java.math.BigDecimal -> sb.append(pythonFloatRepr(value.toDouble()))
            is Boolean, is Number -> sb.append(value.toString())
            else -> sb.append(JSONObject.quote(value.toString()).replace("\\/", "/"))
        }
    }

    /** Python repr() of a double (what the hub's json.dumps emits): positional for 1e-4 <= |v| < 1e16, else d.ddde±XX. */
    private fun pythonFloatRepr(v: Double): String {
        if (!v.isFinite()) throw IllegalArgumentException("Non-finite float cannot be canonically serialized: $v")
        if (v == 0.0) return if (1.0 / v < 0) "-0.0" else "0.0"
        val bd = java.math.BigDecimal(v.toString()).stripTrailingZeros()
        val digits = bd.unscaledValue().abs().toString()
        val exp = digits.length - 1 - bd.scale()
        val sign = if (v < 0) "-" else ""
        if (exp < -4 || exp >= 16) {
            val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            val e = (if (exp < 0) "-" else "+") + kotlin.math.abs(exp).toString().padStart(2, '0')
            return "$sign${mantissa}e$e"
        }
        val plain = bd.abs().toPlainString()
        return sign + if (plain.contains('.')) plain else "$plain.0"
    }

    fun hmacSha256Hex(payload: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun signPayload(json: JSONObject, context: Context?): JSONObject {
        // sig_ts + sig_nonce are inside the signed body so identical same-second frames get distinct
        // HMAC digests while replays of the captured frame still collide in the hub cache.
        val clean = JSONObject(json.toString()).apply {
            remove("hmac_signature")
            put("sig_ts", (System.currentTimeMillis() + hubClockOffsetMs) / 1000L)
            put("sig_nonce", java.util.UUID.randomUUID().toString())
        }
        val canonical = canonicalJson(clean)
        val sig = hmacSha256Hex(canonical, getHubHmacSecret(context))
        clean.put("hmac_signature", sig)
        return clean
    }

    /** Hub clock minus phone clock, learned from LAPTOP_STATUS.timestamp, so sig_ts passes the hub's window. */
    @Volatile private var hubClockOffsetMs = 0L

    fun updateHubClock(hubEpochMs: Long, localEpochMs: Long) {
        hubClockOffsetMs = hubEpochMs - localEpochMs
    }

    /** Verifies a hub→phone message signed over its canonical JSON (hub _sign_outgoing). */
    fun verifyHubMessage(json: JSONObject, context: Context?): Boolean {
        val sig = json.optString("hmac_signature", "")
        if (sig.isEmpty()) return false
        // Copy values, not json.toString(): org.json prints 0.0 as "0", which would no longer match the hub's "0.0".
        val body = JSONObject()
        json.keys().forEach { k -> if (k != "hmac_signature") body.put(k, json.get(k)) }
        val expected = hmacSha256Hex(canonicalJson(body), getHubHmacSecret(context))
        return java.security.MessageDigest.isEqual(expected.toByteArray(), sig.toByteArray())
    }

    fun signAuthHeaders(context: Context?): Pair<String, String> {
        val ts = ((System.currentTimeMillis() + hubClockOffsetMs) / 1000L).toString()
        val sig = hmacSha256Hex("friday-auth:$ts", getHubHmacSecret(context))
        return ts to sig
    }

    /** Replay-protected header tuple (timestamp, nonce, HMAC-SHA256 signature) for HTTP and WS upgrades. */
    fun signAuthHeadersWithNonce(context: Context?): Triple<String, String, String> {
        val ts = ((System.currentTimeMillis() + hubClockOffsetMs) / 1000L).toString()
        val nonce = java.util.UUID.randomUUID().toString()
        val sig = hmacSha256Hex("friday-auth:$ts:$nonce", getHubHmacSecret(context))
        return Triple(ts, nonce, sig)
    }
}
