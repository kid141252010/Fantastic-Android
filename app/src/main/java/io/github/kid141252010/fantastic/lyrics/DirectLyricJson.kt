package io.github.kid141252010.fantastic.lyrics

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** 直连客户端读取平台响应用的 JSON 取值；与解析器内部的同名私有扩展区分开。 */
internal fun JsonObject.jsonPrimitiveValue(key: String): JsonPrimitive? = get(key) as? JsonPrimitive

internal fun JsonObject.jsonStringValue(key: String): String? =
    jsonPrimitiveValue(key)?.takeIf { it.isString }?.content

internal fun JsonObject.jsonIntValue(key: String): Int? = jsonPrimitiveValue(key)?.intOrNull

internal fun JsonObject.jsonLongValue(key: String): Long? = jsonPrimitiveValue(key)?.longOrNull
