package com.example.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Provides authenticated encryption (AES-256-GCM via AndroidKeyStore) for stored vault passwords
 * and salted PBKDF2-HMAC-SHA256 hashing for the vault PIN, with transparent legacy migration.
 */
object VaultCrypto {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "udm_vault_aes_v1"
    private const val GCM_PREFIX = "v1:gcm:"
    private const val PIN_PREFIX_V1 = "v1:pin:"
    private const val PIN_PREFIX_V2 = "v2:pin:"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private const val PBKDF2_ITERATIONS_V1 = 10_000
    private const val PBKDF2_ITERATIONS_V2 = 120_000
    private const val PBKDF2_KEY_BITS = 256

    private val secureRandom = SecureRandom()

    @Volatile
    private var fallbackJvmKey: SecretKey? = null

    private fun hasAndroidKeyStoreProvider(): Boolean =
        java.security.Security.getProvider(ANDROID_KEYSTORE) != null

    private fun getOrCreateSecretKey(): SecretKey {
        if (hasAndroidKeyStoreProvider()) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            return (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                keyGen.init(spec)
                keyGen.generateKey()
            }
        }

        // Pure JVM unit-test fallback only when AndroidKeyStore provider is not registered
        return fallbackJvmKey ?: synchronized(this) {
            fallbackJvmKey ?: ByteArray(32).let { raw ->
                secureRandom.nextBytes(raw)
                SecretKeySpec(raw, "AES").also { fallbackJvmKey = it }
            }
        }
    }

    fun encryptPassword(plainText: String): String {
        val key = getOrCreateSecretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
        return "$GCM_PREFIX$ivB64:$ctB64"
    }

    fun decryptPassword(stored: String): String {
        if (stored.startsWith(GCM_PREFIX)) {
            val payload = stored.removePrefix(GCM_PREFIX)
            val parts = payload.split(':', limit = 2)
            if (parts.size == 2) {
                return runCatching {
                    val iv = Base64.decode(parts[0], Base64.NO_WRAP)
                    val ct = Base64.decode(parts[1], Base64.NO_WRAP)
                    if (iv.size != GCM_IV_BYTES) return@runCatching ""
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                }.getOrDefault("")
            }
        }
        // Legacy Base64 migration fallback
        return runCatching {
            String(Base64.decode(stored, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun isPinHash(stored: String): Boolean =
        stored.startsWith(PIN_PREFIX_V2) || stored.startsWith(PIN_PREFIX_V1)

    fun hashPin(pin: String): String {
        val trimmed = pin.trim()
        if (trimmed.isEmpty()) return ""
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val derived = pbkdf2(trimmed, salt, PBKDF2_ITERATIONS_V2)
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val hashB64 = Base64.encodeToString(derived, Base64.NO_WRAP)
        return "$PIN_PREFIX_V2$PBKDF2_ITERATIONS_V2:$saltB64:$hashB64"
    }

    fun verifyPin(candidate: String, stored: String): Boolean {
        if (stored.isBlank()) return true
        val trimmed = candidate.trim()
        if (stored.startsWith(PIN_PREFIX_V2)) {
            val parts = stored.removePrefix(PIN_PREFIX_V2).split(':', limit = 3)
            if (parts.size != 3) return false
            return runCatching {
                val iters = parts[0].toIntOrNull()?.coerceIn(10_000, 1_000_000) ?: return@runCatching false
                val salt = Base64.decode(parts[1], Base64.NO_WRAP)
                val expected = Base64.decode(parts[2], Base64.NO_WRAP)
                val actual = pbkdf2(trimmed, salt, iters)
                MessageDigest.isEqual(actual, expected)
            }.getOrDefault(false)
        }
        if (stored.startsWith(PIN_PREFIX_V1)) {
            val parts = stored.removePrefix(PIN_PREFIX_V1).split(':', limit = 2)
            if (parts.size != 2) return false
            return runCatching {
                val salt = Base64.decode(parts[0], Base64.NO_WRAP)
                val expected = Base64.decode(parts[1], Base64.NO_WRAP)
                val actual = pbkdf2(trimmed, salt, PBKDF2_ITERATIONS_V1)
                MessageDigest.isEqual(actual, expected)
            }.getOrDefault(false)
        }
        // Legacy plaintext PIN migration fallback
        return MessageDigest.isEqual(
            trimmed.toByteArray(Charsets.UTF_8),
            stored.trim().toByteArray(Charsets.UTF_8)
        )
    }

    private fun pbkdf2(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, PBKDF2_KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
