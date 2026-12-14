// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.platform

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.net.URI

/** Credentials stay in this install, encrypted by an Android Keystore key; backup is disabled. */
open class SecureConnection(private val context: Context, private val defaultEndpoint: String, private val keyAlias: String,
    private val storageName: String = "connection", private val bootstrapName: String = "connection-bootstrap.json") {
    private val preferences = context.getSharedPreferences(storageName, Context.MODE_PRIVATE)
    val endpoint: String get() = preferences.getString("endpoint", defaultEndpoint)!!
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun token(): String = try {
        val encoded = preferences.getString("credential", null)
        if (encoded == null) "" else {
            val value = JSONObject(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(value.getString("iv"), Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(value.getString("data"), Base64.NO_WRAP)), Charsets.UTF_8)
        }
    } catch (_: Exception) { "" }
    fun save(endpoint: String, newToken: String) {
        val address = URI(endpoint)
        require(address.scheme == "https" && !address.host.isNullOrBlank() && address.userInfo == null && address.rawQuery == null && address.rawFragment == null && address.rawPath in listOf("", "/")) { "请填写 HTTPS 服务地址" }
        val token = newToken.ifBlank { token() }
        require(token.isNotBlank() && token.none { it == '\r' || it == '\n' }) { "请填写连接密钥" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val value = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        check(preferences.edit().putString("endpoint", endpoint.trimEnd('/')).putString("credential", value.toString()).commit())
    }
    fun clear() { check(preferences.edit().clear().commit()) }
    /** Optional owner-only ADB setup: run-as writes this private file, never an exported Intent. */
    fun consumeBootstrap() {
        val file = File(context.filesDir, bootstrapName)
        if (!file.exists()) return
        require(file.length() <= 8192)
        val value = JSONObject(file.readText())
        save(value.getString("endpoint"), value.getString("token"))
        check(file.delete())
    }
}
