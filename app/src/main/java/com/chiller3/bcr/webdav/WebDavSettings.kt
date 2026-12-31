// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
internal data class WebDavSettings(
    val enabled: Boolean,
    val address: String,
    val username: String,
    val password: String,
) {
    val destination: String
        get() = MessageDigest.getInstance("SHA-256")
            .digest("$address\u0000$username".toByteArray()).toHexString()
}

internal class WebDavSettingsStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "webdav-settings"))

    fun read(): WebDavSettings? = synchronized(lock) {
        val encrypted = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false),
            GCMParameterSpec(128, encrypted.copyOfRange(0, IV_SIZE)))
        val plain = cipher.doFinal(encrypted, IV_SIZE, encrypted.size - IV_SIZE)
        Json.decodeFromString<WebDavSettings>(plain.decodeToString())
    }

    fun save(settings: WebDavSettings) = synchronized(lock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        check(cipher.iv.size == IV_SIZE)
        val plain = Json.encodeToString(settings).encodeToByteArray()
        val encrypted = cipher.iv + cipher.doFinal(plain)
        val output = file.startWrite()
        try {
            output.write(encrypted)
            output.fd.sync()
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        if (!file.readFully().contentEquals(encrypted)) {
            throw IOException("Failed to persist WebDAV settings")
        }
    }

    private fun key(create: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as SecretKey?
        if (existing != null) return existing
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "webdav-settings"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private val lock = Any()
    }
}
