package io.github.kid141252010.fantastic.apple.runtime

import android.content.Context
import android.util.AtomicFile
import io.github.kid141252010.fantastic.apple.hiro.HiroCrypto
import io.github.kid141252010.fantastic.apple.hiro.HiroDeviceProfile
import io.github.kid141252010.fantastic.apple.hiro.HiroStoreSession
import io.github.kid141252010.fantastic.apple.hiro.HiroTokenState
import io.github.kid141252010.fantastic.data.KeystoreAccountCipher
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONObject

private const val MAX_ENCRYPTED_SESSION_CHARS = 1_048_576

internal fun appleAccountKey(accountId: String): String = HiroCrypto.hex(HiroCrypto.sha256(accountId.toByteArray(Charsets.UTF_8)))

/** Sensitive structured state is serialized only into the service's Keystore envelope. */
internal class AppleHiroPersistedSession(
    val accountDsid: String,
    val accountKey: String,
    val storefront: String,
    val profile: HiroDeviceProfile,
    val storeSession: HiroStoreSession,
    val tokens: HiroTokenState?,
    val validatedAtMs: Long,
    val schema: Int = 2,
) {
    init {
        require(schema == 2 && accountDsid.isNotBlank() && accountKey == appleAccountKey(accountDsid) &&
            storefront.isNotBlank() && accountDsid == storeSession.dsid && storefront == storeSession.storefront &&
            profile.guid == storeSession.guid && profile.machineIdHeader() == storeSession.machineId && validatedAtMs >= 0)
    }
    fun validated(now: Long, tokenState: HiroTokenState? = tokens) = AppleHiroPersistedSession(
        accountDsid, accountKey, storefront, profile, storeSession, tokenState, now)
    fun toJson(): JSONObject = JSONObject().put("schema", schema).put("accountDsid", accountDsid)
        .put("accountKey", accountKey).put("storefront", storefront).put("profile", profile.toJson())
        .put("storeSession", storeSession.toJson()).put("tokens", tokens?.toJson() ?: JSONObject.NULL)
        .put("validatedAtMs", validatedAtMs)
    override fun toString(): String = "AppleHiroPersistedSession(redacted)"
    companion object {
        fun fromJson(json: JSONObject): AppleHiroPersistedSession = AppleHiroPersistedSession(
            json.getString("accountDsid"), json.getString("accountKey"), json.getString("storefront"),
            HiroDeviceProfile.fromJson(json.getJSONObject("profile")), HiroStoreSession.fromJson(json.getJSONObject("storeSession")),
            if (json.isNull("tokens")) null else HiroTokenState.fromJson(json.getJSONObject("tokens")),
            json.getLong("validatedAtMs"), json.getInt("schema"))
        fun authenticated(profile: HiroDeviceProfile, session: HiroStoreSession, tokens: HiroTokenState? = null) =
            AppleHiroPersistedSession(session.dsid, appleAccountKey(session.dsid), session.storefront, profile, session, tokens, 0)
    }
}

internal class AppleSessionMigrationRequired : IOException("apple_session_migration_required")

internal class AppleAccountSessionStore(
    private val readEncrypted: () -> String?,
    private val writeEncrypted: (String?) -> Unit,
    private val cipher: KeystoreAccountCipher,
) {
    // Retain the key alias only to identify and discard the non-migratable v1 envelope.
    private constructor(disk: SessionDisk) : this(disk::read, disk::write, KeystoreAccountCipher("fantastic.apple-session.v1"))
    constructor(context: Context) : this(SessionDisk(context.applicationContext))

    fun load(): AppleHiroPersistedSession? {
        val encoded = try { readEncrypted() } catch (_: Exception) { throw IOException("apple_session_storage_unreadable") } ?: return null
        try {
            if (!encoded.startsWith('{')) {
                val legacy = JSONObject(cipher.decrypt(LEGACY_AAD, encoded))
                if (legacy.optInt("schema", 1) == 1) { clear(); throw AppleSessionMigrationRequired() }
                throw IOException("apple_session_storage_unreadable")
            }
            val envelope = JSONObject(encoded)
            if (envelope.getInt("schema") != 2) throw IOException("apple_session_storage_unreadable")
            val document = JSONObject(cipher.decrypt(AAD, envelope.getString("ciphertext")))
            if (document.optInt("schema") == 1) { clear(); throw AppleSessionMigrationRequired() }
            return AppleHiroPersistedSession.fromJson(document)
        } catch (migration: AppleSessionMigrationRequired) { throw migration }
        catch (_: Exception) { throw IOException("apple_session_storage_unreadable") }
    }
    fun save(session: AppleHiroPersistedSession) {
        try {
            val encrypted = cipher.encrypt(AAD, session.toJson().toString())
            val encoded = JSONObject().put("schema", 2).put("ciphertext", encrypted).toString()
            if (encoded.length > MAX_ENCRYPTED_SESSION_CHARS) throw IOException("apple_session_storage_too_large")
            writeEncrypted(encoded)
        } catch (_: Exception) { throw IOException("apple_session_storage_failed") }
    }
    fun clear() {
        try { writeEncrypted(null) } catch (_: Exception) { throw IOException("apple_session_storage_failed") }
    }
    private class SessionDisk(context: Context) {
        private val file = AtomicFile(File(context.noBackupFilesDir, "apple-account-session.enc"))
        fun read(): String? = try { file.openRead().bufferedReader().use { reader ->
            val text = StringBuilder()
            val block = CharArray(4096)
            while (true) { val count = reader.read(block); if (count < 0) break
                if (text.length + count > MAX_ENCRYPTED_SESSION_CHARS) throw IOException("apple_session_storage_unreadable")
                text.append(block, 0, count)
            }
            text.toString()
        } } catch (failure: FileNotFoundException) { if (file.baseFile.exists()) throw failure else null }
        fun write(value: String?) {
            if (value == null) {
                file.delete()
                check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() && !File(file.baseFile.path + ".new").exists())
                return
            }
            if (value.length > MAX_ENCRYPTED_SESSION_CHARS) throw IOException("apple_session_storage_too_large")
            val output = file.startWrite()
            try { output.write(value.toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
            catch (failure: Exception) { file.failWrite(output); throw failure }
        }
    }
    private companion object {
        const val AAD = "fantastic.apple-account-session.hiro.v2"
        const val LEGACY_AAD = "fantastic.apple-account-session.v1"
    }
}

internal enum class AppleSessionValidation { Valid, Unauthorized, Forbidden, Deferred }
internal data class AppleSessionDiagnostics(val persistence: Int = 0, val validation: Int = 0, val reason: Int = 0) {
    fun wire(): IntArray = intArrayOf(persistence, validation, reason)
}

/** Validation runs outside the storage lock; only its captured revision can publish or persist. */
internal class AppleSessionRecovery(private val store: AppleAccountSessionStore, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private var revision = 0L
    private var active: AppleHiroPersistedSession? = null
    @Volatile var diagnostics = AppleSessionDiagnostics()
        private set
    fun revision(): Long = synchronized(lock) { revision }
    fun current(): AppleHiroPersistedSession? = synchronized(lock) { active }
    fun restore(validate: (AppleHiroPersistedSession) -> AppleSessionValidation): Boolean {
        val captured = synchronized(lock) {
            active = null
            val stored = try { store.load() } catch (_: AppleSessionMigrationRequired) {
                clearLocked(9); return false
            } catch (_: IOException) { clearLocked(4, 3); return false }
            if (stored == null) { diagnostics = AppleSessionDiagnostics(1); return false }
            diagnostics = AppleSessionDiagnostics(2, 1)
            revision to stored
        }
        val result = validate(captured.second)
        return synchronized(lock) {
            if (revision != captured.first) return false
            when (result) {
                AppleSessionValidation.Valid -> {
                    val validated = captured.second.validated(now())
                    store.save(validated); active = validated
                    diagnostics = AppleSessionDiagnostics(2, 2); true
                }
                AppleSessionValidation.Unauthorized -> { clearLocked(401); false }
                AppleSessionValidation.Forbidden -> { clearLocked(403); false }
                AppleSessionValidation.Deferred -> { diagnostics = AppleSessionDiagnostics(2, 4); false }
            }
        }
    }
    fun saveIfRevision(session: AppleHiroPersistedSession, expected: Long, authenticated: Boolean) = synchronized(lock) {
        check(revision == expected) { "runtime_session_changed" }
        store.save(session)
        active = if (authenticated) session else null
        diagnostics = AppleSessionDiagnostics(4, if (authenticated) 2 else 4)
    }
    fun discardActive() = synchronized(lock) {
        revision++
        active = null
        diagnostics = AppleSessionDiagnostics(2, 4)
    }

    fun clear(reason: Int): Long = synchronized(lock) { clearLocked(reason); revision }
    private fun clearLocked(reason: Int, persistence: Int = 5) {
        revision++; active = null; store.clear()
        diagnostics = AppleSessionDiagnostics(persistence, 3, reason)
    }
}
