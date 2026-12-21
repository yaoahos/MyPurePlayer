package com.yaoahos.mypureplayer.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SMB 凭据落盘加密。
 *
 * 用 Keystore 里一把固定 KEK（AES-256/GCM，不要求用户认证——否则冷启动无法自动
 * 还原已保存的共享）加密 服务端 密码。密文以 "CR:" 开头；空串和没有前缀的历史明文
 * 原样返回，保证从旧版本升级后已保存的服务器仍能连上。
 */
class CredentialCipher(private val alias: String = DEFAULT_ALIAS) {

    companion object {
        private const val DEFAULT_ALIAS = "mypureplayer_smb_cred_v1"
        private const val PREFIX = "CR:"
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /**
     * 本机钥匙是否还在：只查询、绝不新建。
     *
     * 卸载重装、系统还原、换机后从备份恢复配置文件，都会让属于本应用的 Keystore 钥匙
     * 消失（它们不参与备份）。密文还在、钥匙没了，[key] 会静默新建一把不同的钥匙，
     * 用它解旧密文必然失败 —— 界面只会显示「认证失败」，用户以为自己记错了密码。
     * 这里给上层一个只查询的存在性判断，用来区分这种「钥匙丢失」。
     */
    fun keyExists(): Boolean = runCatching {
        keyStore().containsAlias(alias)
    }.getOrDefault(false)

    /**
     * 是否出现过「密文在、钥匙丢」。粘滞：加载时可能遍历多条服务器，
     * 一条成功解密不能把另一条的丢失标志抹掉。只有用户重新保存密码后显式清除。
     */
    @Volatile
    var keyLost: Boolean = false
        private set

    /** 用户重新录入并保存密码成功后调用，清除丢失标志 */
    fun clearKeyLost() {
        keyLost = false
    }

    private fun key(): SecretKey {
        val ks = keyStore()
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val combined = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    /** 这条密码是否已经是密文（旧版本直接存明文，需要在这里识别出来重写） */
    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    fun decrypt(stored: String): String {
        if (stored.isEmpty() || !stored.startsWith(PREFIX)) return stored // 历史明文
        // 必须在 key() 之前判断：key() 发现别名不存在会新建一把新钥匙，
        // 之后再查就永远「存在」，也就分不出是换钥匙还是密码本身错了。
        if (!keyExists()) {
            keyLost = true
            android.util.Log.w("CredentialCipher", "凭据密文存在但本机钥匙丢失（$alias），按未保存处理")
            return ""
        }
        return runCatching {
            val combined = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (combined.size <= 12) return stored
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, combined.copyOfRange(0, 12)))
            String(cipher.doFinal(combined.copyOfRange(12, combined.size)), Charsets.UTF_8)
        }.getOrElse { t ->
            // 钥匙在但仍解不开：密文损坏或被改过，与「钥匙丢失」分开记录
            android.util.Log.e("CredentialCipher", "凭据解密失败，按未保存处理：${t.message}")
            ""
        }
    }
}
