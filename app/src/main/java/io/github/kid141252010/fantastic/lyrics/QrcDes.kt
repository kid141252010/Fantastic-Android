/*
 * QrcDes.kt —— 位级三重 DES 解密（QRC 歌词密文用）
 *
 * 出处与许可：
 *   本文件是位级三重 DES 实现的 Kotlin 移植版，与参考实现逐位等价。
 *   参考实现移植自 LDDC 项目（https://github.com/chenmozhijin/LDDC）的位级 DES 实现，
 *   经 SPlayer-Next（AGPL-3.0）中转为 TypeScript 版本，本仓库再由该 TypeScript 版本移植为 Kotlin。
 *   LDDC 采用 GPL-3.0，SPlayer-Next 与本仓库均采用 AGPL-3.0-only，许可兼容。
 *   本仓库许可：AGPL-3.0-only（见仓库根目录 LICENSE）。
 *
 * 与标准 DES 的差异（因此不能用标准 DESede 库替代）：
 *   1. S-box 有两处与标准 DES 不同：S2 第 24 项（0 起始下标 23）为 15，标准为 14；
 *      S4 第 54 项（0 起始下标 53）为 10，标准为 1。
 *   2. 轮密钥压缩置换的 D 半部分使用 1 起始下标（keyCompression[j] - 27），
 *      与标准 PC-2 的 D 半部分整体相差一位；其中下标 28 越界，恒读为 0。
 *   3. 块与密钥的字节序采用「每 4 字节一组、组内字节倒序」的约定。
 *      换算到标准大端坐标系后，初始置换、逆置换、E 扩展、P 置换、密钥初始置换
 *      与标准 DES 逐项一致，输出字节同样按该约定倒序写出。
 *   其余结构（16 轮轮函数、三重 EDE 的密钥顺序）为标准 DES 结构。
 */
package io.github.kid141252010.fantastic.lyrics

/**
 * 位级三重 DES 解密。
 *
 * 逐位等价于参考实现：按 8 字节分块，每块做 D(k3) → E(k2) → D(k1) 的三重 EDE。
 *
 * 非 8 字节对齐输入的处理与参考实现一致：
 * 参考实现用 `slice(i, i + 8)` 取块，最后一块可能不足 8 字节；此时块内越界字节按 0 读取，
 * 该块仍完整输出 8 字节。因此返回长度恒为 `ceil(encrypted.size / 8) * 8`，空输入返回空数组。
 *
 * 密钥按 24 字节使用（每 8 字节一段）；越界字节同样按 0 读取。
 *
 * @param encrypted 密文字节
 * @param key 24 字节密钥
 * @return 解密后的字节，长度为 8 的整数倍
 */
internal object QrcDes {

    private const val ENCRYPT = 1
    private const val DECRYPT = 0

    /** 28 位半密钥的掩码：保留高 28 位，清掉低 4 位。 */
    private const val HALF_KEY_MASK = -16 // 0xFFFFFFF0

    /** 每轮左移位数。 */
    private val KEY_RND_SHIFT = intArrayOf(
        1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1,
    )

    /** 密钥初始置换的 C 半部分，值为块内位下标（0..63）。 */
    private val KEY_PERM_C = intArrayOf(
        56, 48, 40, 32, 24, 16, 8,
        0, 57, 49, 41, 33, 25, 17,
        9, 1, 58, 50, 42, 34, 26,
        18, 10, 2, 59, 51, 43, 35,
    )

    /** 密钥初始置换的 D 半部分，值为块内位下标（0..63）。 */
    private val KEY_PERM_D = intArrayOf(
        62, 54, 46, 38, 30, 22, 14,
        6, 61, 53, 45, 37, 29, 21,
        13, 5, 60, 52, 44, 36, 28,
        20, 12, 4, 27, 19, 11, 3,
    )

    /** 轮密钥压缩置换：前 24 项取 C 半部分，后 24 项减去 27 后取 D 半部分。 */
    private val KEY_COMPRESSION = intArrayOf(
        13, 16, 10, 23, 0, 4, 2, 27,
        14, 5, 20, 9, 22, 18, 11, 3,
        25, 7, 15, 6, 26, 19, 12, 1,
        40, 51, 30, 36, 46, 54, 29, 39,
        50, 44, 32, 47, 43, 48, 38, 55,
        33, 52, 45, 41, 49, 35, 28, 31,
    )

    /** 初始置换：IP_SRC[输出位] = 输入块内位下标（0..63）。 */
    private val IP_SRC = intArrayOf(
        7, 15, 23, 31, 39, 47, 55, 63,
        5, 13, 21, 29, 37, 45, 53, 61,
        3, 11, 19, 27, 35, 43, 51, 59,
        1, 9, 17, 25, 33, 41, 49, 57,
        6, 14, 22, 30, 38, 46, 54, 62,
        4, 12, 20, 28, 36, 44, 52, 60,
        2, 10, 18, 26, 34, 42, 50, 58,
        0, 8, 16, 24, 32, 40, 48, 56,
    )

    /** 逆置换：下标为 输出字节 * 8 + 输出字节内位，值为来源字（0 = s0，1 = s1）。 */
    private val FIN_WORD = intArrayOf(
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 1, 0, 1,
    )

    /** 逆置换：与 [FIN_WORD] 同下标，值为来源字内的位下标（LSB 计数）。 */
    private val FIN_BIT = intArrayOf(
        3, 3, 11, 11, 19, 19, 27, 27,
        2, 2, 10, 10, 18, 18, 26, 26,
        1, 1, 9, 9, 17, 17, 25, 25,
        0, 0, 8, 8, 16, 16, 24, 24,
        7, 7, 15, 15, 23, 23, 31, 31,
        6, 6, 14, 14, 22, 22, 30, 30,
        5, 5, 13, 13, 21, 21, 29, 29,
        4, 4, 12, 12, 20, 20, 28, 28,
    )

    /** E 扩展：E_SRC[展开位] = 状态字内的位下标（LSB 计数）。 */
    private val E_SRC = intArrayOf(
        0, 31, 30, 29, 28, 27, 28, 27,
        26, 25, 24, 23, 24, 23, 22, 21,
        20, 19, 20, 19, 18, 17, 16, 15,
        16, 15, 14, 13, 12, 11, 12, 11,
        10, 9, 8, 7, 8, 7, 6, 5,
        4, 3, 4, 3, 2, 1, 0, 31,
    )

    /** P 置换：P_SRC[输出位] = 输入字内的位下标（LSB 计数）。 */
    private val P_SRC = intArrayOf(
        7, 28, 21, 10, 26, 2, 19, 13,
        23, 29, 5, 0, 18, 8, 24, 30,
        22, 1, 14, 27, 6, 9, 17, 31,
        15, 4, 20, 3, 11, 12, 25, 16,
    )

    /**
     * S-box，8 组 × 64 项。下标由 [sboxBit] 生成（行 = 高位与低位组合，列 = 中间 4 位）。
     * 与标准 DES 的 S-box 不同，不可替换。
     */
    private val SBOX = arrayOf(
        // S1
        intArrayOf(
            14, 4, 13, 1, 2, 15, 11, 8,
            3, 10, 6, 12, 5, 9, 0, 7,
            0, 15, 7, 4, 14, 2, 13, 1,
            10, 6, 12, 11, 9, 5, 3, 8,
            4, 1, 14, 8, 13, 6, 2, 11,
            15, 12, 9, 7, 3, 10, 5, 0,
            15, 12, 8, 2, 4, 9, 1, 7,
            5, 11, 3, 14, 10, 0, 6, 13,
        ),
        // S2
        intArrayOf(
            15, 1, 8, 14, 6, 11, 3, 4,
            9, 7, 2, 13, 12, 0, 5, 10,
            3, 13, 4, 7, 15, 2, 8, 15,
            12, 0, 1, 10, 6, 9, 11, 5,
            0, 14, 7, 11, 10, 4, 13, 1,
            5, 8, 12, 6, 9, 3, 2, 15,
            13, 8, 10, 1, 3, 15, 4, 2,
            11, 6, 7, 12, 0, 5, 14, 9,
        ),
        // S3
        intArrayOf(
            10, 0, 9, 14, 6, 3, 15, 5,
            1, 13, 12, 7, 11, 4, 2, 8,
            13, 7, 0, 9, 3, 4, 6, 10,
            2, 8, 5, 14, 12, 11, 15, 1,
            13, 6, 4, 9, 8, 15, 3, 0,
            11, 1, 2, 12, 5, 10, 14, 7,
            1, 10, 13, 0, 6, 9, 8, 7,
            4, 15, 14, 3, 11, 5, 2, 12,
        ),
        // S4
        intArrayOf(
            7, 13, 14, 3, 0, 6, 9, 10,
            1, 2, 8, 5, 11, 12, 4, 15,
            13, 8, 11, 5, 6, 15, 0, 3,
            4, 7, 2, 12, 1, 10, 14, 9,
            10, 6, 9, 0, 12, 11, 7, 13,
            15, 1, 3, 14, 5, 2, 8, 4,
            3, 15, 0, 6, 10, 10, 13, 8,
            9, 4, 5, 11, 12, 7, 2, 14,
        ),
        // S5
        intArrayOf(
            2, 12, 4, 1, 7, 10, 11, 6,
            8, 5, 3, 15, 13, 0, 14, 9,
            14, 11, 2, 12, 4, 7, 13, 1,
            5, 0, 15, 10, 3, 9, 8, 6,
            4, 2, 1, 11, 10, 13, 7, 8,
            15, 9, 12, 5, 6, 3, 0, 14,
            11, 8, 12, 7, 1, 14, 2, 13,
            6, 15, 0, 9, 10, 4, 5, 3,
        ),
        // S6
        intArrayOf(
            12, 1, 10, 15, 9, 2, 6, 8,
            0, 13, 3, 4, 14, 7, 5, 11,
            10, 15, 4, 2, 7, 12, 9, 5,
            6, 1, 13, 14, 0, 11, 3, 8,
            9, 14, 15, 5, 2, 8, 12, 3,
            7, 0, 4, 10, 1, 13, 11, 6,
            4, 3, 2, 12, 9, 5, 15, 10,
            11, 14, 1, 7, 6, 0, 8, 13,
        ),
        // S7
        intArrayOf(
            4, 11, 2, 14, 15, 0, 8, 13,
            3, 12, 9, 7, 5, 10, 6, 1,
            13, 0, 11, 7, 4, 9, 1, 10,
            14, 3, 5, 12, 2, 15, 8, 6,
            1, 4, 11, 13, 12, 3, 7, 14,
            10, 15, 6, 8, 0, 5, 9, 2,
            6, 11, 13, 8, 1, 4, 10, 7,
            9, 5, 0, 15, 14, 2, 3, 12,
        ),
        // S8
        intArrayOf(
            13, 2, 8, 4, 6, 15, 11, 1,
            10, 9, 3, 14, 5, 0, 12, 7,
            1, 15, 13, 8, 10, 3, 7, 4,
            12, 5, 6, 11, 0, 14, 9, 2,
            7, 11, 4, 1, 9, 12, 14, 2,
            0, 6, 10, 13, 15, 3, 5, 8,
            2, 1, 14, 7, 4, 10, 8, 13,
            15, 12, 9, 0, 3, 5, 6, 11,
        )
    )

    /**
     * 解密入口：按 8 字节分块做三重 DES 解密。
     *
     * @param encrypted 密文字节
     * @param key 24 字节密钥
     * @return 解密后的字节，长度为 8 的整数倍
     */
    fun decrypt(encrypted: ByteArray, key: ByteArray): ByteArray {
        val schedule = tripleDesKeySetup(key)
        val blockCount = (encrypted.size + 7) / 8
        val result = ByteArray(blockCount * 8)
        var i = 0
        while (i < encrypted.size) {
            val block = tripleDesCrypt(encrypted, i, schedule)
            block.copyInto(result, i, 0, 8)
            i += 8
        }
        return result
    }

    /** 解密方向的三重 EDE 密钥编排：k3 解密 → k2 加密 → k1 解密。 */
    private fun tripleDesKeySetup(key: ByteArray): Array<Array<IntArray>> = arrayOf(
        keySchedule(key, 16, DECRYPT),
        keySchedule(key, 8, ENCRYPT),
        keySchedule(key, 0, DECRYPT),
    )

    private fun tripleDesCrypt(data: ByteArray, offset: Int, schedule: Array<Array<IntArray>>): ByteArray {
        var current = crypt(data, offset, schedule[0])
        current = crypt(current, 0, schedule[1])
        current = crypt(current, 0, schedule[2])
        return current
    }

    private fun crypt(data: ByteArray, offset: Int, key: Array<IntArray>): ByteArray {
        // 初始置换：把块内各位按 IP_SRC 散到 s0（高 32 位）与 s1（低 32 位）。
        var s0 = 0
        var s1 = 0
        for (pos in 0 until 64) {
            if (bitnum(data, offset, IP_SRC[pos]) == 0) continue
            if (pos < 32) s0 = s0 or (1 shl pos) else s1 = s1 or (1 shl (pos - 32))
        }

        // 16 轮：前 15 轮交换，最后一轮只更新 s0，等价于标准 DES 的输出前置交换。
        for (idx in 0 until 15) {
            val previousS1 = s1
            s1 = f(s1, key[idx]) xor s0
            s0 = previousS1
        }
        s0 = f(s1, key[15]) xor s0

        // 逆置换：把 (s0, s1) 的各位按 FIN_WORD / FIN_BIT 写回 8 个输出字节。
        val out = ByteArray(8)
        for (k in 0 until 8) {
            var v = 0
            for (c in 0 until 8) {
                val index = k * 8 + c
                val source = if (FIN_WORD[index] == 0) s0 else s1
                if (((source ushr FIN_BIT[index]) and 1) != 0) v = v or (1 shl c)
            }
            out[k] = v.toByte()
        }
        return out
    }

    private fun f(state: Int, key: IntArray): Int {
        val lrg = IntArray(6)
        for (e in 0 until 48) {
            if (((state ushr E_SRC[e]) and 1) != 0) {
                lrg[e / 8] = lrg[e / 8] or (1 shl (7 - (e % 8)))
            }
        }
        for (i in 0 until 6) lrg[i] = lrg[i] xor key[i]

        var substituted = 0
        substituted = substituted or (SBOX[0][sboxBit(lrg[0] ushr 2)] shl 28)
        substituted = substituted or (SBOX[1][sboxBit(((lrg[0] and 0x03) shl 4) or (lrg[1] ushr 4))] shl 24)
        substituted = substituted or (SBOX[2][sboxBit(((lrg[1] and 0x0f) shl 2) or (lrg[2] ushr 6))] shl 20)
        substituted = substituted or (SBOX[3][sboxBit(lrg[2] and 0x3f)] shl 16)
        substituted = substituted or (SBOX[4][sboxBit(lrg[3] ushr 2)] shl 12)
        substituted = substituted or (SBOX[5][sboxBit(((lrg[3] and 0x03) shl 4) or (lrg[4] ushr 4))] shl 8)
        substituted = substituted or (SBOX[6][sboxBit(((lrg[4] and 0x0f) shl 2) or (lrg[5] ushr 6))] shl 4)
        substituted = substituted or SBOX[7][sboxBit(lrg[5] and 0x3f)]

        var result = 0
        for (c in 0 until 32) {
            if (((substituted ushr P_SRC[c]) and 1) != 0) result = result or (1 shl c)
        }
        return result
    }

    private fun sboxBit(a: Int): Int = (a and 32) or ((a and 31) shr 1) or ((a and 1) shl 4)

    private fun keySchedule(key: ByteArray, offset: Int, mode: Int): Array<IntArray> {
        val schedule = Array(16) { IntArray(6) }

        var c = 0
        var d = 0
        for (i in 0 until 28) {
            if (bitnum(key, offset, KEY_PERM_C[i]) != 0) c = c or (1 shl (31 - i))
            if (bitnum(key, offset, KEY_PERM_D[i]) != 0) d = d or (1 shl (31 - i))
        }

        for (i in 0 until 16) {
            val shift = KEY_RND_SHIFT[i]
            c = ((c shl shift) or (c ushr (28 - shift))) and HALF_KEY_MASK
            d = ((d shl shift) or (d ushr (28 - shift))) and HALF_KEY_MASK

            val target = if (mode == DECRYPT) 15 - i else i
            for (j in 0 until 6) schedule[target][j] = 0

            for (j in 0 until 24) {
                if (((c ushr (31 - KEY_COMPRESSION[j])) and 1) != 0) {
                    schedule[target][j / 8] = schedule[target][j / 8] or (1 shl (7 - (j % 8)))
                }
            }
            for (j in 24 until 48) {
                if (((d ushr (31 - (KEY_COMPRESSION[j] - 27))) and 1) != 0) {
                    schedule[target][j / 8] = schedule[target][j / 8] or (1 shl (7 - (j % 8)))
                }
            }
        }
        return schedule
    }

    /**
     * 读取块内第 [b] 位（0..63）。
     * 块内位编号采用「每 4 字节一组、组内字节倒序」：字节下标 = b / 32 * 4 + 3 - (b % 32) / 8，
     * 字节内位 = 7 - b % 8（MSB 为 7）。越界字节按 0 读取，与参考实现一致。
     */
    private fun bitnum(data: ByteArray, offset: Int, b: Int): Int {
        val byteIndex = (b / 32) * 4 + 3 - ((b % 32) / 8)
        val index = offset + byteIndex
        if (index < 0 || index >= data.size) return 0
        return ((data[index].toInt() and 0xff) ushr (7 - (b % 8))) and 1
    }
}
