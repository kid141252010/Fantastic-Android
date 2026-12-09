/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/auth/store.py and provisioning.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: bounded secure Kotlin XML/JSON plist codec.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import org.xmlpull.v1.XmlSerializer

internal object HiroPlist {
    private const val MAX_DEPTH = 64
    private const val MAX_NODES = 65_536
    private val APPLE_PLIST_DOCTYPE = Regex(
        """<!DOCTYPE\s+plist\s+PUBLIC\s+(["'])-//Apple(?: Computer)?//DTD PLIST 1\.0//EN\1\s+(["'])https?://www\.apple\.com/DTDs/PropertyList-1\.0\.dtd\2\s*>""",
        RegexOption.IGNORE_CASE,
    )
    fun bodyFormatCode(bytes: ByteArray): Int {
        if (HiroBinaryPlist.isBinary(bytes)) return 4
        val text = (try { decodeText(bytes) } catch (_: HiroError) { return 5 })
            .trimStart('\uFEFF', ' ', '\t', '\n', '\r')
        return when {
            text.startsWith('<') -> if (xmlEncoding(bytes) != 0) 2 else 1
            text.startsWith('{') -> 3
            else -> 5
        }
    }

    private fun xmlEncoding(bytes: ByteArray): Int = when {
        hasPrefix(bytes, 0xff, 0xfe) || hasPrefix(bytes, 0xfe, 0xff) ||
            hasPrefix(bytes, 0x00, 0x3c, 0x00, 0x3f) || hasPrefix(bytes, 0x3c, 0x00, 0x3f, 0x00) -> 2
        else -> 0
    }

    private fun decodeText(bytes: ByteArray): String {
        val (charset, offset) = when {
            hasPrefix(bytes, 0xef, 0xbb, 0xbf) -> Charsets.UTF_8 to 3
            hasPrefix(bytes, 0xff, 0xfe) -> Charsets.UTF_16LE to 2
            hasPrefix(bytes, 0xfe, 0xff) -> Charsets.UTF_16BE to 2
            hasPrefix(bytes, 0x00, 0x3c, 0x00, 0x3f) -> Charsets.UTF_16BE to 0
            hasPrefix(bytes, 0x3c, 0x00, 0x3f, 0x00) -> Charsets.UTF_16LE to 0
            else -> Charsets.UTF_8 to 0
        }
        return try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (_: Exception) {
            throw HiroError("apple_plist_invalid")
        }
    }

    private fun hasPrefix(bytes: ByteArray, vararg prefix: Int): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xff) == prefix[it] }

    fun decode(bytes: ByteArray): Map<String, Any?> {
        if (bytes.isEmpty() || bytes.size > 16_777_216) throw HiroError("apple_plist_invalid")
        try {
            if (HiroBinaryPlist.isBinary(bytes)) return HiroBinaryPlist.decode(bytes)
            val text = decodeText(bytes).trimStart('\uFEFF', ' ', '\t', '\n', '\r')
            if (text.startsWith('{')) {
                // Bound recursive JSONTokener parsing before entering its recursive implementation.
                var depth = 0
                var quoted = false
                var escaped = false
                for (ch in text) {
                    if (quoted) {
                        if (escaped) escaped = false else if (ch == '\\') escaped = true else if (ch == '"') quoted = false
                    } else if (ch == '"') quoted = true
                    else if (ch == '{' || ch == '[') { if (++depth > MAX_DEPTH) throw HiroError("apple_plist_invalid") }
                    else if (ch == '}' || ch == ']') depth--
                }
                val tokener = JSONTokener(text)
                val root = tokener.nextValue() as? JSONObject ?: throw HiroError("apple_plist_invalid")
                if (tokener.nextClean() != '\u0000') throw HiroError("apple_plist_invalid")
                return jsonMap(root)
            }
            if (!text.startsWith('<')) throw HiroError("apple_plist_invalid")
            // Remove only Apple's known external plist DTD; never resolve DTDs or entities.
            val xml = APPLE_PLIST_DOCTYPE.replace(text, "")
            if (xml.contains("<!DOCTYPE", ignoreCase = true) || xml.contains("<!ENTITY", ignoreCase = true))
                throw HiroError("apple_plist_invalid")
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))
            if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "plist") throw HiroError("apple_plist_invalid")
            if (parser.nextTag() != XmlPullParser.START_TAG) throw HiroError("apple_plist_invalid")
            val budget = intArrayOf(MAX_NODES)
            val result = parseValue(parser, 0, budget).hiroMap() ?: throw HiroError("apple_plist_invalid")
            if (parser.nextTag() != XmlPullParser.END_TAG || parser.name != "plist") throw HiroError("apple_plist_invalid")
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.TEXT || !parser.isWhitespace) throw HiroError("apple_plist_invalid")
            }
            return result
        } catch (failure: HiroError) {
            throw failure
        } catch (_: Exception) {
            throw HiroError("apple_plist_invalid")
        }
    }

    /** Wipes binary plist leaves after extracting the fields retained by the caller. */
    fun wipe(document: Map<*, *>) {
        fun wipeValue(value: Any?) {
            when (value) {
                is ByteArray -> value.fill(0)
                is Map<*, *> -> value.values.forEach { wipeValue(it) }
                is Iterable<*> -> value.forEach { wipeValue(it) }
                is Array<*> -> value.forEach { wipeValue(it) }
            }
        }
        document.values.forEach { wipeValue(it) }
    }

    private fun parseValue(parser: XmlPullParser, depth: Int, budget: IntArray): Any {
        if (depth > MAX_DEPTH || --budget[0] < 0 || parser.eventType != XmlPullParser.START_TAG) throw HiroError("apple_plist_invalid")
        return when (parser.name) {
            "dict" -> {
                val map = linkedMapOf<String, Any?>()
                while (parser.nextTag() == XmlPullParser.START_TAG) {
                    if (parser.name != "key" || --budget[0] < 0) throw HiroError("apple_plist_invalid")
                    val key = parser.nextText()
                    if (map.containsKey(key) || parser.nextTag() != XmlPullParser.START_TAG) throw HiroError("apple_plist_invalid")
                    map[key] = parseValue(parser, depth + 1, budget)
                }
                if (parser.name != "dict") throw HiroError("apple_plist_invalid")
                map
            }
            "array" -> {
                val list = ArrayList<Any?>()
                while (parser.nextTag() == XmlPullParser.START_TAG) list.add(parseValue(parser, depth + 1, budget))
                if (parser.name != "array") throw HiroError("apple_plist_invalid")
                list
            }
            "string" -> parser.nextText()
            "data" -> HiroCrypto.unb64(parser.nextText().filterNot { it.isWhitespace() })
            "integer" -> parser.nextText().trim().let { value ->
                val integer = if (value.startsWith("0x", true)) java.math.BigInteger(value.substring(2), 16) else java.math.BigInteger(value)
                if (integer.bitLength() > 64) throw HiroError("apple_plist_invalid")
                if (integer.bitLength() < 64) integer.toLong() else integer
            }
            "real" -> parser.nextText().trim().toDouble().also { if (!it.isFinite()) throw HiroError("apple_plist_invalid") }
            "true" -> { if (parser.nextText().isNotBlank()) throw HiroError("apple_plist_invalid"); true }
            "false" -> { if (parser.nextText().isNotBlank()) throw HiroError("apple_plist_invalid"); false }
            else -> throw HiroError("apple_plist_invalid")
        }
    }

    fun encode(document: Map<String, Any?>): ByteArray {
        try {
            val writer = StringWriter()
            val serializer = XmlPullParserFactory.newInstance().newSerializer()
            serializer.setOutput(writer)
            serializer.startDocument("UTF-8", true)
            serializer.docdecl(" plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\"")
            serializer.startTag(null, "plist").attribute(null, "version", "1.0")
            writeValue(serializer, document, 0, intArrayOf(MAX_NODES))
            serializer.endTag(null, "plist").endDocument()
            val encoded = writer.toString().toByteArray(Charsets.UTF_8)
            if (encoded.size > 4_194_304) throw HiroError("apple_plist_invalid")
            return encoded
        } catch (failure: HiroError) { throw failure }
        catch (_: Exception) { throw HiroError("apple_plist_invalid") }
    }

    private fun writeValue(out: XmlSerializer, value: Any?, depth: Int, budget: IntArray) {
        if (depth > MAX_DEPTH || --budget[0] < 0) throw HiroError("apple_plist_invalid")
        when (value) {
            is Map<*, *> -> {
                out.startTag(null, "dict")
                value.forEach { (key, item) ->
                    if (key !is String) throw HiroError("apple_plist_invalid")
                    out.startTag(null, "key").text(key).endTag(null, "key")
                    writeValue(out, item, depth + 1, budget)
                }
                out.endTag(null, "dict")
            }
            is List<*> -> {
                out.startTag(null, "array")
                value.forEach { writeValue(out, it, depth + 1, budget) }
                out.endTag(null, "array")
            }
            is ByteArray -> out.startTag(null, "data").text(HiroCrypto.b64(value)).endTag(null, "data")
            is String -> out.startTag(null, "string").text(value).endTag(null, "string")
            is Boolean -> { val tag = if (value) "true" else "false"; out.startTag(null, tag).endTag(null, tag) }
            is Byte, is Short, is Int, is Long, is java.math.BigInteger -> out.startTag(null, "integer").text(value.toString()).endTag(null, "integer")
            is Float, is Double -> {
                if (!(value as Number).toDouble().isFinite()) throw HiroError("apple_plist_invalid")
                out.startTag(null, "real").text(value.toString()).endTag(null, "real")
            }
            else -> throw HiroError("apple_plist_invalid")
        }
    }

    fun jsonMap(json: JSONObject): MutableMap<String, Any?> = fromJsonValue(json, 0, intArrayOf(MAX_NODES)).hiroMap()?.toMutableMap()
        ?: throw HiroError("apple_plist_invalid")

    private fun fromJsonValue(value: Any?, depth: Int, budget: IntArray): Any? {
        if (depth > MAX_DEPTH || --budget[0] < 0) throw HiroError("apple_plist_invalid")
        return when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> linkedMapOf<String, Any?>().apply {
                val keys = value.keys()
                while (keys.hasNext()) { val key = keys.next(); put(key, fromJsonValue(value.get(key), depth + 1, budget)) }
            }
            is JSONArray -> (0 until value.length()).map { fromJsonValue(value.get(it), depth + 1, budget) }
            is String, is Boolean, is Number -> value
            else -> throw HiroError("apple_plist_invalid")
        }
    }
}

@Suppress("UNCHECKED_CAST")
internal fun Any?.hiroMap(): Map<String, Any?>? = (this as? Map<*, *>)?.takeIf { it.keys.all { key -> key is String } } as? Map<String, Any?>
internal fun Any?.hiroString(): String = when (this) { is String -> this; is Number -> toString(); else -> "" }
internal fun Any?.hiroList(): List<*> = this as? List<*> ?: emptyList<Any?>()
