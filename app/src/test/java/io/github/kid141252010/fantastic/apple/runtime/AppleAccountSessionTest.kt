package io.github.kid141252010.fantastic.apple.runtime

import io.github.kid141252010.fantastic.data.KeystoreAccountCipher
import java.io.File
import javax.crypto.spec.SecretKeySpec
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppleAccountSessionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val identity = AppleAccountIdentity("fixture-dsid", "fixture-storefront")
    private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private val validBody = """{"data":[{"id":"us","type":"storefronts"}]}"""

    private fun store(file: File) = AppleAccountSessionStore(
        readEncrypted = { file.takeIf(File::isFile)?.readText() },
        writeEncrypted = { value -> if (value == null) { file.delete(); Unit } else file.writeText(value) },
        cipher = KeystoreAccountCipher { key },
    )

    private fun validator(status: Int, body: String = validBody, onRequest: () -> Unit = {}) =
        AppleSessionValidator({ "fixture-developer-token" }, OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            assertEquals("GET", request.method)
            assertEquals("https://api.music.apple.com/v1/me/storefront", request.url.toString())
            assertEquals("Bearer fixture-developer-token", request.header("Authorization"))
            assertEquals("fixture-media-token", request.header("Music-User-Token"))
            onRequest()
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build())

    private fun minted(file: File): AppleSessionRecovery = AppleSessionRecovery(store(file)) { 1_000L }.also {
        it.minted(identity, "fixture-media-token")
    }

    @Test
    fun writeThenReconstructStoreAndRuntimeRestoresWithOnlyOneReadonlyRequest() {
        val file = temporary.newFolder().resolve("session.enc")
        minted(file)
        val ciphertext = file.readText()
        for (secret in listOf(identity.accountId, identity.storefront, identity.accountKey, "fixture-media-token"))
            assertFalse(ciphertext.contains(secret))
        val secondStore = store(file)
        val reconstructed = AppleSessionRecovery(secondStore) { 2_000L }
        var requests = 0
        assertTrue(reconstructed.restore(identity, validator(200, onRequest = { requests++ })::validate))
        val restored = reconstructed.current(identity)!!
        assertEquals("fixture-media-token", restored.musicUserToken)
        assertEquals(identity.accountId, restored.accountId)
        assertEquals(identity.accountKey, restored.accountKey)
        assertEquals(1_000L, restored.mintedAtMs)
        assertEquals(2_000L, secondStore.load()!!.validatedAtMs)
        assertNull(restored.expiresAtMs)
        assertEquals(1, requests)
        assertEquals(AppleSessionDiagnostics(2, 2), reconstructed.diagnostics)
        assertFalse(restored.toString().contains("fixture"))
        println("restore persistence=2 validation=2 readonly_requests=1 interactive_login_requests=0")
    }

    @Test
    fun unauthorizedAndForbiddenDeletePersistedSessionAndRequireNewLogin() {
        for (status in listOf(401, 403)) {
            val file = temporary.newFolder().resolve("session.enc")
            minted(file)
            val restored = AppleSessionRecovery(store(file)) { 2_000L }
            assertFalse(restored.restore(identity, validator(status)::validate))
            assertNull(restored.current(identity))
            assertFalse(file.exists())
            assertEquals(AppleSessionDiagnostics(5, 3, status), restored.diagnostics)
            val nextProcess = AppleSessionRecovery(store(file))
            assertFalse(nextProcess.restore(identity) { error("No token may be sent after invalidation") })
            println("restore status=$status cleared=1 relogin_required=1")
        }
    }

    @Test
    fun missingAndExpiredSessionDoNotSendAnEmptyOrExpiredToken() {
        val file = temporary.newFolder().resolve("session.enc")
        val recovery = AppleSessionRecovery(store(file)) { 2_000L }
        assertFalse(recovery.restore(identity) { error("Missing token sent") })
        assertEquals(AppleSessionDiagnostics(1, 0, 1), recovery.diagnostics)
        store(file).save(ApplePersistedSession(identity.accountId, identity.storefront, identity.accountKey,
            "fixture-media-token", 1_000L, expiresAtMs = 1_500L))
        assertFalse(recovery.restore(identity) { error("Expired token sent") })
        assertFalse(file.exists())
        assertEquals(3, recovery.diagnostics.reason)
    }

    @Test
    fun accountOrStorefrontMismatchDeletesBeforeAnyValidation() {
        for (other in listOf(identity.copy(accountId = "another-account"), identity.copy(storefront = "another-region"))) {
            val file = temporary.newFolder().resolve("session.enc")
            minted(file)
            val recovery = AppleSessionRecovery(store(file))
            assertFalse(recovery.restore(other) { error("Old identity must not authorize a new account") })
            assertFalse(file.exists())
            assertNull(recovery.current(identity))
            assertEquals(2, recovery.diagnostics.reason)
        }
    }

    @Test
    fun offlineServerFailureAndMalformedSuccessKeepCiphertextForExplicitRetry() {
        for (statusAndBody in listOf(500 to "", 200 to "{}", 200 to "not json")) {
            val file = temporary.newFolder().resolve("session.enc")
            minted(file)
            val recovery = AppleSessionRecovery(store(file))
            assertFalse(recovery.restore(identity, validator(statusAndBody.first, statusAndBody.second)::validate))
            assertNotNull(store(file).load())
            assertNull(recovery.current(identity))
            assertEquals(AppleSessionDiagnostics(2, 4), recovery.diagnostics)
            assertTrue(recovery.restore(identity, validator(200)::validate))
        }
        val file = temporary.newFolder().resolve("session.enc")
        minted(file)
        val recovery = AppleSessionRecovery(store(file))
        val offline = AppleSessionValidator({ "fixture-developer-token" }, OkHttpClient.Builder()
            .addInterceptor { throw java.io.IOException("offline fixture") }.build())
        assertFalse(recovery.restore(identity, offline::validate))
        assertTrue(file.exists())
        val noDeveloperToken = AppleSessionValidator({ null }, OkHttpClient.Builder()
            .addInterceptor { error("No request without the catalogue token") }.build())
        assertFalse(recovery.restore(identity, noDeveloperToken::validate))
        assertTrue(file.exists())
    }

    @Test
    fun logoutOrNewLoginDuringValidationCannotBeUndoneByItsLateSuccess() {
        for (reason in listOf(6, 7, 8)) {
            val file = temporary.newFolder().resolve("session.enc")
            minted(file)
            val recovery = AppleSessionRecovery(store(file))
            assertFalse(recovery.restore(identity) {
                recovery.clear(reason)
                AppleSessionValidation.Valid
            })
            assertFalse(file.exists())
            assertNull(recovery.current(identity))
            assertEquals(reason, recovery.diagnostics.reason)
        }
        val file = temporary.newFolder().resolve("session.enc")
        minted(file)
        val recovery = AppleSessionRecovery(store(file)) { 3_000L }
        assertFalse(recovery.restore(identity) {
            recovery.clear(7)
            recovery.minted(identity, "replacement-media-token")
            AppleSessionValidation.Valid
        })
        assertEquals("replacement-media-token", store(file).load()!!.musicUserToken)
        assertEquals(3_000L, recovery.current(identity)!!.mintedAtMs)
    }

    @Test
    fun damagedCiphertextAndWrongKeystoreKeyFailClosedWithoutCredentialDiagnostics() {
        val file = temporary.newFolder().resolve("session.enc")
        minted(file)
        val original = file.readText()
        file.writeText(original.dropLast(8) + "AAAAAAAA")
        val recovery = AppleSessionRecovery(store(file))
        assertFalse(recovery.restore(identity) { error("Damaged token sent") })
        assertFalse(file.exists())
        assertEquals(AppleSessionDiagnostics(3, 3, 4), recovery.diagnostics)
        minted(file)
        val wrong = AppleAccountSessionStore({ file.readText() }, { value ->
            if (value == null) { file.delete(); Unit } else file.writeText(value)
        }, KeystoreAccountCipher { SecretKeySpec(ByteArray(32) { 7 }, "AES") })
        try {
            wrong.load()
            error("Wrong key accepted")
        } catch (expected: java.io.IOException) {
            assertEquals("apple_session_storage_unreadable", expected.message)
            assertNull(expected.cause)
        }
        val cipher = KeystoreAccountCipher { key }
        val encoded = cipher.encrypt("qq", "fixture-provider-credential")
        assertEquals("fixture-provider-credential", cipher.decrypt("qq", encoded))
        assertNotEquals(encoded, cipher.encrypt("qq", "fixture-provider-credential"))
        try {
            cipher.decrypt("netease", encoded)
            error("Wrong provider accepted")
        } catch (_: javax.crypto.AEADBadTagException) { }
    }

    @Test
    fun mintWithoutMediaTokenCannotCreateAPersistedSignedInSession() {
        val file = temporary.newFolder().resolve("session.enc")
        val recovery = AppleSessionRecovery(store(file))
        try {
            recovery.minted(identity, "")
            error("Empty media token accepted")
        } catch (expected: IllegalStateException) {
            assertEquals("apple_auth_account_missing", expected.message)
        }
        assertNull(recovery.current(identity))
        assertFalse(file.exists())
    }
}
