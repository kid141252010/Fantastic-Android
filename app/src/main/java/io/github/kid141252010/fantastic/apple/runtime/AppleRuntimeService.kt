package io.github.kid141252010.fantastic.apple.runtime

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

class AppleRuntimeService : Service() {
    private val callbacks = RemoteCallbackList<IAppleRuntimeCallback>()
    private val lock = Any()
    private val runtimeEpoch = AtomicLong(System.nanoTime())
    private var snapshot = AppleRuntimeSnapshot.starting
    private var probe: AppleRuntimeProbe? = null
    private val leases = mutableMapOf<String, String>()

    private val binder = object : IAppleRuntimeService.Stub() {
        override fun registerCallback(callback: IAppleRuntimeCallback?) {
            if (callback == null) return
            callbacks.register(callback)
            send(callback, currentSnapshot())
        }

        override fun unregisterCallback(callback: IAppleRuntimeCallback?) {
            if (callback != null) callbacks.unregister(callback)
        }

        override fun probe() {
            updateProbe()
        }

        override fun logout() {
            synchronized(lock) { leases.clear() }
            val current = currentSnapshot()
            publish(current.copy(
                login = AppleLoginState.SignedOut,
                entitlement = AppleEntitlementState.Unknown,
                mediaCapabilityMask = 0,
                accountKey = null,
                displayName = null,
                storefront = null,
                diagnostic = "signed_out",
            ))
        }

        override fun getRuntimeState(): Int = currentSnapshot().availability.wire
        override fun openLease(consumer: String?): String {
            val name = consumer?.trim().orEmpty()
            if (name.isEmpty()) return ""
            val leaseId = UUID.randomUUID().toString()
            synchronized(lock) { leases[leaseId] = name }
            return leaseId
        }

        override fun closeLease(leaseId: String?) {
            if (!leaseId.isNullOrBlank()) synchronized(lock) { leases.remove(leaseId) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        updateProbe()
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        callbacks.kill()
        super.onDestroy()
    }

    private fun updateProbe() {
        val checked = synchronized(lock) {
            probe ?: AppleRuntimeNative.probe().also { probe = it }
        }
        val next = currentSnapshot().copy(
            availability = if (checked.available) AppleRuntimeAvailability.Ready else AppleRuntimeAvailability.Unsupported,
            runtimeEpoch = runtimeEpoch.get(),
            diagnostic = checked.diagnostic,
        )
        publish(next)
    }

    private fun currentSnapshot(): AppleRuntimeSnapshot = synchronized(lock) { snapshot }

    private fun publish(next: AppleRuntimeSnapshot) {
        synchronized(lock) { snapshot = next }
        val count = callbacks.beginBroadcast()
        try {
            repeat(count) { index -> send(callbacks.getBroadcastItem(index), next) }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    private fun send(callback: IAppleRuntimeCallback, value: AppleRuntimeSnapshot) {
        try {
            callback.onRuntimeState(
                value.availability.wire,
                value.login.wire,
                value.entitlement.wire,
                value.mediaCapabilityMask,
                value.accountKey,
                value.displayName,
                value.storefront,
                value.runtimeEpoch,
                value.diagnostic,
            )
        } catch (_: RemoteException) {
            callbacks.unregister(callback)
        }
    }
}
