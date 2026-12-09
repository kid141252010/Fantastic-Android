package io.github.kid141252010.fantastic.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Shared provider/Apple credential envelope; the key never leaves AndroidKeyStore. */
internal class KeystoreAccountCipher(private val key: () -> SecretKey) {
    constructor(alias: String) : this({ androidKey(alias) })

    fun encrypt(storageKey: String, text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val aad = storageKey.toByteArray(Charsets.UTF_8)
        val plaintext = text.toByteArray(Charsets.UTF_8)
        try {
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(plaintext)
            try {
                val iv = cipher.iv ?: throw IOException("Invalid encrypted session")
                try {
                    val payload = iv + encrypted
                    try { return Base64.getEncoder().encodeToString(payload) }
                    finally { payload.fill(0) }
                } finally { iv.fill(0) }
            } finally { encrypted.fill(0) }
        } finally {
            plaintext.fill(0)
            aad.fill(0)
        }
    }

    fun decrypt(storageKey: String, value: String): String {
        val payload = Base64.getDecoder().decode(value)
        try {
            if (payload.size <= 28) throw IOException("Invalid encrypted session")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, payload, 0, 12))
            val aad = storageKey.toByteArray(Charsets.UTF_8)
            try {
                cipher.updateAAD(aad)
                val plaintext = cipher.doFinal(payload, 12, payload.size - 12)
                try { return plaintext.toString(Charsets.UTF_8) }
                finally { plaintext.fill(0) }
            } finally { aad.fill(0) }
        } finally {
            payload.fill(0)
        }
    }

    private companion object {
        fun androidKey(alias: String): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build())
            }.generateKey()
        }
    }
}
