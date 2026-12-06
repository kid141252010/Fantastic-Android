package io.github.kid141252010.fantastic.apple.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.AppleOrigin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val SAFE_APPLE_LOGIN_DIAGNOSTICS = setOf(
    "apple_auth_rejected", "apple_auth_flow_unavailable", "apple_login_cancelled",
    "apple_verification_invalid", "apple_auth_account_missing", "apple_login_failed",
)
private val APPLE_AUTH_REJECTION_CODE = Regex("apple_auth_rejected_(?:-?\\d+|response_-?\\d+)")

private fun isSafeAppleLoginDiagnostic(value: String): Boolean =
    value in SAFE_APPLE_LOGIN_DIAGNOSTICS || APPLE_AUTH_REJECTION_CODE.matches(value)


internal class AppleRuntimeClient(context: Context, private val origin: StateFlow<AppleOrigin>) : AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val revision = AtomicLong(0)
    private val consumers = linkedSetOf<String>()
    private val _state = MutableStateFlow(AppleRuntimeSnapshot.starting)
    val state: StateFlow<AppleRuntimeSnapshot> = _state.asStateFlow()
    private val _challenge = MutableStateFlow<AppleRuntimeChallenge?>(null)
    val challenge: StateFlow<AppleRuntimeChallenge?> = _challenge.asStateFlow()
    private val _loginTrace = MutableStateFlow<List<AppleLoginTraceEvent>>(emptyList())
    val loginTrace: StateFlow<List<AppleLoginTraceEvent>> = _loginTrace.asStateFlow()
    private var connection: RuntimeConnection? = null
    private var closed = false

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            origin.drop(1).collect { invalidate() }
        }
    }

    private inner class Link(val owner: RuntimeConnection, val api: IAppleRuntimeService, val binder: IBinder) {
        val leases = mutableMapOf<String, String>()
        val mutex = Mutex()
        val death = IBinder.DeathRecipient { disconnected(owner, "service_died") }
    }

    private inner class RuntimeConnection : ServiceConnection {
        val ready = CompletableDeferred<Link>()
        var bound = false // main thread
        var link: Link? = null
        val callback = object : IAppleRuntimeCallback.Stub() {
            override fun onRuntimeState(availability: Int, login: Int, entitlement: Int,
                mediaCapabilityMask: Int, accountKey: String?, displayName: String?, storefront: String?,
                runtimeEpoch: Long, loginGeneration: Long, diagnostic: String?) {
                accept(this@RuntimeConnection, AppleRuntimeSnapshot.fromWire(availability, login,
                    entitlement, mediaCapabilityMask, accountKey, displayName, storefront,
                    runtimeEpoch, loginGeneration, diagnostic?.let(::safeRuntimeDiagnostic)))
            }

            override fun onChallenge(id: Long, kind: String?, title: String?, message: String?,
                choices: Array<out String>?, epoch: Long, generation: Long) {
                synchronized(lock) {
                    if (connection !== this@RuntimeConnection || closed) return
                    val current = _state.value
                    if (current.runtimeEpoch != epoch || current.loginGeneration != generation) return
                    if ("settings" !in consumers) {
                        scope.launch { runCatching { link?.api?.cancelLogin() } }
                        return
                    }
                    _challenge.value = AppleRuntimeChallenge(id, kind.orEmpty(), title.orEmpty(),
                        message.orEmpty(), choices?.toList().orEmpty(), epoch, generation)
                }
            }

            override fun onChallengeClosed(id: Long, epoch: Long, generation: Long) {
                synchronized(lock) {
                    if (connection !== this@RuntimeConnection) return
                    val pending = _challenge.value
                    if (pending?.id == id && pending.runtimeEpoch == epoch &&
                        pending.loginGeneration == generation) _challenge.value = null
                }
            }

            override fun onLoginStage(stage: String?, value: Int, epoch: Long, generation: Long) {
                if (!BuildConfig.DEBUG || !isAppleLoginStage(stage, value)) return
                synchronized(lock) {
                    if (closed || connection !== this@RuntimeConnection) return
                    val current = _state.value
                    if (current.runtimeEpoch != epoch || current.loginGeneration != generation) return
                    val previous = _loginTrace.value
                    _loginTrace.value = buildList {
                        for (i in maxOf(0, previous.size - 31) until previous.size) add(previous[i])
                        add(AppleLoginTraceEvent(stage!!, value))
                    }
                }
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!isCurrent(this)) return
            scope.launch {
                val value = Link(this@RuntimeConnection, IAppleRuntimeService.Stub.asInterface(binder), binder)
                try {
                    binder.linkToDeath(value.death, 0)
                    link = value
                    value.api.registerCallback(callback)
                    value.api.probe()
                    if (!isCurrent(this@RuntimeConnection)) {
                        dispose(this@RuntimeConnection)
                        return@launch
                    }
                    ready.complete(value)
                    val names = synchronized(lock) { consumers.toList() }
                    names.forEach { openLease(value, it) }
                } catch (_: Exception) { disconnected(this@RuntimeConnection, "service_register_failed") }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) { disconnected(this, "service_disconnected") }
        override fun onBindingDied(name: ComponentName) { disconnected(this, "service_binding_died") }
        override fun onNullBinding(name: ComponentName) { disconnected(this, "service_null_binding") }
    }

    private fun accept(owner: RuntimeConnection, next: AppleRuntimeSnapshot) {
        synchronized(lock) {
            if (closed || connection !== owner) return
            val previous = _state.value
            if (previous.runtimeEpoch == next.runtimeEpoch && next.loginGeneration < previous.loginGeneration) return
            _state.value = next
            if (next.login != AppleLoginState.Challenge || _challenge.value?.let {
                    it.runtimeEpoch != next.runtimeEpoch || it.loginGeneration != next.loginGeneration
                } == true) _challenge.value = null
        }
    }

    private fun isCurrent(value: RuntimeConnection): Boolean = synchronized(lock) { !closed && connection === value }

    private suspend fun connected(): Link {
        val owner = synchronized(lock) {
            check(!closed) { "runtime_closed" }
            check(consumers.isNotEmpty()) { "runtime_has_no_consumers" }
            connection ?: RuntimeConnection().also {
                connection = it
                _state.value = AppleRuntimeSnapshot.starting
            }
        }
        withContext(Dispatchers.Main.immediate) {
            if (isCurrent(owner) && !owner.bound) {
                owner.bound = try {
                    appContext.bindService(Intent(appContext, AppleRuntimeService::class.java), owner, Context.BIND_AUTO_CREATE)
                } catch (_: SecurityException) { false }
                if (!owner.bound) disconnected(owner, "service_bind_failed")
            }
        }
        return withTimeout(30_000L) { owner.ready.await() }
    }

    fun retainLease(consumer: String) {
        require(consumer.isNotBlank())
        val added = synchronized(lock) { check(!closed); consumers.add(consumer) }
        if (added) scope.launch {
            try { openLease(connected(), consumer) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { operationFailed("service_bind_failed") }
        }
    }

    fun releaseLease(consumer: String) {
        val owner = synchronized(lock) { consumers.remove(consumer); connection }
        scope.launch {
            owner?.link?.let { link -> link.mutex.withLock {
                link.leases.remove(consumer)?.let { runCatching { link.api.closeLease(it) } }
            } }
            unbindIfUnused()
        }
    }

    private suspend fun openLease(link: Link, consumer: String) = link.mutex.withLock {
        if (!isCurrent(link.owner) || synchronized(lock) { consumer !in consumers } || consumer in link.leases) return@withLock
        val lease = link.api.openLease(consumer)
        check(!lease.isNullOrBlank()) { "lease_refused" }
        if (isCurrent(link.owner) && synchronized(lock) { consumer in consumers }) link.leases[consumer] = lease
        else link.api.closeLease(lease)
    }

    private suspend fun <T> withRemote(requireReady: Boolean = true, block: suspend (Link) -> T): T = withContext(Dispatchers.IO) {
        val consumer = "rpc:${UUID.randomUUID()}"
        synchronized(lock) { check(!closed); consumers.add(consumer) }
        try {
            val link = connected()
            openLease(link, consumer)
            if (requireReady) {
                val ready = withTimeout(30_000L) { state.first {
                    !isCurrent(link.owner) || it.availability != AppleRuntimeAvailability.Starting
                } }
                check(isCurrent(link.owner) && ready.availability == AppleRuntimeAvailability.Ready) { "native_runtime_unavailable" }
            }
            block(link)
        } finally {
            releaseLease(consumer)
        }
    }

    fun probe() { scope.launch {
        try { withRemote(requireReady = false) { it.api.probe() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { operationFailed("native_initialize_failed") }
    } }

    suspend fun login(username: String, password: String) = withRemote { link ->
        require(username.isNotBlank() && password.isNotEmpty())
        synchronized(lock) { _loginTrace.value = emptyList() }
        val r = revision.incrementAndGet()
        val requestId = UUID.randomUUID().toString()
        suspendCancellableCoroutine<Unit> { continuation ->
            val consumer = "login:${UUID.randomUUID()}"
            synchronized(lock) { consumers.add(consumer) }
            scope.launch {
                try {
                    if (!continuation.isActive) return@launch
                    val result = link.api.login(username, password, requestId)
                    check(revision.get() == r && isCurrent(link.owner)) { "runtime_session_changed" }
                    accept(link.owner, publicRuntimeSnapshot(result))
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (error: Exception) {
                    val diagnostic = generateSequence(error as Throwable?) { it.cause }
                        .take(6)
                        .mapNotNull { cause -> cause.message?.substringAfterLast(": ")?.takeIf(::isSafeAppleLoginDiagnostic) }
                        .firstOrNull()
                        ?: state.value.diagnostic?.takeIf(::isSafeAppleLoginDiagnostic)
                        ?: "apple_login_failed"
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(diagnostic))
                } finally { releaseLease(consumer) }
            }
            continuation.invokeOnCancellation {
                scope.launch { runCatching { link.api.cancelLoginRequest(requestId) } }
            }
        }
    }

    suspend fun answerChallenge(pending: AppleRuntimeChallenge, response: String): Boolean = withRemote { link ->
        val owned = synchronized(lock) {
            !closed && connection === link.owner && _challenge.value == pending &&
                _state.value.runtimeEpoch == pending.runtimeEpoch &&
                _state.value.loginGeneration == pending.loginGeneration
        }
        if (!owned) return@withRemote false
        val result = link.api.answerChallenge(pending.id, response)
        if (result) synchronized(lock) {
            if (!closed && connection === link.owner && _challenge.value == pending)
                _challenge.value = null
        }
        result
    }

    /** Also used on Server/Device switches; invalidate requests, not persistent account identity. */
    fun invalidate() {
        revision.incrementAndGet()
        _challenge.value = null
        val active = synchronized(lock) { connection?.link }
        scope.launch { active?.let { runCatching { it.api.cancelLogin() } } }
    }

    fun cancelInteractive() {
        if (challenge.value != null || state.value.login == AppleLoginState.Authenticating ||
            state.value.login == AppleLoginState.Challenge) invalidate()
    }

    suspend fun cancelLogin() {
        revision.incrementAndGet()
        _challenge.value = null
        withRemote { it.api.cancelLogin() }
    }

    fun logout() { scope.launch {
        try { logoutAccount() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { operationFailed("native_logout_failed") }
    } }

    suspend fun logoutAccount() {
        revision.incrementAndGet()
        _challenge.value = null
        withRemote { it.api.logout() }
    }

    private data class Session(val epoch: Long, val generation: Long, val accountKey: String, val revision: Long)

    private fun session(): Session {
        val value = state.value
        check(origin.value == AppleOrigin.Device) { "apple_device_source_required" }
        check(value.login == AppleLoginState.SignedIn && !value.accountKey.isNullOrBlank()) { "apple_login_required" }
        return Session(value.runtimeEpoch, value.loginGeneration, value.accountKey, revision.get())
    }

    private fun checkSession(link: Link, expected: Session) {
        val value = state.value
        check(origin.value == AppleOrigin.Device && isCurrent(link.owner) && revision.get() == expected.revision &&
            value.runtimeEpoch == expected.epoch && value.loginGeneration == expected.generation &&
            value.accountKey == expected.accountKey && value.login == AppleLoginState.SignedIn) { "runtime_session_changed" }
    }

    suspend fun transport(): AppleDeviceTransport = withRemote { link ->
        val session = session()
        val wire = link.api.accountTransport(session.epoch, session.generation, session.accountKey)
        val json = try { JSONObject(wire) }
        catch (_: Exception) { throw IllegalStateException("invalid_account_transport") }
        currentCoroutineContext().ensureActive()
        checkSession(link, session)
        AppleDeviceTransport(json.optString("accountId"), json.optString("storefront"),
            json.optString("developerToken"), json.optString("musicUserToken"),
            session.epoch, session.generation, session.revision).also {
            check(it.accountId == session.accountKey && it.storefront.isNotBlank() &&
                it.developerToken.isNotBlank() && it.musicUserToken.isNotBlank()) { "missing_account_transport" }
        }
    }

    fun requireCurrent(transport: AppleDeviceTransport) {
        check(origin.value == AppleOrigin.Device) { "apple_device_source_required" }
        val value = state.value
        check(value.availability == AppleRuntimeAvailability.Ready && value.login == AppleLoginState.SignedIn &&
            value.accountKey == transport.accountId && value.runtimeEpoch == transport.runtimeEpoch &&
            value.loginGeneration == transport.sessionGeneration && revision.get() == transport.requestRevision) {
            "runtime_session_changed"
        }
    }

    suspend fun playbackAccountKey(): String = withRemote { link ->
        val expected = session()
        checkSession(link, expected)
        expected.accountKey
    }

    suspend fun manifest(adamId: String, download: Boolean): String = withRemote { link ->
        val session = session()
        val result = link.api.manifest(adamId, download, session.epoch, session.generation, session.accountKey)
        currentCoroutineContext().ensureActive()
        checkSession(link, session)
        result
    }

    suspend fun decryptSamples(bytes: ByteArray, offsets: IntArray, sizes: IntArray,
        adamIds: Array<String>, keyUris: Array<String>): ByteArray = withRemote { link ->
        require(bytes.isNotEmpty() && offsets.isNotEmpty() && offsets.size == sizes.size &&
            offsets.size == adamIds.size && offsets.size == keyUris.size)
        val session = session()
        AppleSharedMemoryNative.load()
        link.api.allocateSharedMemory(bytes.size).use { memory ->
            val mapped = AppleSharedMemoryNative.map(memory.fd, bytes.size)
            try {
                mapped.put(bytes)
                checkSession(link, session)
                link.api.decrypt(memory, bytes.size, offsets, sizes, adamIds, keyUris,
                    session.epoch, session.generation, session.accountKey)
                currentCoroutineContext().ensureActive()
                checkSession(link, session)
                mapped.position(0)
                mapped.get(bytes)
                bytes
            } finally { AppleSharedMemoryNative.unmap(mapped) }
        }
    }

    private fun operationFailed(code: String) {
        synchronized(lock) { if (!closed) _state.value = _state.value.copy(diagnostic = code) }
    }

    private fun disconnected(owner: RuntimeConnection, diagnostic: String) {
        synchronized(lock) {
            if (connection !== owner) return
            connection = null
            revision.incrementAndGet()
            _challenge.value = null
            _state.value = AppleRuntimeSnapshot.starting.copy(availability = AppleRuntimeAvailability.Disconnected,
                diagnostic = diagnostic)
        }
        owner.ready.completeExceptionally(IllegalStateException(diagnostic))
        scope.launch { dispose(owner) }
    }

    private suspend fun unbindIfUnused() {
        val owner = synchronized(lock) {
            if (consumers.isNotEmpty()) return
            connection.also { connection = null }
        } ?: return
        _challenge.value = null
        dispose(owner)
    }

    private suspend fun dispose(owner: RuntimeConnection) {
        owner.link?.let { link -> link.mutex.withLock {
            link.leases.values.forEach { lease -> runCatching { link.api.closeLease(lease) } }
            link.leases.clear()
            runCatching { link.api.unregisterCallback(owner.callback) }
            runCatching { link.binder.unlinkToDeath(link.death, 0) }
        } }
        withContext(Dispatchers.Main.immediate) {
            if (owner.bound) { runCatching { appContext.unbindService(owner) }; owner.bound = false }
        }
        owner.ready.completeExceptionally(IllegalStateException("runtime_unbound"))
    }

    override fun close() {
        val owner = synchronized(lock) {
            if (closed) return
            closed = true
            consumers.clear()
            connection.also { connection = null }
        }
        revision.incrementAndGet()
        _challenge.value = null
        scope.launch {
            try { if (owner != null) dispose(owner) }
            finally { scope.cancel() }
        }
    }
}

/** No Apple library is loaded into the application process for the memory transport. */
internal object AppleSharedMemoryNative {
    private val library by lazy { System.loadLibrary("fantastic_apple_memory") }
    fun load() { library }
    external fun map(fd: Int, byteCount: Int): ByteBuffer
    external fun unmap(buffer: ByteBuffer)
}
