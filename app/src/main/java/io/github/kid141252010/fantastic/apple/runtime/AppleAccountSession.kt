package io.github.kid141252010.fantastic.apple.runtime

import android.content.Context
import android.util.AtomicFile
import io.github.kid141252010.fantastic.data.KeystoreAccountCipher
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun appleAccountKey(accountId: String): String = MessageDigest.getInstance("SHA-256")
    .digest(accountId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal data class AppleAccountIdentity(val accountId: String, val storefront: String) {
    val accountKey: String get() = appleAccountKey(accountId)
    override fun toString(): String = "AppleAccountIdentity(redacted)"
}

/** Only the authenticated, excluded-from-backup ciphertext may contain these fields. */
@Serializable
internal class ApplePersistedSession(
    val accountId: String,
    val storefront: String,
    val accountKey: String,
    val musicUserToken: String,
    val mintedAtMs: Long,
    // The native exchange supplies an opaque token, not an expiry. Null means unknown,
    // never an invented lifetime; Apple's read-only validation remains authoritative.
    val expiresAtMs: Long? = null,
    val validatedAtMs: Long = 0,
    val schema: Int = 1,
) {
    fun matches(identity: AppleAccountIdentity): Boolean = accountId == identity.accountId &&
        storefront == identity.storefront && accountKey == identity.accountKey
    fun validated(now: Long) = ApplePersistedSession(accountId, storefront, accountKey, musicUserToken,
        mintedAtMs, expiresAtMs, now, schema)
    override fun toString(): String = "ApplePersistedSession(redacted)"
}

/** Same AES-GCM/Keystore/AtomicFile/noBackupFilesDir pattern as ProviderAccountStore.
 * Separate files prevent the app's QQ/NetEase writer from replacing the runtime process's session.
 */
internal class AppleAccountSessionStore(
    private val readEncrypted: () -> String?,
    private val writeEncrypted: (String?) -> Unit,
    private val cipher: KeystoreAccountCipher,
) {
    private constructor(disk: SessionDisk) : this(disk::read, disk::write,
        KeystoreAccountCipher("fantastic.apple-session.v1"))
    constructor(context: Context) : this(SessionDisk(context.applicationContext))
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): ApplePersistedSession? = try {
        readEncrypted()?.let { encoded ->
            json.decodeFromString<ApplePersistedSession>(cipher.decrypt(AAD, encoded)).also {
                require(it.schema == 1 && it.accountId.isNotBlank() && it.storefront.isNotBlank() &&
                    it.accountKey == appleAccountKey(it.accountId) && it.musicUserToken.isNotBlank() &&
                    it.mintedAtMs > 0 && it.validatedAtMs >= 0 &&
                    (it.expiresAtMs == null || it.expiresAtMs > it.mintedAtMs))
            }
        }
    } catch (_: Exception) { throw IOException("apple_session_storage_unreadable") }

    fun save(session: ApplePersistedSession) {
        try { writeEncrypted(cipher.encrypt(AAD, json.encodeToString(session))) }
        catch (_: Exception) { throw IOException("apple_session_storage_failed") }
    }

    fun clear() {
        try { writeEncrypted(null) }
        catch (_: Exception) { throw IOException("apple_session_storage_failed") }
    }

    private class SessionDisk(context: Context) {
        private val file = AtomicFile(File(context.noBackupFilesDir, "apple-account-session.enc"))
        fun read(): String? = try { file.openRead().bufferedReader().use { it.readText() } }
        catch (failure: FileNotFoundException) { if (file.baseFile.exists()) throw failure else null }
        fun write(value: String?) {
            if (value == null) {
                file.delete()
                check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() &&
                    !File(file.baseFile.path + ".new").exists())
                return
            }
            val output = file.startWrite()
            try {
                output.write(value.toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
        }
    }

    private companion object { const val AAD = "fantastic.apple-account-session.v1" }
}

internal enum class AppleSessionValidation { Valid, Unauthorized, Forbidden, Deferred }

/** Fixed values only. Persistence: 0 untouched, 1 miss, 2 hit, 3 unreadable, 4 saved, 5 cleared.
 * Validation: 0 none, 1 checking, 2 valid, 3 invalid, 4 deferred.
 * Reason: 0 none, 1 absent, 2 identity mismatch, 3 expired, 4 unreadable,
 * 6 logout, 7 new login, 8 session invalidated, 401 unauthorized, 403 forbidden.
 */
internal data class AppleSessionDiagnostics(val persistence: Int = 0, val validation: Int = 0, val reason: Int = 0) {
    fun wire(): IntArray = intArrayOf(persistence, validation, reason)
}

/** One validated identity; network validation does not hold the invalidation/storage lock. */
internal class AppleSessionRecovery(
    private val store: AppleAccountSessionStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var revision = 0L
    private var active: ApplePersistedSession? = null
    @Volatile var diagnostics = AppleSessionDiagnostics()
        private set

    fun current(identity: AppleAccountIdentity): ApplePersistedSession? = synchronized(lock) {
        active?.takeIf { it.matches(identity) }
    }

    fun restore(identity: AppleAccountIdentity?, validate: (ApplePersistedSession) -> AppleSessionValidation): Boolean {
        val captured = synchronized(lock) {
            active = null
            val stored = try { store.load() } catch (_: IOException) {
                clearLocked(4, persistence = 3)
                return false
            }
            if (stored == null) {
                diagnostics = AppleSessionDiagnostics(1, 0, if (identity == null) 0 else 1)
                return false
            }
            diagnostics = AppleSessionDiagnostics(2, 1)
            if (identity == null || !stored.matches(identity)) { clearLocked(2); return false }
            if (stored.expiresAtMs?.let { it <= now() } == true) { clearLocked(3); return false }
            revision to stored
        }
        val result = validate(captured.second)
        return synchronized(lock) {
            // A logout/new login during the HTTP call owns the newer state, including the file.
            if (revision != captured.first) return false
            when (result) {
                AppleSessionValidation.Valid -> {
                    val validated = captured.second.validated(now())
                    store.save(validated)
                    active = validated
                    diagnostics = AppleSessionDiagnostics(2, 2)
                    true
                }
                AppleSessionValidation.Unauthorized -> { clearLocked(401); false }
                AppleSessionValidation.Forbidden -> { clearLocked(403); false }
                AppleSessionValidation.Deferred -> {
                    diagnostics = AppleSessionDiagnostics(2, 4)
                    false // Offline/server failures keep ciphertext, not a forged signed-in state.
                }
            }
        }
    }

    fun minted(identity: AppleAccountIdentity, token: String) = synchronized(lock) {
        check(token.isNotBlank()) { "apple_auth_account_missing" }
        val session = ApplePersistedSession(identity.accountId, identity.storefront, identity.accountKey, token, now())
        store.save(session)
        active = session
        revision++
        diagnostics = AppleSessionDiagnostics(4)
    }

    fun clear(reason: Int) = synchronized(lock) { clearLocked(reason) }

    private fun clearLocked(reason: Int, persistence: Int = 5) {
        revision++
        active = null
        store.clear()
        diagnostics = AppleSessionDiagnostics(persistence, 3, reason)
    }
}
