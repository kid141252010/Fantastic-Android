package io.github.kid141252010.fantastic.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class MusicProvider(val storageKey: String) { QQ("qq"), Netease("netease") }

internal val Source.musicProvider: MusicProvider?
    get() = when (this) {
        Source.QQ -> MusicProvider.QQ
        Source.Netease -> MusicProvider.Netease
        Source.Apple -> null
    }

@Serializable
internal enum class MembershipState { Unknown, Active, Inactive }

/** Only this encrypted, excluded-from-backup payload contains provider credentials. */
@Serializable
internal data class ProviderAccountSession(
    val provider: MusicProvider,
    val accountId: String,
    val displayName: String,
    val credentials: Map<String, String>,
    val membership: MembershipState = MembershipState.Unknown,
    val membershipExpiresAtMs: Long? = null,
    val membershipCheckedAtMs: Long = 0,
    val sessionId: String = UUID.randomUUID().toString(),
)

internal data class ProviderAccountSummary(
    val provider: MusicProvider,
    val accountId: String,
    val displayName: String,
    val membership: MembershipState,
    val sessionId: String = "",
)

/** AES-GCM at rest; immutable in-memory sessions avoid decrypting on the audio read path. */
internal class ProviderAccountStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "provider-sessions.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val sessions = mutableMapOf<MusicProvider, ProviderAccountSession>()
    private val generations = mutableMapOf<MusicProvider, Long>()
    private val _summaries = MutableStateFlow<Map<MusicProvider, ProviderAccountSummary>>(emptyMap())
    val summaries: StateFlow<Map<MusicProvider, ProviderAccountSummary>> = _summaries.asStateFlow()

    init {
        val stored = try {
            json.decodeFromString<Map<String, String>>(file.openRead().bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            emptyMap()
        }
        for (provider in MusicProvider.entries) {
            val encoded = stored[provider.storageKey] ?: continue
            val session = try {
                json.decodeFromString<ProviderAccountSession>(decrypt(provider, encoded))
                    .takeIf { it.provider == provider && it.accountId.isNotBlank() && it.sessionId.isNotBlank() }
            } catch (_: Exception) { null }
            if (session != null) sessions[provider] = session.copy(membership = MembershipState.Unknown, membershipCheckedAtMs = 0)
        }
        publish()
    }

    fun session(provider: MusicProvider): ProviderAccountSession? = synchronized(lock) { sessions[provider] }
    fun generation(provider: MusicProvider): Long = synchronized(lock) { generations[provider] ?: 0L }

    fun saveIfGeneration(session: ProviderAccountSession, expectedGeneration: Long): ProviderAccountSummary = synchronized(lock) {
        if (generation(session.provider) != expectedGeneration) throw IOException("Account changed during login; scan again")
        require(session.accountId.isNotBlank() && session.sessionId.isNotBlank())
        val updated = sessions + (session.provider to session)
        persist(updated)
        sessions[session.provider] = session
        generations[session.provider] = expectedGeneration + 1
        publish()
        session.summary()
    }

    fun updateMembership(
        expected: ProviderAccountSession, membership: MembershipState, expiresAtMs: Long? = null,
    ): ProviderAccountSummary = synchronized(lock) {
        val current = sessions[expected.provider]
            ?.takeIf { it.sessionId == expected.sessionId } ?: throw IOException("Account changed; discard response")
        val updated = current.copy(membership = membership, membershipExpiresAtMs = expiresAtMs,
            membershipCheckedAtMs = System.currentTimeMillis())
        sessions[expected.provider] = updated
        publish()
        updated.summary()
    }

    fun clear(provider: MusicProvider) = synchronized(lock) {
        // Invalidate in-flight logins even if there is not yet a signed-in session.
        persist(sessions - provider)
        sessions.remove(provider)
        generations[provider] = generation(provider) + 1
        publish()
    }

    private fun publish() { _summaries.value = sessions.mapValues { it.value.summary() } }
    private fun ProviderAccountSession.summary() = ProviderAccountSummary(provider, accountId, displayName, membership, sessionId)

    private fun persist(updated: Map<MusicProvider, ProviderAccountSession>) {
        val encoded = updated.entries.associate { (provider, session) ->
            provider.storageKey to encrypt(provider, json.encodeToString(session))
        }
        val output = file.startWrite()
        try {
            output.write(json.encodeToString(encoded).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw IOException("Unable to persist provider session", error)
        }
    }

    private fun encrypt(provider: MusicProvider, text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(provider.storageKey.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(provider: MusicProvider, value: String): String {
        val payload = Base64.decode(value, Base64.NO_WRAP)
        if (payload.size <= 28) throw IOException("Invalid encrypted session")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, payload, 0, 12))
        cipher.updateAAD(provider.storageKey.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(payload, 12, payload.size - 12).toString(Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private companion object { const val KEY_ALIAS = "fantastic.provider-sessions.v1" }
}
