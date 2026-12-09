// SPDX-License-Identifier: AGPL-3.0-only
// Hiro d2c8a1ac spc.py; Kotone ed1618b6 fields.py/tllv.py/generator.py.
// Copyright (c) 2026 WorldObservationLog (Kotone), MIT; full notice in HiroSpc.kt.
// Modified 2026-12-09: Kotlin/JCA, secure unseeded request path only.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer

internal object HiroKotoneTllv {
    private val tags = arrayOf(
        "b18ee16ea50f6c02", "89c90f12204106b2", "1bf7f53f5d5d5a1f", "47aa7ad3440577de",
        "5d81bcbcc7f61703", "67b8fb79ecce1a13", "90ac153dacff0416", "82c2a59e989cd817",
        "19f9d4e5ab7609cb", "abb0256a31843974", "a8f47e43af7e84e8", "eb8efdf2b25ab3a0",
        "c392ec5891efa7d0", "77966de1dc1083ad", "9c02af3253c07fb2", "d43fc6abc596aae7",
        "b349d4809e910687", "3d1a10b8bffac2ec", "71b5595ac1521133",
    ).map { it.toULong(16).toLong() }
    private class Block(val tag: Long, val value: ByteArray, val total: Int)
    private fun byte(): Int = HiroCrypto.random(1)[0].toInt() and 0xff

    private fun gaps(): MutableList<Pair<Int, Int>> {
        var remaining = byte() % 25
        val result = ArrayList<Pair<Int, Int>>()
        if (remaining < 2) return result
        val remainder = byte() % 16
        while (remaining >= 2) {
            val maxBody = remaining - 1
            var blocks = if (remaining <= 3) maxBody else 1 + byte() % maxBody
            if (remaining - 1 - blocks == 1) blocks = maxBody
            result.add(blocks * 16 to (byte() % blocks * 16 + remainder))
            remaining -= 1 + blocks
        }
        return result
    }

    fun build(
        keyUri: String,
        materials: SpcMaterials,
        sessionBlob: ByteArray,
        extBody: ByteArray,
    ): ByteArray {
        val asset = keyUri.toByteArray(Charsets.UTF_8)
        val lengths = intArrayOf(20, 16, asset.size, 8, 4, 4, 16, 88, 64, 8, 8, 16, 8, 40, 16, 16, 16, 112, 21)
        val totals = IntArray(19)
        val gapGeometry = ArrayList<MutableList<Pair<Int, Int>>>(20)
        gapGeometry.add(arrayListOf())
        var beforeReturn = 0
        repeat(19) { index ->
            totals[index] = lengths[index] + 16 - lengths[index] % 16 + 16 * (byte() % 12)
            val specs = gaps()
            if (index == 7) {
                while (beforeReturn + specs.size < 5) {
                    val more = gaps()
                    if (more.isEmpty()) specs.add(32 to (byte() % 16)) else specs.addAll(more)
                }
            }
            gapGeometry.add(specs)
            if (index < 8) beforeReturn += specs.size
        }
        val used = tags.toMutableSet()
        fun decoyTag(): Long {
            while (true) {
                val value = ByteBuffer.wrap(HiroCrypto.random(8)).long
                if (value != 0L && used.add(value)) return value
            }
        }
        val renderedGaps = gapGeometry.map { specs ->
            specs.map { (total, length) -> Block(decoyTag(), HiroCrypto.random(length), total) }
        }
        val pool = renderedGaps.take(9).flatten().map { it.tag }.toMutableList()
        val returnTags = ArrayList<Long>(8)
        returnTags.add(tags[2])
        returnTags.add(tags[3])
        returnTags.add(tags[12])
        repeat(5) {
            val draw = ByteBuffer.wrap(HiroCrypto.random(4)).int.toLong() and 0xffffffffL
            returnTags.add(pool.removeAt((draw % pool.size).toInt()))
        }
        val values = arrayOf(
            HiroCrypto.unhex("000000010000000032f0004966a5c4f800000000"),
            materials.antiReplaySeed.copyOf(),
            asset,
            HiroCrypto.random(8),
            ByteBuffer.allocate(4).putInt(1).array(),
            ByteBuffer.allocate(4).putInt(1).array(),
            ByteBuffer.allocate(16).putLong(1).putLong(10).array(),
            ByteBuffer.allocate(88).putInt(2).putInt(80).put(extBody).array(),
            ByteBuffer.allocate(64).apply { returnTags.forEach { putLong(it) } }.array(),
            HiroCrypto.random(8),
            HiroCrypto.unhex("000000018a447b20"),
            materials.mediaPlayback.copyOf(),
            HiroCrypto.random(8),
            ByteArray(4) + HiroCrypto.random(36),
            HiroCrypto.unhex("0000000000000000000000000000005f"),
            HiroCrypto.unhex("61f568a4799cef9b0000000000000001"),
            materials.r1Integrity.copyOf(),
            sessionBlob.copyOf(),
            materials.r2.copyOf(),
        )
        val length = totals.sum() + 19 * 16 + renderedGaps.sumOf { gap -> gap.sumOf { 16 + it.total } }
        val output = ByteBuffer.allocate(length)
        fun append(block: Block) {
            output.putLong(block.tag).putInt(block.total).putInt(block.value.size).put(block.value)
            val padding = HiroCrypto.random(block.total - block.value.size)
            output.put(padding)
            padding.fill(0)
        }
        try {
            repeat(19) { index ->
                renderedGaps[index].forEach(::append)
                append(Block(tags[index], values[index], totals[index]))
            }
            renderedGaps.last().forEach(::append)
            return output.array()
        } finally {
            values.forEach { it.fill(0) }
            renderedGaps.forEach { gap -> gap.forEach { it.value.fill(0) } }
        }
    }
}
