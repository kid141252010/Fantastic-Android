package io.github.kid141252010.fantastic.apple.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AppleRuntimeClient(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(AppleRuntimeSnapshot.starting)
    val state: StateFlow<AppleRuntimeSnapshot> = _state.asStateFlow()

    @Volatile private var closed = false
    private var bound = false
    private var service: IAppleRuntimeService? = null
    private val leaseLock = Any()
    private val pendingLeaseConsumers = linkedSetOf<String>()
    private val activeLeases = mutableMapOf<String, String>()

    private val callback = object : IAppleRuntimeCallback.Stub() {
        override fun onRuntimeState(
            availability: Int,
            login: Int,
            entitlement: Int,
            mediaCapabilityMask: Int,
            accountKey: String?,
            displayName: String?,
            storefront: String?,
            runtimeEpoch: Long,
            diagnostic: String?,
        ) {
            val next = AppleRuntimeSnapshot.fromWire(
                availability, login, entitlement, mediaCapabilityMask,
                accountKey, displayName, storefront, runtimeEpoch, diagnostic,
            )
            main.post { if (!closed) _state.value = next }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (closed) return
            service = IAppleRuntimeService.Stub.asInterface(binder)
            bound = true
            val connected = service ?: return
            try {
                connected.registerCallback(callback)
                connected.probe()
                openPendingLeases(connected)
            } catch (_: RemoteException) {
                _state.value = _state.value.copy(
                    availability = AppleRuntimeAvailability.Failed,
                    diagnostic = "service_register_failed",
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            bound = false
            if (!closed) _state.value = _state.value.copy(
                availability = AppleRuntimeAvailability.Disconnected,
                diagnostic = "service_disconnected",
            )
        }

        override fun onBindingDied(name: ComponentName) {
            onServiceDisconnected(name)
        }

        override fun onNullBinding(name: ComponentName) {
            service = null
            bound = false
            if (!closed) _state.value = _state.value.copy(
                availability = AppleRuntimeAvailability.Failed,
                diagnostic = "service_null_binding",
            )
        }
    }

    init {
        connect()
    }

    fun probe() {
        val connected = service
        if (connected == null) connect() else runCatching { connected.probe() }
    }

    fun retainLease(consumer: String) {
        val name = consumer.trim()
        if (name.isEmpty()) return
        synchronized(leaseLock) {
            pendingLeaseConsumers += name
            service?.let { openLease(it, name) }
        }
    }

    fun releaseLease(consumer: String) {
        val name = consumer.trim()
        if (name.isEmpty()) return
        val leaseId = synchronized(leaseLock) {
            pendingLeaseConsumers -= name
            activeLeases.remove(name)
        }
        if (leaseId != null) runCatching { service?.closeLease(leaseId) }
    }

    private fun openPendingLeases(connected: IAppleRuntimeService) {
        synchronized(leaseLock) {
            pendingLeaseConsumers.forEach { openLease(connected, it) }
        }
    }

    private fun openLease(connected: IAppleRuntimeService, consumer: String) {
        if (consumer in activeLeases) return
        val leaseId = runCatching { connected.openLease(consumer) }
            .getOrNull()?.takeIf(String::isNotBlank) ?: return
        activeLeases[consumer] = leaseId
    }
    fun logout() {
        synchronized(leaseLock) { activeLeases.clear() }
        runCatching { service?.logout() }
    }

    private fun connect() {
        if (closed || bound) return
        _state.value = _state.value.copy(
            availability = AppleRuntimeAvailability.Starting,
            diagnostic = "service_binding",
        )
        val intent = Intent(appContext, AppleRuntimeService::class.java)
        val started = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            false
        }
        if (!started) {
            _state.value = _state.value.copy(
                availability = AppleRuntimeAvailability.Failed,
                diagnostic = "service_bind_failed",
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val leases = synchronized(leaseLock) {
            val current = activeLeases.values.toList()
            activeLeases.clear()
            pendingLeaseConsumers.clear()
            current
        }
        service?.let { connected ->
            leases.forEach { lease -> runCatching { connected.closeLease(lease) } }
            runCatching { connected.unregisterCallback(callback) }
        }
        if (bound) {
            runCatching { appContext.unbindService(connection) }
            bound = false
        }
        service = null
    }
}
