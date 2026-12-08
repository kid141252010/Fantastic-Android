package io.github.kid141252010.fantastic.apple.runtime

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.provider.Settings
import io.github.kid141252010.fantastic.BuildConfig
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One native/account writer. Challenge answers and cancellation never queue behind login. */
class AppleRuntimeService : Service() {
    private companion object {
        val nativeActor = Executors.newSingleThreadExecutor()
    }
    // A rebind can create a new Service before the previous asynchronous close has drained.
    // Sharing the process actor orders old close before new initialize, not just jobs per instance.
    private val actor = nativeActor
    private val notifications = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val generation = AtomicLong(1)
    private val epoch = AtomicLong(System.nanoTime())
    private val authenticating = AtomicLong(0)
    private val activeOperationGeneration = AtomicLong(0)
    private val destroyed = AtomicBoolean(false)
    @Volatile private var loaded = false
    @Volatile private var initialized = false // native mutations still actor only
    private var nativeState = JSONObject() // actor only; never emitted to UI
    private var state = AppleRuntimeSnapshot.starting
    private val sessionRecovery by lazy { AppleSessionRecovery(AppleAccountSessionStore(this)) }
    private val sessionValidator by lazy { AppleSessionValidator(this) }
    private var challenge: AppleRuntimeChallenge? = null
    private var activeLoginRequest: String? = null
    private var loggingOut = false
    private val cancelledLoginRequests = mutableSetOf<String>()
    private val leases = mutableMapOf<String, String>()
    private val callbacks = object : RemoteCallbackList<IAppleRuntimeCallback>() {
        override fun onCallbackDied(callback: IAppleRuntimeCallback?) {
            synchronized(lock) {
                if (registeredCallbackCount == 0) invalidateLogin()
            }
        }
    }

    private val events = object : AppleNativeEvents {
        override fun onChallenge(id: Long, kind: Int, title: String, message: String, labels: Array<String>,
            keyboards: IntArray, secure: BooleanArray, values: Array<String>, choices: Array<String>, actions: Array<String>) {
            synchronized(lock) {
                val g = activeOperationGeneration.get()
                if (g == 0L || g != generation.get() || destroyed.get()) return
                val next = AppleRuntimeChallenge.fromWire(id, kind, title, message, labels, keyboards,
                    secure, values, choices, actions, epoch.get(), g)
                challenge = next
                publish(state.copy(login = if (authenticating.get() == g) AppleLoginState.Challenge
                    else state.login, loginGeneration = g))
                notifications.execute {
                    if (g != generation.get() || destroyed.get()) return@execute
                    broadcast { callback -> sendChallenge(callback, next) }
                    // There is nobody who can explicitly approve this prompt. Fail closed.
                    if (callbacks.registeredCallbackCount == 0) synchronized(lock) {
                        if (g == generation.get()) cancelAndRefresh()
                    }
                }
            }
        }

        override fun onLoginStage(stage: String, value: Int) {
            if (!BuildConfig.DEBUG || !isAppleLoginStage(stage, value)) return
            synchronized(lock) {
                val g = activeOperationGeneration.get()
                if (g == 0L || g != generation.get() || authenticating.get() != g || destroyed.get()) return
                val e = epoch.get()
                val requestId = activeLoginRequest ?: return
                notifications.execute {
                    if (g != generation.get() || destroyed.get()) return@execute
                    broadcast { callback ->
                        try { callback.onLoginStage(stage, value, e, g, requestId) }
                        catch (_: RemoteException) { callbacks.unregister(callback) }
                    }
                }
            }
        }
    }

    private val binder = object : IAppleRuntimeService.Stub() {
        override fun registerCallback(callback: IAppleRuntimeCallback?) {
            checkCaller()
            requireNotNull(callback)
            synchronized(lock) { callbacks.register(callback) }
            notifications.execute {
                send(callback, current())
                synchronized(lock) { challenge }?.let { sendChallenge(callback, it) }
            }
        }

        override fun unregisterCallback(callback: IAppleRuntimeCallback?) {
            checkCaller()
            if (callback != null) callbacks.unregister(callback)
        }

        override fun probe() {
            checkCaller()
            actor.execute {
                try {
                    if (!initialized) publish(current().copy(availability = AppleRuntimeAvailability.Starting))
                    val wasInitialized = initialized
                    initialize()
                    if (wasInitialized && sessionRecovery.diagnostics.validation == 4 &&
                        authenticating.get() == 0L && !loggingOut)
                        restoreSession(AppleRuntimeNative.accountSnapshot(), generation.get())
                    if (activeOperationGeneration.get() == 0L && authenticating.get() == 0L && !loggingOut)
                        publishNative(AppleRuntimeNative.accountSnapshot(), generation.get())
                }
                catch (_: UnsupportedPageSize) { /* initialize already published the precise unsupported state. */ }
                catch (_: UnsupportedAbi) { /* initialize already reported the unsupported architecture. */ }
                catch (_: LinkageError) { fail("native_dependency_missing") }
                catch (_: Exception) { synchronized(lock) {
                    if (!destroyed.get() && authenticating.get() == 0L && !loggingOut) fail("native_initialize_failed")
                } }
            }
        }

        override fun login(username: String?, password: String?, requestId: String?): String {
            checkCaller()
            require(!username.isNullOrBlank() && !password.isNullOrEmpty())
            require(!requestId.isNullOrBlank())
            val g = synchronized(lock) {
                check(!cancelledLoginRequests.remove(requestId)) { "apple_login_cancelled" }
                check(authenticating.get() == 0L && !loggingOut) { "apple_login_in_progress" }
                sessionRecovery.clear(7)
                activeLoginRequest = requestId
                val next = generation.incrementAndGet().also { authenticating.set(it) }
                leases.clear()
                challenge = null
                publish(state.copy(login = AppleLoginState.Authenticating, accountKey = null,
                    displayName = null, storefront = null, mediaCapabilityMask = 0,
                    entitlement = AppleEntitlementState.Unknown, loginGeneration = next, diagnostic = null))
                next
            }
            return try {
                blocking {
                    initialize()
                    checkGeneration(g)
                    // An explicit new login owns the account switch, including any stale native account.
                    if (nativeState.optBoolean("signedIn")) nativeCall(g) { AppleRuntimeNative.logout() }
                    publishNative(nativeCall(g) { AppleRuntimeNative.login(username, password) }, g, requireSignedIn = true)
                    checkGeneration(g)
                    current().publicJson()
                }
            } catch (failure: Exception) {
                val diagnostic = loginFailureDiagnostic(failure)
                synchronized(lock) { if (generation.get() == g) fail(diagnostic, AppleLoginState.Failed) }
                throw IllegalStateException(diagnostic)
            } finally {
                synchronized(lock) {
                    authenticating.compareAndSet(g, 0)
                    if (challenge?.loginGeneration == g) challenge = null
                    if (activeLoginRequest == requestId) activeLoginRequest = null
                    cancelledLoginRequests.remove(requestId)
                }
            }
        }

        override fun answerChallenge(id: Long, selectedButton: Int, values: Array<out String>?, dismissed: Boolean,
            expectedEpoch: Long, expectedGeneration: Long): Boolean {
            checkCaller()
            requireNotNull(values)
            synchronized(lock) {
                val pending = challenge ?: return false
                if (!loaded || pending.id != id || pending.runtimeEpoch != expectedEpoch ||
                    pending.loginGeneration != expectedGeneration || epoch.get() != expectedEpoch ||
                    generation.get() != expectedGeneration || !pending.accepts(selectedButton, values.asList(), dismissed)) return false
                val answered = AppleRuntimeNative.answerChallenge(id, selectedButton, values, dismissed)
                if (answered && challenge === pending) {
                    challenge = null
                    if (authenticating.get() == pending.loginGeneration && state.login == AppleLoginState.Challenge)
                        publish(state.copy(login = AppleLoginState.Authenticating))
                }
                return answered
            }
        }

        override fun invalidateSession(expectedEpoch: Long, expectedGeneration: Long) {
            checkCaller()
            synchronized(lock) {
                if (epoch.get() == expectedEpoch && generation.get() == expectedGeneration) {
                    sessionRecovery.clear(8)
                    cancelAndRefresh()
                }
            }
        }

        override fun cancelLoginRequest(requestId: String?) {
            checkCaller()
            require(!requestId.isNullOrBlank())
            synchronized(lock) {
                if (activeLoginRequest == requestId) cancelAndRefresh()
                else cancelledLoginRequests.add(requestId)
            }
        }

        override fun logout() {
            checkCaller()
            val g = synchronized(lock) {
                check(!loggingOut) { "apple_login_in_progress" }
                sessionRecovery.clear(6)
                loggingOut = true
                val next = invalidateLogin()
                epoch.incrementAndGet()
                publish(AppleRuntimeSnapshot.starting.copy(availability = state.availability,
                    login = AppleLoginState.Invalidating, runtimeEpoch = epoch.get(), loginGeneration = next))
                next
            }
            try {
                blocking {
                    initialize()
                    publishNative(AppleRuntimeNative.logout(), g)
                }
            } catch (failure: Exception) {
                synchronized(lock) { if (generation.get() == g) fail("native_logout_failed") }
                throw failure
            } finally {
                synchronized(lock) { loggingOut = false }
            }
        }

        override fun getRuntimeState(): Int { checkCaller(); return current().availability.wire }

        override fun sessionDiagnostics(): IntArray { checkCaller(); return sessionRecovery.diagnostics.wire() }

        override fun rejectAccountToken(expectedEpoch: Long, expectedGeneration: Long, accountKey: String?, status: Int): String {
            checkCaller()
            require(status == 401 || status == 403)
            return synchronized(lock) {
                val snapshot = state
                if (snapshot.runtimeEpoch == expectedEpoch && snapshot.loginGeneration == expectedGeneration &&
                    !accountKey.isNullOrBlank() && snapshot.accountKey == accountKey) {
                    sessionRecovery.clear(status)
                    val next = invalidateLogin()
                    publish(AppleRuntimeSnapshot.starting.copy(availability = snapshot.availability,
                        runtimeEpoch = epoch.get(), loginGeneration = next, diagnostic = "apple_auth_account_missing"))
                }
                state.publicJson()
            }
        }

        override fun openLease(consumer: String?): String {
            checkCaller()
            require(!consumer.isNullOrBlank())
            return UUID.randomUUID().toString().also { synchronized(lock) { leases[it] = consumer } }
        }

        override fun closeLease(leaseId: String?) {
            checkCaller()
            synchronized(lock) { leases.remove(leaseId) }
        }

        override fun accountTransport(expectedEpoch: Long, expectedGeneration: Long, accountKey: String?): String {
            checkCaller()
            return blocking {
                requireSession(expectedEpoch, expectedGeneration, accountKey)
                publishNative(AppleRuntimeNative.accountSnapshot(), expectedGeneration)
                requireSession(expectedEpoch, expectedGeneration, accountKey)
                JSONObject().apply {
                    put("accountId", current().accountKey)
                    put("storefront", nativeState.getString("storefront"))
                    val identity = nativeIdentity(nativeState) ?: error("missing_account_identity")
                    put("musicUserToken", sessionRecovery.current(identity)?.musicUserToken
                        ?: error("apple_auth_account_missing"))
                    put("musicTokenStage", 1)
                }.toString()
            }
        }

        override fun manifest(adamId: String?, download: Boolean, expectedEpoch: Long,
            expectedGeneration: Long, accountKey: String?): String {
            checkCaller()
            require(!adamId.isNullOrBlank())
            return blocking {
                requireSession(expectedEpoch, expectedGeneration, accountKey)
                val result = nativeCall(expectedGeneration) { AppleRuntimeNative.manifest(adamId, download) }
                requireSession(expectedEpoch, expectedGeneration, accountKey)
                val uri = android.net.Uri.parse(result)
                val host = uri.host.orEmpty().lowercase(Locale.ROOT)
                check(uri.scheme == "https" && uri.userInfo == null &&
                    (host == "apple.com" || host.endsWith(".apple.com") ||
                        host == "mzstatic.com" || host.endsWith(".mzstatic.com"))) { "invalid_manifest_url" }
                result
            }
        }

        override fun allocateSharedMemory(byteCount: Int): ParcelFileDescriptor {
            checkCaller()
            require(byteCount > 0)
            return blocking {
                check(!destroyed.get() && current().availability == AppleRuntimeAvailability.Ready)
                ParcelFileDescriptor.adoptFd(AppleRuntimeNative.allocateSharedMemory(byteCount))
            }
        }

        override fun decrypt(memory: ParcelFileDescriptor?, byteCount: Int, offsets: IntArray?, sizes: IntArray?,
            adamIds: Array<out String>?, keyUris: Array<out String>?, expectedEpoch: Long,
            expectedGeneration: Long, accountKey: String?) {
            checkCaller()
            requireNotNull(memory)
            memory.use {
                require(byteCount > 0 && offsets != null && sizes != null && adamIds != null && keyUris != null)
                require(offsets.isNotEmpty() && offsets.size == sizes.size && offsets.size == adamIds.size && offsets.size == keyUris.size)
                var previousEnd = 0L
                offsets.indices.forEach { i ->
                    val end = offsets[i].toLong() + sizes[i].toLong()
                    require(offsets[i] >= previousEnd && sizes[i] >= 0 && end <= byteCount)
                    require(adamIds[i].isNotBlank() && keyUris[i].isNotBlank())
                    previousEnd = end
                }
                blocking {
                    requireSession(expectedEpoch, expectedGeneration, accountKey)
                    nativeCall(expectedGeneration) {
                        @Suppress("UNCHECKED_CAST")
                        AppleRuntimeNative.decrypt(memory.fd, byteCount, offsets, sizes,
                            adamIds as Array<String>, keyUris as Array<String>)
                    }
                    requireSession(expectedEpoch, expectedGeneration, accountKey)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
    }
    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        destroyed.set(true)
        invalidateLogin()
        // Never join a blocking native job on Android's main thread; close runs after it drains.
        actor.execute {
            try { if (loaded) AppleRuntimeNative.closeSession() }
            finally {
                initialized = false
                loaded = false
                nativeState = JSONObject()
                notifications.execute { callbacks.kill() }
                notifications.shutdown()
            }
        }
        super.onDestroy()
    }

    private class UnsupportedPageSize : IllegalStateException("native_4k_page_size_required")
    private class UnsupportedAbi : IllegalStateException("native_arm64_required")

    private fun initialize() {
        check(!destroyed.get()) { "runtime_destroyed" }
        if (initialized) return
        val g = generation.get()
        publish(AppleRuntimeSnapshot.starting.copy(runtimeEpoch = epoch.get(), loginGeneration = g))
        if (Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a" || !Process.is64Bit()) {
            publish(AppleRuntimeSnapshot.starting.copy(
                availability = AppleRuntimeAvailability.Unsupported,
                runtimeEpoch = epoch.get(), loginGeneration = g, diagnostic = "native_arm64_required",
            ))
            throw UnsupportedAbi()
        }
        if (android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) != 4096L) {
            publish(AppleRuntimeSnapshot.starting.copy(
                availability = AppleRuntimeAvailability.Unsupported,
                runtimeEpoch = epoch.get(), loginGeneration = g,
                diagnostic = "native_4k_page_size_required",
            ))
            throw UnsupportedPageSize()
        }
        if (!loaded) { AppleRuntimeNative.load(); loaded = true }
        // A system-scoped identity must never reuse the previous UUID-bound account/FairPlay files.
        // Keep the legacy directory intact; the new profile starts with a fresh native sign-in.
        val root = File(noBackupFilesDir, "apple-runtime/ssaid-v1")
        check(root.isDirectory || root.mkdirs())
        val account = File(root, "account")
        check(account.isDirectory || account.mkdirs())
        val cache = File(account, "cache")
        check(cache.isDirectory || cache.mkdirs())
        val resources = File(root, "resources")
        check(resources.isDirectory || resources.mkdirs())
        val certificates = AtomicFile(File(resources, "Certificates.pem"))
        assets.open("apple-runtime/Certificates.pem").use { source ->
            val output = certificates.startWrite()
            try {
                source.copyTo(output)
                certificates.finishWrite(output)
            } catch (failure: Throwable) {
                certificates.failWrite(output)
                throw failure
            }
        }
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        check(!deviceId.isNullOrBlank()) { "apple_device_identifier_unavailable" }
        val model = if (Build.MODEL.startsWith(Build.MANUFACTURER)) Build.MODEL else Build.MANUFACTURER + Build.MODEL
        val deviceModel = model.filter { Character.isLetterOrDigit(it) }
        val locale = this.resources.configuration.locales[0] ?: Locale.getDefault()
        var language = locale.toLanguageTag()
        if ('_' in language) {
            language = language.replace('_', '-').let {
                when (it.lowercase(Locale.ROOT)) {
                    "zh-cn" -> "zh-Hans"
                    "zh-tw", "zh-hk" -> "zh-Hant"
                    else -> it
                }
            }
        }
        val profile = assets.open("apple-runtime/client.json").bufferedReader().use { JSONObject(it.readText()) }
        val result = nativeCall(g) {
            AppleRuntimeNative.initialize(account.absolutePath, resources.absolutePath, deviceId, arrayOf(
                Build.VERSION.RELEASE, deviceModel, Build.DISPLAY, locale.toLanguageTag(), language,
                profile.getString("versionIdentifier"), profile.getString("buildVersion"),
            ), events)
        }
        initialized = true
        // Keep the native identity even when a concurrent new login cancels HTTP restoration.
        nativeState = JSONObject(result)
        if (authenticating.get() == 0L && !loggingOut) restoreSession(result, g)
    }

    private fun nativeIdentity(native: JSONObject): AppleAccountIdentity? {
        if (!native.optBoolean("signedIn")) return null
        val account = native.optString("accountId").takeIf { it.isNotBlank() && it != "null" } ?: return null
        val storefront = native.optString("storefront").takeIf { it.isNotBlank() && it != "null" } ?: return null
        return AppleAccountIdentity(account, storefront)
    }

    private fun restoreSession(json: String, expectedGeneration: Long) {
        val next = synchronized(lock) {
            if (authenticating.get() != 0L || loggingOut) return
            checkGeneration(expectedGeneration)
            generation.incrementAndGet().also {
                publish(AppleRuntimeSnapshot.starting.copy(runtimeEpoch = epoch.get(), loginGeneration = it))
            }
        }
        sessionRecovery.restore(nativeIdentity(JSONObject(json))) { session ->
            checkGeneration(next)
            sessionValidator.validate(session).also { checkGeneration(next) }
        }
        checkGeneration(next)
        publishNative(json, next)
    }

    private fun publishNative(json: String, expectedGeneration: Long, requireSignedIn: Boolean = false) {
        checkGeneration(expectedGeneration)
        val native = JSONObject(json)
        val nativeSignedIn = native.getBoolean("signedIn")
        check(!requireSignedIn || nativeSignedIn) { "apple_auth_account_missing" }
        val identity = nativeIdentity(native)
        check(!nativeSignedIn || identity != null) { "missing_account_identity" }
        synchronized(lock) {
            checkGeneration(expectedGeneration)
            val previousIdentity = nativeIdentity(nativeState)
            if (previousIdentity != null && previousIdentity != identity && sessionRecovery.current(previousIdentity) != null)
                sessionRecovery.clear(8)
            if (requireSignedIn) sessionRecovery.minted(requireNotNull(identity), native.optString("musicUserToken"))
            val signedIn = identity != null && sessionRecovery.current(identity) != null
            val deferred = nativeSignedIn && !signedIn && sessionRecovery.diagnostics.validation == 4
            nativeState = native
            publish(AppleRuntimeSnapshot(
                availability = AppleRuntimeAvailability.Ready,
                login = if (signedIn) AppleLoginState.SignedIn else if (deferred) AppleLoginState.Failed else AppleLoginState.SignedOut,
                entitlement = if (!signedIn) AppleEntitlementState.Unknown else when (native.optString("entitlement")) {
                    "active" -> AppleEntitlementState.Active
                    "inactive" -> AppleEntitlementState.Inactive
                    else -> AppleEntitlementState.Unknown
                },
                mediaCapabilityMask = if (signedIn) native.optInt("mediaCapabilityMask", 0) else 0,
                accountKey = identity?.accountKey?.takeIf { signedIn },
                displayName = native.optString("displayName").takeIf { signedIn && it.isNotBlank() && it != "null" },
                storefront = native.optString("storefront").takeIf { signedIn && it.isNotBlank() && it != "null" },
                runtimeEpoch = epoch.get(), loginGeneration = expectedGeneration,
                diagnostic = when {
                    deferred -> "apple_session_validation_deferred"
                    !signedIn && (nativeSignedIn || when (sessionRecovery.diagnostics.reason) {
                        2, 3, 4, 8, 401, 403 -> true
                        else -> false
                    }) -> "apple_auth_account_missing"
                    else -> safeRuntimeDiagnostic(native.optString("diagnostic", "native_runtime_ready"))
                },
            ))
        }
    }

    private fun invalidateLogin(): Long = synchronized(lock) {
        if (authenticating.get() != 0L) sessionRecovery.clear(8)
        val g = generation.incrementAndGet()
        challenge = null
        leases.clear()
        if (loaded) AppleRuntimeNative.cancel()
        publish(AppleRuntimeSnapshot.starting.copy(availability = state.availability,
            login = AppleLoginState.Invalidating, runtimeEpoch = epoch.get(),
            loginGeneration = g, diagnostic = "session_invalidated"))
        g
    }

    private fun checkCaller() {
        check(Binder.getCallingUid() == Process.myUid()) { "runtime_uid_mismatch" }
        check(!destroyed.get()) { "runtime_destroyed" }
    }

    private fun checkGeneration(expected: Long) {
        check(!destroyed.get() && generation.get() == expected) { "runtime_session_changed" }
    }

    private fun requireSession(expectedEpoch: Long, expectedGeneration: Long, accountKey: String?) {
        checkGeneration(expectedGeneration)
        val snapshot = current()
        check(initialized && snapshot.availability == AppleRuntimeAvailability.Ready &&
            snapshot.login == AppleLoginState.SignedIn && snapshot.runtimeEpoch == expectedEpoch &&
            !accountKey.isNullOrBlank() && snapshot.accountKey == accountKey) { "runtime_session_changed" }
    }

    private fun <T> nativeCall(expectedGeneration: Long, operation: () -> T): T {
        activeOperationGeneration.set(expectedGeneration)
        try { return operation() }
        finally {
            activeOperationGeneration.compareAndSet(expectedGeneration, 0)
            val finished = synchronized(lock) {
                challenge?.takeIf { it.loginGeneration == expectedGeneration }.also {
                    if (it != null) challenge = null
                }
            }
            if (finished != null) notifications.execute { broadcast { callback ->
                try { callback.onChallengeClosed(finished.id, finished.runtimeEpoch, finished.loginGeneration) }
                catch (_: RemoteException) { callbacks.unregister(callback) }
            } }
        }
    }

    private fun cancelAndRefresh() {
        val g = invalidateLogin()
        actor.execute {
            if (initialized && generation.get() == g && !destroyed.get()) {
                try { publishNative(AppleRuntimeNative.accountSnapshot(), g) }
                catch (_: Exception) { synchronized(lock) { if (generation.get() == g) fail("native_snapshot_failed") } }
            }
        }
    }

    private fun <T> blocking(job: () -> T): T {
        val task = actor.submit(Callable { job() })
        var interrupted = false
        try {
            while (true) {
                try { return task.get() }
                catch (_: InterruptedException) { interrupted = true }
                catch (error: ExecutionException) { throw error.cause ?: error }
            }
        } finally {
            // The Binder-owned FD must outlive even an interrupted RPC until native work drains.
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun current(): AppleRuntimeSnapshot = synchronized(lock) { state }

    /** Map only known local native errors to stable, non-sensitive diagnostics. */
    private fun loginFailureDiagnostic(failure: Throwable): String {
        var cause: Throwable? = failure
        repeat(8) {
            val message = cause?.message
            when (message) {
                "apple_login_cancelled" -> return "apple_login_cancelled"
                "apple_login_in_progress" -> return "apple_login_in_progress"
                "runtime_session_changed" -> return "apple_login_superseded"
                "runtime_destroyed" -> return "apple_login_service_unavailable"
                "Native Apple authentication did not succeed" -> return "apple_auth_rejected"
                "Native authentication flow allocation failed" -> return "apple_auth_flow_unavailable"
                "Native Apple login cancelled", "Native Apple authentication challenge was cancelled" -> return "apple_login_cancelled"
                "Invalid native verification code" -> return "apple_verification_invalid"
                "Native Apple authentication returned no active account", "Native authentication returned no active account" -> return "apple_auth_account_missing"
            }
            if (message != null && isAppleLoginDiagnostic(message)) return message
            cause = cause?.cause
        }
        return "apple_login_failed"
    }

    private fun fail(code: String, login: AppleLoginState = AppleLoginState.Failed) {
        publish(AppleRuntimeSnapshot.starting.copy(
            availability = if (initialized) AppleRuntimeAvailability.Ready else AppleRuntimeAvailability.Failed,
            login = login, runtimeEpoch = epoch.get(), loginGeneration = generation.get(), diagnostic = code))
    }

    private fun publish(next: AppleRuntimeSnapshot) {
        synchronized(lock) {
            if (next.loginGeneration != generation.get()) return
            state = next
        }
        if (!notifications.isShutdown) notifications.execute { broadcast { send(it, next) } }
    }

    private fun broadcast(action: (IAppleRuntimeCallback) -> Unit) {
        val count = callbacks.beginBroadcast()
        try { repeat(count) { action(callbacks.getBroadcastItem(it)) } }
        finally { callbacks.finishBroadcast() }
    }

    private fun send(callback: IAppleRuntimeCallback, value: AppleRuntimeSnapshot) {
        try {
            callback.onRuntimeState(value.availability.wire, value.login.wire, value.entitlement.wire,
                value.mediaCapabilityMask, value.accountKey, value.displayName, value.storefront,
                value.runtimeEpoch, value.loginGeneration, value.diagnostic)
        } catch (_: RemoteException) { callbacks.unregister(callback) }
    }

    private fun sendChallenge(callback: IAppleRuntimeCallback, value: AppleRuntimeChallenge) {
        if (value.loginGeneration != generation.get()) return
        try { callback.onChallenge(value.id, value.kind.wire, value.title, value.message,
            value.fields.map { it.label }.toTypedArray(), value.fields.map { it.keyboardType }.toIntArray(),
            BooleanArray(value.fields.size) { value.fields[it].secure }, value.fields.map { it.initialValue }.toTypedArray(),
            value.buttons.map { it.title }.toTypedArray(), value.buttons.map { it.action }.toTypedArray(),
            value.runtimeEpoch, value.loginGeneration) }
        catch (_: RemoteException) { callbacks.unregister(callback) }
    }
}
