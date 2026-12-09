package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 認証トークン・シークレットを Android Keystore (AES-256-GCM) で暗号化して
 * SharedPreferences へ読み書きするドライバ層。
 *
 *   [MusicLibraryStore / DriveSessionCache]
 *                    │
 *                    v
 *          SecureSecretStore ──▶ AndroidKeyStore (AES/GCM/NoPadding)
 *                    │
 *                    v
 *        SharedPreferences ("enc_v1:<base64(iv + ciphertext)>")
 *
 * 既存の平文データが保存されていた場合は初回読み取り時に透過的に暗号化へ移行する。
 */
internal object SecureSecretStore {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "kennys_drive_secret_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val CIPHER_PREFIX = "enc_v1:"
    private const val AES_KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private const val FALLBACK_SALT = "kennys_fallback_aes_v1"

    private val keyLock = Any()

    @Volatile
    private var cachedKey: SecretKey? = null

    /** 平文を暗号化して SharedPreferences へ保存する（空文字ならキーを削除する） */
    fun writeSecret(
        context: Context,
        prefs: SharedPreferences,
        key: String,
        plainText: String
    ) {
        if (plainText.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val encrypted = encrypt(context.applicationContext, plainText)
        prefs.edit().putString(key, encrypted).apply()
    }

    /** SharedPreferences から復号して返す。旧平文が残っていた場合はその場で暗号化移行する */
    fun readSecret(
        context: Context,
        prefs: SharedPreferences,
        key: String
    ): String {
        val stored = prefs.getString(key, null).orEmpty()
        if (stored.isEmpty()) {
            return ""
        }
        if (!stored.startsWith(CIPHER_PREFIX)) {
            val migrated = runCatching { encrypt(context.applicationContext, stored) }.getOrNull()
            if (!migrated.isNullOrBlank()) {
                prefs.edit().putString(key, migrated).apply()
            }
            return stored
        }
        return decrypt(context.applicationContext, stored).orEmpty()
    }

    internal fun isEncryptedValue(raw: String?): Boolean {
        return !raw.isNullOrBlank() && raw.startsWith(CIPHER_PREFIX)
    }

    internal fun encrypt(context: Context, plainText: String): String {
        val secretKey = resolveKey(context)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))

        val payload = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(cipherBytes, 0, payload, iv.size, cipherBytes.size)
        val encoded = Base64.encodeToString(payload, Base64.NO_WRAP)
        return "$CIPHER_PREFIX$encoded"
    }

    internal fun decrypt(context: Context, stored: String): String? {
        if (!stored.startsWith(CIPHER_PREFIX)) {
            return stored
        }
        return runCatching {
            val encoded = stored.removePrefix(CIPHER_PREFIX)
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= GCM_IV_BYTES) {
                return null
            }
            val iv = payload.copyOfRange(0, GCM_IV_BYTES)
            val cipherBytes = payload.copyOfRange(GCM_IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, resolveKey(context), spec)
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun resolveKey(context: Context): SecretKey {
        cachedKey?.let { return it }
        synchronized(keyLock) {
            cachedKey?.let { return it }
            val key = loadOrCreateKeystoreKey() ?: buildJvmFallbackKey(context)
            cachedKey = key
            return key
        }
    }

    private fun loadOrCreateKeystoreKey(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                return@runCatching existing
            }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(AES_KEY_BITS)
                .build()
            gen.init(spec)
            gen.generateKey()
        }.getOrNull()
    }

    // Robolectric 等 AndroidKeyStore 非搭載 JVM テスト環境用の決定論的フォールバック鍵
    private fun buildJvmFallbackKey(context: Context): SecretKey {
        val seed = "${context.packageName}:$FALLBACK_SALT".toByteArray(StandardCharsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(seed)
        return SecretKeySpec(digest, KeyProperties.KEY_ALGORITHM_AES)
    }
}
