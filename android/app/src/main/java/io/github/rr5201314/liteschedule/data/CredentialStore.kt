package io.github.rr5201314.liteschedule.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 记住的教务账号密码：只存本机，且必须加密。
 *
 * 做法：密钥放在 Android Keystore 里（不出系统密钥库），账号、密码分别用
 * AES/GCM 加密后存进独立的 SharedPreferences（lite_credentials）。
 * 这个 prefs 文件已在 backup_rules / data_extraction_rules 里排除，
 * 云备份和换机迁移都不会把它带走。
 *
 * 解密失败（比如密钥失效）时直接清掉已存内容，让用户重新输一次，
 * 不要把异常抛到界面上。
 */
object CredentialStore {

    private const val TAG = "LiteScheduleCred"
    private const val PREF = "lite_credentials"
    private const val KEY_ALIAS = "lite_schedule_credentials"
    private const val KEY_USER = "enc_user"
    private const val KEY_PASS = "enc_pass"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun hasSaved(ctx: Context): Boolean =
        prefs(ctx).contains(KEY_USER) && prefs(ctx).contains(KEY_PASS)

    /** 保存成功返回 true；失败要让界面知道，不能静默（2026-12-14 踩坑） */
    fun save(ctx: Context, username: String, password: String): Boolean {
        if (username.isBlank() || password.isEmpty()) return false
        val encUser = encrypt(username) ?: return false
        val encPass = encrypt(password) ?: return false
        prefs(ctx).edit().putString(KEY_USER, encUser).putString(KEY_PASS, encPass).apply()
        return true
    }

    /** 读回账号 to 密码；没存过或解密失败返回 null（解密失败时会顺手清掉坏数据） */
    fun load(ctx: Context): Pair<String, String>? {
        val encUser = prefs(ctx).getString(KEY_USER, null) ?: return null
        val encPass = prefs(ctx).getString(KEY_PASS, null) ?: return null
        val user = decrypt(encUser)
        val pass = decrypt(encPass)
        if (user == null || pass == null) {
            clear(ctx)
            return null
        }
        return user to pass
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY_USER).remove(KEY_PASS).apply()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    /** 密文格式：Base64( IV(12字节) + GCM密文 )。失败记日志（不记明文） */
    private fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP)
    }.onFailure { Log.e(TAG, "encrypt failed", it) }.getOrNull()

    private fun decrypt(encoded: String): String? = runCatching {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        require(raw.size > GCM_IV_BYTES)
        val iv = raw.copyOfRange(0, GCM_IV_BYTES)
        val body = raw.copyOfRange(GCM_IV_BYTES, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(body), Charsets.UTF_8)
    }.onFailure { Log.e(TAG, "decrypt failed", it) }.getOrNull()
}
