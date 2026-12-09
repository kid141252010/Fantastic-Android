// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf auth/
// provisioning{,_session,_messages,_hardware}.py and profile.provision_store.
// Modified 2026-12-09: pure Kotlin store path, bounded Apple HTTPS transport, secret cleanup.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.security.MessageDigest

internal fun hiroAppleUrl(value: Any?, diagnostic: String): String {
    val url = value as? String ?: throw HiroError(diagnostic)
    val uri = try { URI(url) } catch (_: Exception) { throw HiroError(diagnostic) }
    val host = uri.host?.lowercase() ?: throw HiroError(diagnostic)
    hiroCheck(uri.scheme == "https" && uri.rawUserInfo == null && uri.fragment == null &&
        (uri.port == -1 || uri.port == 443) &&
        (host == "apple.com" || host.endsWith(".apple.com") || host == "itunes.com" || host.endsWith(".itunes.com") || host == "mzstatic.com" || host.endsWith(".mzstatic.com")), diagnostic)
    return url
}
internal fun hiroBinary(document: Map<String, Any?>, name: String, diagnostic: String): ByteArray {
    return when (val value = document[name]) {
        is ByteArray -> value
        is String -> try { HiroCrypto.unb64(value + "=".repeat((4 - value.length % 4) % 4)) } catch (_: Exception) { throw HiroError(diagnostic) }
        else -> throw HiroError(diagnostic)
    }
}
internal fun hiroDocument(value: Any?, diagnostic: String): Map<String, Any?> {
    val map = value as? Map<*, *> ?: throw HiroError(diagnostic)
    hiroCheck(map.keys.all { it is String },diagnostic)
    @Suppress("UNCHECKED_CAST")
    return map as Map<String,Any?>
}
internal object HiroProvisioning {
    private const val DIAG = "apple_profile_provision_failed"
    const val STORE_USER_AGENT = "Music/6.0 Android/14 model/Pixel 8 build/1447 (dt:66)"
    fun provisionStore(http: HiroHttp, identity: HiroIdentity, progress: (String, Int) -> Unit): HiroDeviceProfile {
        var step = HiroProvisionStep.Bag
        fun enter(next: HiroProvisionStep) {
            step = next
            progress("hiro_provision_step", next.wire)
        }
        fun fail(reason: HiroProvisionReason, code: Int = 0): Nothing =
            throw HiroError(HiroProvisionDiagnostic(step, reason, code).wire(),
                if (reason == HiroProvisionReason.Http) code else 0)
        fun checkStatus(document: Map<String, Any?>) {
            val status = document["Status"] as? Map<*, *> ?: return
            val code = status["ec"] ?: return
            if (code !is Number || code.toLong() !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) fail(HiroProvisionReason.Data)
            if (code.toLong() != 0L) fail(HiroProvisionReason.Rejected, code.toInt())
        }
        try {
            val adiHeaders = mapOf("User-Agent" to STORE_USER_AGENT,"Content-Type" to "application/x-apple-plist","Accept-Language" to "en-US")
            val control = mapOf("User-Agent" to "akd/1.0","Content-Type" to "application/x-www-form-urlencoded",
                "X-Mme-Device-Id" to identity.deviceId,"X-Apple-I-MD-LU" to HiroCrypto.b64(identity.deviceId.toByteArray(Charsets.UTF_8)),
                "X-Apple-Client-App-Name" to "akd","X-Apple-I-Client-Time" to DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC).format(Instant.now()),
                "X-Apple-I-TimeZone" to "UTC","X-Apple-Locale" to "en_US",
                "X-MMe-Client-Info" to "<MacBookPro18,3> <macOS;13.1;22C65> <com.apple.AuthKit/1 (com.apple.akd/1.0)>")
            fun request(url: String, headers: Map<String, String>, body: ByteArray = byteArrayOf(), method: String = "GET"): Map<String, Any?> {
                val response = http.request(hiroAppleUrl(url, DIAG), body, headers, method, maxBytes = 1_048_576)
                try {
                    progress("hiro_provision_http", response.status)
                    if (response.status != 200) fail(HiroProvisionReason.Http, response.status)
                    return HiroPlist.decode(response.body)
                } finally { response.body.fill(0) }
            }
            enter(HiroProvisionStep.Bag)
            val bag = request("https://init.itunes.apple.com/bag.xml?ix=6", adiHeaders)
            enter(HiroProvisionStep.Lookup)
            val lookup = request("https://gsa.apple.com/grandslam/GsService2/lookup", control)
            enter(HiroProvisionStep.Endpoints)
            val urls = hiroDocument(lookup["urls"], DIAG)
            val startUrl = hiroAppleUrl(urls["midStartProvisioning"], DIAG)
            val finishUrl = hiroAppleUrl(bag["amd-finish-provisioning"], DIAG)
            enter(HiroProvisionStep.Start)
            val started = hiroDocument(request(startUrl, control,
                HiroPlist.encode(mapOf("Header" to emptyMap<String, Any?>(), "Request" to emptyMap<String, Any?>())), "POST")["Response"], DIAG)
            checkStatus(started)
            enter(HiroProvisionStep.Exchange)
            val exchange = HiroStoreProvisionExchange(hiroBinary(started, "spim", DIAG), identity.hardwareHash)
            try {
                enter(HiroProvisionStep.Finish)
                val finished = request(finishUrl, adiHeaders,
                    HiroPlist.encode(mapOf("clientData" to HiroCrypto.b64(exchange.packet), "guid" to identity.storeGuid)), "POST")
                checkStatus(finished)
                enter(HiroProvisionStep.Verify)
                val trust = hiroBinary(finished, "transportKey", DIAG)
                try {
                    hiroCheck(trust.size == 16, DIAG)
                    val state = exchange.finish(hiroBinary(finished, "settingInfo", DIAG), trust)
                    return HiroDeviceProfile(identity.androidId, identity.wrapperGuid, state,
                        storeGuid = identity.storeGuid, deviceId = identity.deviceId)
                } finally { trust.fill(0) }
            } finally { exchange.close() }
        } catch (failure: HiroError) {
            if (failure.diagnostic == "apple_login_cancelled" || HiroProvisionDiagnostic.parse(failure.diagnostic) != null) throw failure
            val reason = when (failure.diagnostic) {
                "apple_http_dns_failed" -> HiroProvisionReason.Dns
                "apple_http_tls_failed" -> HiroProvisionReason.Tls
                "apple_http_timeout" -> HiroProvisionReason.Timeout
                "apple_http_connection_failed" -> HiroProvisionReason.Connection
                "apple_http_protocol_failed" -> HiroProvisionReason.Protocol
                "apple_http_failed" -> HiroProvisionReason.Network
                "apple_plist_invalid" -> HiroProvisionReason.Decode
                else -> if (step == HiroProvisionStep.Endpoints) HiroProvisionReason.Endpoint else HiroProvisionReason.Data
            }
            fail(reason)
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (_: Exception) { fail(HiroProvisionReason.Local) }
    }
}
internal class HiroResponseParameters(reader:HiroReader) {
    val codecs = List(4) {
        HiroMatrixCodec(reader.byte(),reader.bytes(8),List(8) { HiroMatrixColumn(reader.byte(),reader.byte(),reader.bytes(8)) })
    }
    val encoded = List(4) { reader.bytes(8) }
    val decoded = List(4) { reader.bytes(8) }
    val masks = reader.bytes(176)
    private fun invert(basis:ByteArray):ByteArray {
        val rows=IntArray(8) { row ->
            var v=1 shl (8+row)
            for (column in 0..7) if (basis.u(column) and (1 shl row) != 0) v=v or (1 shl column)
            v
        }
        for (column in 0..7) {
            var pivot=column
            while (pivot<8 && rows[pivot] and (1 shl column)==0) pivot++
            hiroCheck(pivot<8)
            val tmp=rows[column]; rows[column]=rows[pivot]; rows[pivot]=tmp
            for (row in 0..7) if (row!=column && rows[row] and (1 shl column)!=0) rows[row]=rows[row] xor rows[column]
        }
        return ByteArray(8) { column ->
            var v=0
            for (row in 0..7) if (rows[row] and (1 shl (8+column))!=0) v=v or (1 shl row)
            v.toByte()
        }
    }
    fun recover(material:ByteArray):ByteArray {
        hiroCheck(material.size==240)
        val inverses=hiroMatrices(material.copyOfRange(176,240),codecs).map { invert(it) }
        val rounds=List(11) { ByteArray(16) }
        for (position in masks.indices) {
            val row=position%4
            val encodedByte=hiroLinear(encoded[row],material.u(position)) xor masks.u(position)
            rounds[position/16][position%16]=hiroLinear(decoded[row],hiroLinear(inverses[row],encodedByte)).toByte()
        }
        val expanded=HiroAesSchedule.expand(rounds[0])
        try { hiroCheck(rounds.indices.all { MessageDigest.isEqual(rounds[it],expanded[it]) }); return rounds[0].copyOf() }
        finally { rounds.forEach { it.fill(0) }; expanded.forEach { it.fill(0) } }
    }
}
internal class HiroStoreProvisionExchange(private val challenge:ByteArray,hardware:ByteArray) {
    private val startBody=ByteArray(160)
    val packet:ByteArray
    init {
        hiroCheck(hardware.size==20 && challenge.size>=324 && challenge.size<=1_048_576)
        fun word(at:Int)=ByteBuffer.wrap(challenge,at,4).int
        hiroCheck(word(0)==4 && word(4)==240 && word(264)==52 && word(268)==4)
        val r=HiroReader(HiroAuthTables.request)
        val selectorKey=r.bytes(16); val selectorIv=r.bytes(16); val selectorMask=r.bytes(16)
        val hardwareParameters=r.bytes(272)
        val spimKey=r.bytes(16); val spimIv=r.bytes(16)
        val response=HiroResponseParameters(r)
        val suffix=r.bytes(24); val digestKey=r.bytes(16)
        hiroCheck(r.cursor==988)
        val sourceKey=r.bytes(16); val sourceIv=r.bytes(16)
        hiroCheck(r.cursor==r.data.size)
        val selected=ByteArray(32)
        for (i in selected.indices) { var b=0; while(b==0) b=HiroCrypto.random(1).u(0); selected[i]=b.toByte() }
        val selector=HiroCrypto.aesCbcEncrypt(sourceKey,sourceIv,selected)
        // make_selector_input XOR and encrypt_input input whitening cancel byte-for-byte.
        val encrypted=HiroCrypto.aesCbcEncrypt(selectorKey,selectorIv,selector)
        val digest=HiroHardware.digest(hardware,hardwareParameters.copyOfRange(0,256))
        val encryptedDigest=HiroCrypto.aesEcbEncrypt(hardwareParameters.copyOfRange(256,272),digest.copyOfRange(0,16))
        encryptedDigest.copyInto(digest)
        val body=ByteBuffer.wrap(startBody)
        body.putInt(32).put(encrypted).putInt(32).put(HiroCrypto.random(32)).put(digest)
            .put(HiroCrypto.random(20)).put(HiroCrypto.random(20)).putLong(-1L)
            .putInt((System.currentTimeMillis()/1000).toInt()).putInt(2).put(HiroCrypto.random(12))
        val material=HiroCrypto.aesCbcDecrypt(spimKey,spimIv,challenge.copyOfRange(8,248))
        val key=response.recover(material)
        val nonce=HiroCrypto.random(16)
        val cipher=HiroCrypto.aesCbcEncrypt(key,nonce,startBody.copyOfRange(0,144))
        val parameter=HiroCrypto.aesEcbDecrypt(digestKey,challenge.copyOfRange(248,264))
        val tag=HiroCrypto.sha256(cipher+parameter+suffix)
        packet=ByteBuffer.allocate(260).putInt(4).put(nonce).putInt(144).put(cipher).put(tag).put(challenge,264,60).array()
        selected.fill(0); selector.fill(0); encrypted.fill(0); digest.fill(0); encryptedDigest.fill(0)
        material.fill(0); key.fill(0); parameter.fill(0); selectorKey.fill(0); selectorIv.fill(0); selectorMask.fill(0)
        sourceKey.fill(0); sourceIv.fill(0)
    }
    fun finish(ptm:ByteArray,trust:ByteArray):HiroAdiState {
        val r=HiroReader(HiroAuthTables.end)
        val spimKey=r.bytes(16); val spimIv=r.bytes(16); val response=HiroResponseParameters(r)
        val derivation=r.bytes(16); val authentication=r.bytes(16)
        hiroCheck(r.cursor==r.data.size && trust.size==16 && ptm.size==375)
        val p=ByteBuffer.wrap(ptm)
        hiroCheck(p.int==4 && ByteBuffer.wrap(ptm,20,4).int==320 && ByteBuffer.wrap(ptm,ptm.size-31,4).int==0xed9281d8.toInt())
        val digest=HiroCrypto.sha1(ptm.copyOfRange(4,ptm.size-27))
        val transformed=HiroCrypto.aesEcbEncrypt(authentication,digest.copyOfRange(0,16)) + digest.copyOfRange(16,20)
        hiroCheck(MessageDigest.isEqual(transformed,ptm.copyOfRange(ptm.size-27,ptm.size-7)))
        val material=HiroCrypto.aesCbcDecrypt(spimKey,spimIv,challenge.copyOfRange(8,248))
        val responseKey=response.recover(material)
        val intermediate=HiroCrypto.aesEcbEncrypt(responseKey,trust)
        val key=HiroCrypto.aesEcbEncrypt(derivation,intermediate)
        val payload=HiroCrypto.aesCbcDecrypt(key,ptm.copyOfRange(4,20),ptm.copyOfRange(24,344))
        try {
            hiroCheck(ByteBuffer.wrap(payload).int==272 && ByteBuffer.wrap(payload,276,4).int==32)
            hiroCheck(MessageDigest.isEqual(startBody.copyOfRange(40,72),payload.copyOfRange(280,312)))
            return HiroAdiState(startBody.copyOfRange(72,132),payload.copyOfRange(4,276),startBody.copyOfRange(4,36))
        } finally { digest.fill(0); transformed.fill(0); material.fill(0); responseKey.fill(0); intermediate.fill(0); key.fill(0); payload.fill(0) }
    }
    fun close() { startBody.fill(0); packet.fill(0); challenge.fill(0) }
}
internal object HiroHardware {
    private fun rot(v:Int,n:Int)=((v shl n) or (v ushr (8-n))) and 255
    private fun mix(state:IntArray,forward:Boolean) {
        fun index(i:Int,d:Int)=if(forward) (i+384-d)%384 else ((i.toLong()-d) and 0xffffffffL).rem(384).toInt()
        for (i in 0 until 1536) state[i%384]=((state[i%384] xor rot(state[index(i,13)],3))+rot(state[index(i,57)],5)-rot(state[index(i,155)],7)) and 255
    }
    fun digest(hardware:ByteArray,parameters:ByteArray):ByteArray {
        hiroCheck(hardware.size==20 && parameters.size==256)
        var length=43
        for(i in 0 until 146) length=(length+14*(hardware.u(i%20)%177))%177
        val seed=IntArray(80+length) { 0xe5 }
        val state=IntArray(384) { hardware.u(it%20) }
        mix(state,true)
        HiroHardwareAdjust.seed(state,seed,IntArray(128) { parameters.u(it) })
        for(i in state.indices) seed[i%seed.size]=seed[i%seed.size] xor state[i]
        for(i in 0 until 256) {
            val a=seed[(i+seed.size-7%seed.size)%seed.size]
            val b=seed[(i+seed.size-37%seed.size)%seed.size]
            val c=seed[(i+seed.size-177%seed.size)%seed.size]
            seed[i%seed.size]=seed[i%seed.size] xor rot(a,1) xor rot(b,6) xor rot(c,5)
        }
        for(i in seed.indices) seed[i]=(seed[i]-0x92) and 255
        var sum=11
        for(i in 0 until seed.size+172) sum=(sum+34*(((seed[i%seed.size]+0x92) and 255)%41))%41
        val output=IntArray(20+sum) { 0x87 }
        for(i in state.indices) state[i]=(seed[i%seed.size]+0x92) and 255
        mix(state,false)
        HiroHardwareAdjust.mixer(state,output,IntArray(128) { parameters.u(128+it) })
        for(i in state.indices) output[i%output.size]=output[i%output.size] xor state[i]
        fun at(i:Int,d:Int)=((i.toLong()-d) and 0xffffffffL).rem(output.size.toLong()).toInt()
        for(i in 0 until 256) output[i%output.size]=output[i%output.size] xor rot(output[at(i,7)],1) xor rot(output[at(i,37)],6) xor rot(output[at(i,177)],5)
        val bytes=ByteArray(output.size) { output[it].toByte() }
        return try { HiroCrypto.sha1(bytes) } finally { seed.fill(0); state.fill(0); output.fill(0); bytes.fill(0) }
    }
}
