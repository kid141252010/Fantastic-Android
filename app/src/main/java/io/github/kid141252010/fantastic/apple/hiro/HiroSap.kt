// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf auth/sap*.py.
// Modified 2026-12-09: pure Kotlin Android/store SAP, transient keys with explicit zeroization.
package io.github.kid141252010.fantastic.apple.hiro

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.math.BigInteger

internal class HiroSapSession internal constructor(private val mac:ByteArray,private val blob:ByteArray):AutoCloseable {
    private var closed=false
    @Synchronized fun sign(data:ByteArray):ByteArray {
        hiroCheck(!closed && data.size<=1_048_576,"apple_sap_failed")
        val nonce=HiroCrypto.random(16)
        val digest=MessageDigest.getInstance("SHA-1").run { update(blob); digest(data) }
        val message=digest+ByteArray(12)
        var previous=nonce.copyOf()
        try {
            for(offset in message.indices step 16) {
                val next=HiroCrypto.aesEcbDecrypt(mac,ByteArray(16) { (previous.u(it) xor message.u(offset+it)).toByte() })
                previous.fill(0); previous=next
            }
            return ByteBuffer.allocate(37+blob.size).put(2).put(nonce).put(previous).putInt(blob.size).put(blob).array()
        } finally { nonce.fill(0); digest.fill(0); message.fill(0); previous.fill(0) }
    }
    @Synchronized override fun close() { closed=true; mac.fill(0); blob.fill(0) }
}
internal object HiroSap {
    private const val DIAG="apple_sap_failed"
    fun open(http:HiroHttp,profile:HiroDeviceProfile,bag:Map<String,Any?>):HiroSapSession {
        try {
            val headers=mapOf("User-Agent" to HiroProvisioning.STORE_USER_AGENT,"Content-Type" to "application/x-apple-plist",
                "Accept-Language" to "en-US","X-Apple-AMD-M" to profile.machineIdHeader(),"X-Apple-AMD" to profile.otpHeader(),
                "X-Apple-Store-Front" to profile.storefront)
            val certResponse=http.request(hiroAppleUrl(bag["sign-sap-setup-cert"],DIAG),headers=headers,maxBytes=1_048_576)
            val cert=certResponse.useBody {
                hiroCheck(certResponse.status==200,DIAG)
                hiroBinary(HiroPlist.decode(it),"sign-sap-setup-cert",DIAG)
            }
            try {
                val setup=HiroSapHandshake(cert)
                try {
                    val body=HiroPlist.encode(mapOf("sign-sap-setup-buffer" to setup.request))
                    val response=try { http.request(hiroAppleUrl(bag["sign-sap-setup"],DIAG),body,headers,"POST",1_048_576) }
                    finally { body.fill(0) }
                    val reply=response.useBody {
                        hiroCheck(response.status==200,DIAG)
                        hiroBinary(HiroPlist.decode(it),"sign-sap-setup-buffer",DIAG)
                    }
                    return try { setup.finish(reply) } finally { reply.fill(0) }
                } finally { setup.close() }
            } finally { cert.fill(0) }
        } catch(e:HiroError) {
            if(e.diagnostic=="apple_login_cancelled") throw e
            throw HiroError(DIAG,e.httpStatus)
        } catch(e:java.util.concurrent.CancellationException) { throw e }
        catch(_:Exception) { throw HiroError(DIAG) }
    }
}
private class HiroSapHandshake(certificate:ByteArray):AutoCloseable {
    private val entropy=HiroCrypto.random(104)
    private val loader=entropy.copyOfRange(56,72)
    private val nonce=entropy.copyOfRange(72,88)
    private val profileEntropy=HiroCrypto.random(33)
    private val profile=profileEntropy.copyOfRange(0,16+profileEntropy.u(32)%17)
    val request:ByteArray
    init {
        val temporary=ArrayList<ByteArray>()
        var complete=false
        fun keep(bytes:ByteArray):ByteArray { temporary.add(bytes); return bytes }
        try {
            val r=HiroReader(certificate)
            hiroCheck(r.byte()==1,"apple_sap_failed")
            val count=r.byte()
            hiroCheck(count in 1..8,"apple_sap_failed")
            var leaf:ByteArray=byteArrayOf()
            repeat(count) { val size=r.word(); hiroCheck(size>0,"apple_sap_failed"); leaf=keep(r.bytes(size)) }
            val cert=CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(leaf)) as X509Certificate
            val publicKey=cert.publicKey as? RSAPublicKey ?: throw HiroError("apple_sap_failed")
            hiroCheck(publicKey.modulus.bitLength()==2048 && publicKey.publicExponent==BigInteger.valueOf(65537),"apple_sap_failed")
            val rawSerial=cert.serialNumber.toByteArray().let { if(it.size>1 && it[0]==0.toByte()) it.copyOfRange(1,it.size) else it }
            val serial=if(rawSerial.size<8) ByteArray(8-rawSerial.size)+rawSerial else rawSerial
            val rsaSeed=keep(entropy.copyOfRange(0,36))
            val rsa=keep(HiroCrypto.rsaOaepEncrypt(publicKey,rsaSeed))
            hiroCheck(rsa.size==256,"apple_sap_failed")
            val plain=keep(ByteBuffer.allocate(48).put(2).putInt(66).put(loader).put(nonce).put(HiroAuthTables.padding).array())
            val aesKey=keep(entropy.copyOfRange(0,16))
            val aesIv=keep(entropy.copyOfRange(88,104))
            val encrypted=keep(HiroCrypto.aesCbcEncrypt(aesKey,aesIv,plain))
            val macSeed=keep(entropy.copyOfRange(16,36))
            val authentication=keep(HiroCrypto.hmacSha1(macSeed,encrypted))
            request=ByteBuffer.allocate(354).put(1).put(8).put(serial,0,8).put(rsa).put(entropy,88,16).putInt(48).put(encrypted).put(authentication).array()
            complete=true
        } finally {
            temporary.forEach { it.fill(0) }
            entropy.fill(0)
            profileEntropy.fill(0)
            if(!complete) { loader.fill(0); nonce.fill(0); profile.fill(0) }
        }
    }
    fun finish(reply:ByteArray):HiroSapSession {
        hiroCheck(reply.size==1428 && reply.u(0)==2 && reply.u(17)==0 && reply.u(18)==0 && reply.u(19)==4 && reply.u(20)==0xe0,"apple_sap_failed")
        val encoded=reply.copyOfRange(21,1269)
        val iv=reply.copyOfRange(1,17)
        val logical=try { HiroSapKeys.decodeMaterial(encoded,loader,iv) } finally { encoded.fill(0); iv.fill(0) }
        val decoded=ByteArray(logical.size) { (logical.u(it) xor HiroAuthTables.decoder.u(32+it%16)).toByte() }
        val r=HiroReader(decoded)
        val small=ArrayList<ByteArray>(3)
        val large=ArrayList<ByteArray>(2)
        var nonceEcho:ByteArray?=null
        var profileHead:ByteArray?=null
        var encryptedProfile:ByteArray?=null
        var ownedMac:ByteArray?=null
        var ownedBlob:ByteArray?=null
        try {
            fun field(size:Int):ByteArray { hiroCheck(r.word()==size,"apple_sap_failed"); return r.bytes(size) }
            repeat(3) { small.add(field(16)) }
            repeat(2) { large.add(field(576)) }
            val echo=field(16)
            nonceEcho=echo
            hiroCheck(MessageDigest.isEqual(echo,nonce),"apple_sap_failed")
            while(r.cursor<r.data.size) hiroCheck(r.byte()==0,"apple_sap_failed")
            val mac=HiroSapKeys.macKey(large[1])
            ownedMac=mac
            val certificate=ByteArray(256) { HiroAuthTables.pattern[it%HiroAuthTables.pattern.size] }
            val profileHeadBytes=profile.copyOfRange(0,16)
            profileHead=profileHeadBytes
            val encryptedProfileBytes=HiroCrypto.aesEcbEncrypt(small[2],profileHeadBytes)
            encryptedProfile=encryptedProfileBytes
            val blob=ByteBuffer.allocate((432+profile.size+15) and -16)
            blob.put(3).putInt(66).putInt(certificate.size).put(certificate).putInt(profile.size)
                .put(encryptedProfileBytes).put(profile,16,profile.size-16).putInt(159).put(reply,1269,159)
            val blobBytes=blob.array()
            ownedBlob=blobBytes
            val result=HiroSapSession(mac,blobBytes)
            ownedMac=null
            ownedBlob=null
            return result
        } finally {
            logical.fill(0)
            r.data.fill(0)
            small.forEach { it.fill(0) }
            large.forEach { it.fill(0) }
            nonceEcho?.fill(0)
            profileHead?.fill(0)
            encryptedProfile?.fill(0)
            ownedMac?.fill(0)
            ownedBlob?.fill(0)
        }
    }
    override fun close() { entropy.fill(0); loader.fill(0); nonce.fill(0); profile.fill(0); profileEntropy.fill(0); request.fill(0) }
}
private object HiroSapKeys {
    private fun stream(input:ByteArray,inverse:Boolean):ByteArray {
        var a=HiroAuthTables.streamInitial[0]; var b=HiroAuthTables.streamInitial[1]
        var c=HiroAuthTables.streamInitial[2]; var d=HiroAuthTables.streamInitial[3]
        val coefficients=HiroAuthTables.streamCoefficients
        return ByteArray(input.size) { i ->
            val value=if(inverse) input.u(i) xor (a and 255) else input.u(i)
            val mixed=a+value*coefficients[0]+coefficients[1]
            val reduced=mixed xor (((mixed.toLong() and 0xffffffffL)%257).toInt())
            val combined=reduced+b-c
            val feedback=(combined xor d)+coefficients[2]
            val first=(b+feedback+c-(d xor feedback)) xor coefficients[3]
            val out=if(inverse) value else value xor (a and 255)
            a=first; b=(b+feedback) xor first; c=(c xor feedback)-first; d=(d xor feedback)-first
            out.toByte()
        }
    }
    fun decodeMaterial(encoded:ByteArray,key:ByteArray,iv:ByteArray):ByteArray {
        val unmasked=ByteArray(encoded.size) { (encoded.u(it) xor HiroAuthTables.materialMask.u(it%16)).toByte() }
        val staged=stream(unmasked,false)
        val inner=stream(staged,true)
        val cipher=ByteArray(inner.size) { (inner.u(it) xor HiroAuthTables.decoder.u(it%16)).toByte() }
        val plain=HiroCrypto.aesCbcDecrypt(key,iv,cipher)
        try { return ByteArray(plain.size) { (plain.u(it) xor HiroAuthTables.decoder.u(16+it%16)).toByte() } }
        finally { unmasked.fill(0); staged.fill(0); inner.fill(0); cipher.fill(0); plain.fill(0); encoded.fill(0) }
    }
    private fun mixColumn(a:IntArray):IntArray = IntArray(4) { row ->
        HiroAesSchedule.multiply(a[row],2) xor HiroAesSchedule.multiply(a[(row+1)%4],3) xor a[(row+2)%4] xor a[(row+3)%4]
    }
    fun macKey(field:ByteArray):ByteArray {
        hiroCheck(field.size==576,"apple_sap_failed")
        val t=HiroAuthTables
        val constants=t.decoder
        val program=Array(16) { IntArray(11) }
        for(index in 0 until 44) {
            val source=if(index<32) 224+index else 192+index-32
            val value=field.u(source) xor field.u(48+index%16)
            for(digit in 0..3) program[4*(index%4)+digit][index/4]=t.widths.u((value%t.divisors.u((index/16)*4+digit)) and 3)
        }
        val seed=(field.u(193) xor field.u(49)) and 15
        for(column in 0 until 11) {
            var cost=program.sumOf { it[column] }
            var row=seed
            while(cost>32) { cost-=program[row][column]-1; program[row][column]=1; row=(row+5) and 15 }
        }
        val pool=ByteArray(576)
        for(stage in 0 until 9) {
            var cursor=0
            for(row in 0 until 16) {
                val width=program[row][stage+1]
                var value=0x66
                for(byte in 0 until width) {
                    value=value xor field.u(t.pairSources[stage]+cursor+byte)
                    value=value xor constants.u(596+256*stage+16*row+((cursor+byte) and 15))
                }
                pool[t.outputs[stage]+2*t.permutation.u(row)+1]=value.toByte()
                cursor+=width
            }
        }
        val words=ByteArray(144)
        for(round in 0 until 9) for(word in 0..3) for(byte in 0..3) {
            words[16*round+4*word+byte]=(field.u(t.sources[round*4+word]+byte) xor field.u(208+4*((round+word)%4)+byte) xor constants.u(48+byte)).toByte()
        }
        val observed=List(8) { round ->
            val base=52+68*round
            val transformed=IntArray(4) { byte -> hiroLinear(constants.copyOfRange(base+8*byte,base+8*byte+8),words.u(16*(8-round)+4+byte)) }
            val mixed=mixColumn(transformed)
            for(byte in 0..3) mixed[byte]=mixed[byte] xor constants.u(base+64+byte)
            for(j in 0..3) {
                val address=t.offsets[round]+2*t.pairs.u(j)
                val total=(pool.u(address)+pool.u(address+1)) and 255
                mixed[t.rows.u(j)]=mixed[t.rows.u(j)] xor hiroLinear(constants.copyOfRange(base+32+8*j,base+40+8*j),total)
            }
            ByteArray(4) { mixed[it].toByte() }
        }
        try { return recoverObserved(observed) } finally { words.fill(0); pool.fill(0); observed.forEach { it.fill(0) }; program.forEach { it.fill(0) } }
    }
    private fun recoverObserved(observed:List<ByteArray>):ByteArray {
        val t=HiroAuthTables
        val second=Array(10) { ByteArray(4) }
        for(i in observed.indices) second[9-i]=observed[i]
        val first=Array(16) { ByteArray(4) }
        for(round in 3..9) first[round]=hiroXor(second[round],second[round-1])
        fun last(round:Int):ByteArray {
            val difference=hiroXor(first[round+1],first[round])
            return byteArrayOf(t.inverseSbox[difference.u(3)],t.inverseSbox[difference.u(0) xor t.rcon.u(round+1)],t.inverseSbox[difference.u(1)],t.inverseSbox[difference.u(2)])
        }
        val last3=last(3); val last4=last(4)
        val initial=first[4]+second[4]+hiroXor(last4,last3)+last4
        val key=HiroAesSchedule.reverse(initial,4)
        val schedule=HiroAesSchedule.expand(key)
        try {
            hiroCheck(observed.indices.all { MessageDigest.isEqual(observed[it],schedule[9-it].copyOfRange(4,8)) },"apple_sap_failed")
            return key
        } catch(e:Exception) { key.fill(0); throw e }
        finally { schedule.forEach { it.fill(0) }; first.forEach { it.fill(0) }; last3.fill(0); last4.fill(0); initial.fill(0) }
    }
}
