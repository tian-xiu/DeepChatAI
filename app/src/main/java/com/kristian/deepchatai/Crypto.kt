package com.kristian.deepchatai

import android.content.SharedPreferences
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API Key 加密存储：AES/GCM 密钥由 AndroidKeyStore 生成并保管，
 * SharedPreferences 里只存 IV + 密文（Base64）。不引入 security-crypto 库。
 * v1 的明文 api_key 会在首次读取时迁移并删除。
 */
object ApiKeyStore {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "DeepChatAIApiKey"
    private const val PREF_ENC = "api_key_enc"

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE)
        ks.load(null)
        val existing = ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val gen = KeyGenerator.getInstance("AES", KEYSTORE)
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            ALIAS,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    fun save(prefs: SharedPreferences, plainKey: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plainKey.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, packed, 0, iv.size)
        System.arraycopy(ct, 0, packed, iv.size, ct.size)
        prefs.edit()
            .putString(PREF_ENC, Base64.encodeToString(packed, Base64.NO_WRAP))
            .remove("api_key") // 删除 v1 明文残留
            .apply()
    }

    fun load(prefs: SharedPreferences): String {
        // v1 迁移：明文 key 存在时先加密保存再读。加密失败也不抛异常，
        // 否则会在 MainActivity.onCreate 里直接闪退；下次启动再重试迁移。
        val legacy = prefs.getString("api_key", null)
        if (!legacy.isNullOrBlank()) {
            try {
                save(prefs, legacy.trim())
            } catch (_: Exception) {
            }
        }
        val packed = prefs.getString(PREF_ENC, null) ?: return ""
        return try {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            val iv = bytes.copyOfRange(0, 12)
            val ct = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, getOrCreateKey(),
                GCMParameterSpec(128, iv)
            )
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun clear(prefs: SharedPreferences) {
        prefs.edit().remove(PREF_ENC).remove("api_key").apply()
    }
}
