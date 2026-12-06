package io.github.kid141252010.fantastic.data

import kotlinx.serialization.Serializable

@Serializable
internal enum class AppleOrigin(val storageKey: String) {
    Server("server"),
    Device("device");

    companion object {
        fun fromStorage(value: String?): AppleOrigin = entries.firstOrNull { it.storageKey == value } ?: Server
    }
}
