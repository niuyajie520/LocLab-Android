package com.loclab.freelocation.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore 里的 AES-256-GCM，用来加密存在私有 SharedPreferences 里的密钥（AI Key、WebDAV 密码、
 * GitHub Token、OpenCelliD Key）。密文 = Base64(IV 12 字节 + 密文 + 16 字节 tag)，和 1.x 的 AiConfig 格式一致。
 * 每类数据用自己的别名，互不影响；密钥不可导出，换机/清数据后旧密文解不开，调用方按“未设置”处理。
 */
class KeyStoreCipher(private val alias: String) {

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        require(raw.size > GCM_IV_LEN) { "ciphertext too short" }
        val iv = raw.copyOfRange(0, GCM_IV_LEN)
        val body = raw.copyOfRange(GCM_IV_LEN, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    /** 解不开（密钥丢了、数据损坏）就当没设置。 */
    fun decryptOrEmpty(encoded: String?): String =
        if (encoded.isNullOrEmpty()) "" else runCatching { decrypt(encoded) }.getOrDefault("")

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12

        /** 云同步、基站数据库等扩展功能共用；AI 用自己的 loclab_ai_key。 */
        val addons: KeyStoreCipher by lazy { KeyStoreCipher("loclab_secret_key") }
    }
}
