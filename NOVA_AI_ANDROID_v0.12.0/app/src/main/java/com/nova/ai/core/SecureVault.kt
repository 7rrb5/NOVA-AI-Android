package com.nova.ai.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts app-owned settings and chat history with an AES-GCM key held by Android Keystore. */
class SecureVault(context: Context) {
    private val directory = File(context.noBackupFilesDir, "nova-vault").apply { mkdirs() }
    private val alias = "nova.ai.local.vault.v1"
    private val transformation = "AES/GCM/NoPadding"

    @Synchronized
    fun put(name: String, plainText: String) {
        require(name.matches(Regex("[a-zA-Z0-9._-]{1,80}"))) { "Invalid vault entry name" }
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val payload = ByteBuffer.allocate(4 + iv.size + encrypted.size)
            .putInt(iv.size).put(iv).put(encrypted).array()
        val target = File(directory, "$name.enc")
        val temp = File(directory, "$name.enc.tmp")
        temp.writeBytes(payload)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @Synchronized
    fun get(name: String): String? {
        require(name.matches(Regex("[a-zA-Z0-9._-]{1,80}"))) { "Invalid vault entry name" }
        val source = File(directory, "$name.enc")
        if (!source.isFile) return null
        return try {
            val data = ByteBuffer.wrap(source.readBytes())
            val ivSize = data.int
            require(ivSize in 12..16 && data.remaining() > ivSize) { "Invalid encrypted payload" }
            val iv = ByteArray(ivSize)
            data.get(iv)
            val encrypted = ByteArray(data.remaining())
            data.get(encrypted)
            val cipher = Cipher.getInstance(transformation)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            // Fail closed. Do not return corrupted or unauthenticated plaintext.
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
