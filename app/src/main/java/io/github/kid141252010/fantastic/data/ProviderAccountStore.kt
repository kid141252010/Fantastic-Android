package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.util.UUID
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
    private val cipher = KeystoreAccountCipher(KEY_ALIAS)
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
                json.decodeFromString<ProviderAccountSession>(cipher.decrypt(provider.storageKey, encoded))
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

    fun updateCredentials(
        expected: ProviderAccountSession,
        expectedGeneration: Long,
        update: (Map<String, String>) -> Map<String, String>,
    ): ProviderAccountSession = synchronized(lock) {
        val current = sessions[expected.provider]?.takeIf {
            it.accountId == expected.accountId && it.sessionId == expected.sessionId &&
                generation(expected.provider) == expectedGeneration
        } ?: throw IOException("Account changed; discard credential update")
        val credentials = update(current.credentials)
        if (credentials == current.credentials) return@synchronized current
        val updated = current.copy(credentials = credentials)
        persist(sessions + (expected.provider to updated))
        sessions[expected.provider] = updated
        publish()
        updated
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
            provider.storageKey to cipher.encrypt(provider.storageKey, json.encodeToString(session))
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

    private companion object { const val KEY_ALIAS = "fantastic.provider-sessions.v1" }
}
