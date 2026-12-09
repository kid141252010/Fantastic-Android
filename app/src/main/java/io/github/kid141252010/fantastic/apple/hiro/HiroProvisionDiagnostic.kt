// SPDX-License-Identifier: AGPL-3.0-only
// Fantastic-Android provisioning diagnostics, 2026-12-09.
package io.github.kid141252010.fantastic.apple.hiro

/** Local fixed vocabulary only. No URL, account, device identifier or response text. */
internal enum class HiroProvisionStep(val wire: Int) {
    Bag(1), Lookup(2), Endpoints(3), Start(4), Exchange(5), Finish(6), Verify(7),
}

internal enum class HiroProvisionReason(val wire: Int) {
    Network(1), Dns(2), Tls(3), Timeout(4), Http(5), Decode(6), Endpoint(7), Rejected(8), Data(9), Local(10), Connection(11), Protocol(12),
}

internal data class HiroProvisionDiagnostic(
    val step: HiroProvisionStep,
    val reason: HiroProvisionReason,
    val code: Int = 0,
) {
    fun wire(): String = "apple_provision_${step.wire}_${reason.wire}_$code"

    companion object {
        private val pattern = Regex("apple_provision_([1-7])_([1-9]|1[0-2])_(-?[0-9]{1,10})")

        fun parse(value: String): HiroProvisionDiagnostic? {
            val match = pattern.matchEntire(value) ?: return null
            val step = match.groupValues[1].toInt()
            val reason = match.groupValues[2].toInt()
            val code = match.groupValues[3].toIntOrNull() ?: return null
            return HiroProvisionDiagnostic(HiroProvisionStep.entries.first { it.wire == step },
                HiroProvisionReason.entries.first { it.wire == reason }, code)
        }
    }
}
