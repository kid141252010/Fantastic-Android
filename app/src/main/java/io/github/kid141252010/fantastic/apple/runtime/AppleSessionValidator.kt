package io.github.kid141252010.fantastic.apple.runtime

import io.github.kid141252010.fantastic.apple.hiro.HiroStoreClient
import io.github.kid141252010.fantastic.apple.hiro.HiroStoreSession
import io.github.kid141252010.fantastic.apple.hiro.precheckSubscriptionDetails

/** Service-only store/SAP validation; at most two read-only account probes after the cached bag. */
internal object AppleSessionValidator {
    fun validate(client: HiroStoreClient, session: HiroStoreSession): Pair<AppleSessionValidation, Boolean?> {
        val result = precheckSubscriptionDetails(client, session)
        val validation = when (result.status) {
            200 -> AppleSessionValidation.Valid
            401 -> AppleSessionValidation.Unauthorized
            403 -> AppleSessionValidation.Forbidden
            else -> AppleSessionValidation.Deferred
        }
        return validation to result.active
    }
}
