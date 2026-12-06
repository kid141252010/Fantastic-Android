package io.github.kid141252010.fantastic.apple.runtime

internal enum class AppleRuntimeAvailability(val wire: Int) {
    Unsupported(0),
    Starting(1),
    Ready(2),
    Disconnected(3),
    Failed(4);

    companion object {
        fun fromWire(value: Int): AppleRuntimeAvailability = entries.firstOrNull { it.wire == value } ?: Failed
    }
}

internal enum class AppleLoginState(val wire: Int) {
    SignedOut(0),
    Authenticating(1),
    Challenge(2),
    SignedIn(3),
    Invalidating(4),
    Failed(5);

    companion object {
        fun fromWire(value: Int): AppleLoginState = entries.firstOrNull { it.wire == value } ?: Failed
    }
}

internal enum class AppleEntitlementState(val wire: Int) {
    Unknown(0),
    Active(1),
    Inactive(2);

    companion object {
        fun fromWire(value: Int): AppleEntitlementState = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

internal data class AppleRuntimeSnapshot(
    val availability: AppleRuntimeAvailability,
    val login: AppleLoginState,
    val entitlement: AppleEntitlementState,
    val mediaCapabilityMask: Int,
    val accountKey: String?,
    val displayName: String?,
    val storefront: String?,
    val runtimeEpoch: Long,
    val diagnostic: String?,
) {
    companion object {
        val starting = AppleRuntimeSnapshot(
            availability = AppleRuntimeAvailability.Starting,
            login = AppleLoginState.SignedOut,
            entitlement = AppleEntitlementState.Unknown,
            mediaCapabilityMask = 0,
            accountKey = null,
            displayName = null,
            storefront = null,
            runtimeEpoch = 0L,
            diagnostic = "service_not_bound",
        )

        fun fromWire(
            availability: Int,
            login: Int,
            entitlement: Int,
            mediaCapabilityMask: Int,
            accountKey: String?,
            displayName: String?,
            storefront: String?,
            runtimeEpoch: Long,
            diagnostic: String?,
        ) = AppleRuntimeSnapshot(
            AppleRuntimeAvailability.fromWire(availability),
            AppleLoginState.fromWire(login),
            AppleEntitlementState.fromWire(entitlement),
            mediaCapabilityMask,
            accountKey?.takeIf(String::isNotBlank),
            displayName?.takeIf(String::isNotBlank),
            storefront?.takeIf(String::isNotBlank),
            runtimeEpoch,
            diagnostic?.takeIf(String::isNotBlank),
        )
    }
}

internal data class AppleRuntimeProbe(val available: Boolean, val diagnostic: String)

/**
 * The Android authentication dependency is intentionally not substituted by the existing server
 * adapter. This probe becomes the only load point for a separately approved native runtime.
 */
internal object AppleRuntimeNative {
    private var cached: AppleRuntimeProbe? = null

    @Synchronized
    fun probe(): AppleRuntimeProbe {
        cached?.let { return it }
        val result = try {
            System.loadLibrary("fantastic_apple_runtime")
            if (nativeProbe() == 1) AppleRuntimeProbe(true, "native_runtime_ready")
            else AppleRuntimeProbe(false, "native_runtime_unavailable")
        } catch (_: UnsatisfiedLinkError) {
            AppleRuntimeProbe(false, "native_dependency_missing")
        } catch (_: SecurityException) {
            AppleRuntimeProbe(false, "native_dependency_denied")
        }
        cached = result
        return result
    }

    @JvmStatic
    private external fun nativeProbe(): Int
}
