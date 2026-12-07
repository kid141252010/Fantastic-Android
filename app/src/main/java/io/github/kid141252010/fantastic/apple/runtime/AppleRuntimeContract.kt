package io.github.kid141252010.fantastic.apple.runtime

import org.json.JSONObject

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
    val loginGeneration: Long = 0L,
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
            loginGeneration: Long,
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
            loginGeneration,
            diagnostic?.takeIf(String::isNotBlank),
        )
    }
}

internal enum class AppleChallengeKind(val wire: Int) {
    Credentials(1), Verification(2), Protocol(3);
}

/** Ephemeral form contents: never log, serialize to preferences, or use saveable UI state. */
internal class AppleChallengeField(
    val label: String,
    val keyboardType: Int,
    val secure: Boolean,
    val initialValue: String,
)

internal class AppleChallengeButton(val title: String, val action: String) {
    val supported: Boolean get() = action == "native"
}

internal class AppleRuntimeChallenge private constructor(
    val id: Long,
    val kind: AppleChallengeKind,
    val title: String,
    val message: String,
    val fields: List<AppleChallengeField>,
    val buttons: List<AppleChallengeButton>,
    val runtimeEpoch: Long,
    val loginGeneration: Long,
) {
    fun accepts(selectedButton: Int, values: List<String>, dismissed: Boolean): Boolean {
        if (dismissed) return selectedButton == -1 && values.isEmpty()
        if (selectedButton !in buttons.indices || !buttons[selectedButton].supported || values.size != fields.size) return false
        return when (kind) {
            AppleChallengeKind.Credentials -> selectedButton == 0 && values[0].isNotBlank() && values[1].isNotEmpty()
            AppleChallengeKind.Verification -> selectedButton == 0 && values[0].length == 6 && values[0].all { it in '0'..'9' }
            AppleChallengeKind.Protocol -> true
        }
    }

    companion object {
        fun fromWire(id: Long, kind: Int, title: String, message: String,
            labels: Array<out String>, keyboards: IntArray, secure: BooleanArray, values: Array<out String>,
            choices: Array<out String>, actions: Array<out String>, epoch: Long, generation: Long): AppleRuntimeChallenge {
            val formKind = requireNotNull(AppleChallengeKind.entries.firstOrNull { it.wire == kind })
            require(id > 0 && labels.size == keyboards.size && labels.size == secure.size && labels.size == values.size)
            require(choices.size == actions.size)
            require(formKind != AppleChallengeKind.Credentials || (labels.size == 2 && choices.size == 2))
            require(formKind != AppleChallengeKind.Verification || (labels.size == 1 && choices.size == 2))
            return AppleRuntimeChallenge(id, formKind, title, message,
                labels.indices.map { AppleChallengeField(labels[it], keyboards[it], secure[it], values[it]) },
                choices.indices.map { AppleChallengeButton(choices[it], actions[it]) }, epoch, generation)
        }
    }
}

/** Fixed vocabulary only; never accepts native messages or challenge contents. */
internal fun isAppleLoginStage(stage: String?, value: Int): Boolean = when (stage) {
    "login_begin", "credentials_callback" -> value == 0
    "needs_code", "credentials_sent", "auth_error_present", "auth_error_container_present", "auth_response_account_present",
    "auth_account_ready", "auth_snapshot_ready", "existing_account_flow", "ca_bundle_configured" -> value == 0 || value == 1
    "challenge_opened", "challenge_submitted" -> value in 1..3
    "auth_response_type", "auth_error_code" -> true
    "native_login_revision" -> value == 9
    else -> false
}

internal data class AppleLoginTraceEvent(val stage: String, val value: Int)

private val APPLE_LOGIN_DIAGNOSTICS = setOf(
    "apple_auth_rejected", "apple_auth_flow_unavailable", "apple_login_cancelled",
    "apple_verification_invalid", "apple_auth_account_missing", "apple_login_failed",
    "apple_login_in_progress", "apple_login_superseded", "apple_device_source_required",
    "apple_login_service_unavailable", "apple_auth_action_unsupported",
    "apple_auth_credentials_failed", "apple_auth_protocol_failed", "apple_device_identifier_unavailable",
)
private val APPLE_AUTH_REJECTION_CODE = Regex("apple_auth_rejected_(?:-?\\d+|response_-?\\d+)")

internal fun isAppleLoginDiagnostic(value: String): Boolean =
    value in APPLE_LOGIN_DIAGNOSTICS || APPLE_AUTH_REJECTION_CODE.matches(value)

/** Non-secret identity retained for one authenticated runtime session. */
internal class AppleDeviceSession internal constructor(
    internal val epoch: Long,
    internal val generation: Long,
    val accountKey: String,
    internal val revision: Long,
)

internal data class AppleDeviceTransport(
    val accountId: String,
    val storefront: String,
    val developerToken: String,
    val musicUserToken: String,
    val runtimeEpoch: Long,
    val sessionGeneration: Long,
    internal val requestRevision: Long,
) {
    override fun toString(): String = "AppleDeviceTransport(accountId=$accountId, runtimeEpoch=$runtimeEpoch, sessionGeneration=$sessionGeneration)"
}

internal fun AppleRuntimeSnapshot.publicJson(): String = JSONObject().apply {
    put("availability", availability.wire)
    put("login", login.wire)
    put("entitlement", entitlement.wire)
    put("mediaCapabilityMask", mediaCapabilityMask)
    put("accountKey", accountKey ?: JSONObject.NULL)
    put("displayName", displayName ?: JSONObject.NULL)
    put("storefront", storefront ?: JSONObject.NULL)
    put("runtimeEpoch", runtimeEpoch)
    put("loginGeneration", loginGeneration)
    put("diagnostic", diagnostic ?: JSONObject.NULL)
}.toString()

internal fun publicRuntimeSnapshot(json: String): AppleRuntimeSnapshot = JSONObject(json).let {
    AppleRuntimeSnapshot.fromWire(
        it.getInt("availability"), it.getInt("login"), it.getInt("entitlement"),
        it.getInt("mediaCapabilityMask"), it.optString("accountKey").takeUnless { v -> v == "null" },
        it.optString("displayName").takeUnless { v -> v == "null" },
        it.optString("storefront").takeUnless { v -> v == "null" },
        it.getLong("runtimeEpoch"), it.getLong("loginGeneration"),
        it.optString("diagnostic").takeUnless { v -> v == "null" },
    )
}

/** Only non-secret, machine-readable diagnostics may reach public state. */
internal fun safeRuntimeDiagnostic(value: String): String =
    value.takeIf { it.matches(Regex("[a-z][a-z0-9_-]{0,95}")) } ?: "native_operation_failed"

internal interface AppleNativeEvents {
    fun onChallenge(id: Long, kind: Int, title: String, message: String, labels: Array<String>,
        keyboards: IntArray, secure: BooleanArray, values: Array<String>, choices: Array<String>, actions: Array<String>)
    fun onLoginStage(stage: String, value: Int)
}

internal object AppleRuntimeNative {
    fun load() = System.loadLibrary("fantastic_apple_runtime")

    external fun initialize(stateDir: String, resourceDir: String, deviceId: String, deviceInfo: Array<String>, events: AppleNativeEvents): String
    external fun login(username: String, password: String): String
    external fun answerChallenge(id: Long, selectedButton: Int, values: Array<out String>, dismissed: Boolean): Boolean
    external fun cancel()
    external fun snapshot(includeTransport: Boolean): String
    external fun logout(): String
    external fun manifest(adamId: String, download: Boolean): String
    external fun decrypt(fd: Int, byteCount: Int, offsets: IntArray, sizes: IntArray, adamIds: Array<String>, keyUris: Array<String>)
    external fun allocateSharedMemory(byteCount: Int): Int
    external fun closeSession()
}
