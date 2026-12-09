#!/usr/bin/env python3
"""Emit the pinned Kotone GUID transform as literal Kotlin; build-time tool only.
SPDX-License-Identifier: MIT
Copyright (c) 2026 WorldObservationLog
Modified for Fantastic-Android, 2026-12-09.
Usage: python tools/generate_hiro_guid.py /path/to/Kotone/kotone/_guid_f1.py > HiroGuidF1.kt
The emitted Kotlin is checked in; Android/Gradle never executes this generator.
"""
import ast
import sys
from pathlib import Path

OPS = {ast.Add: '+', ast.Sub: '-', ast.Mult: '*', ast.Mod: '%', ast.BitAnd: 'and', ast.BitOr: 'or', ast.BitXor: 'xor', ast.LShift: 'shl', ast.RShift: 'shr'}

def expr(node):
    if isinstance(node, ast.Constant) and isinstance(node.value, int):
        return hex(node.value) + 'uL'
    if isinstance(node, ast.Name):
        return 'V[' + node.id[1:] + ']' if node.id.startswith('v') and node.id[1:].isdigit() else node.id
    if isinstance(node, ast.Subscript):
        if isinstance(node.value, ast.Name) and node.value.id == 'T':
            return f'T[{ast.literal_eval(node.slice) + 1024}]'
        return f'{expr(node.value)}[({expr(node.slice)}).toInt()]'
    if isinstance(node, ast.BinOp):
        left, right = expr(node.left), expr(node.right)
        if isinstance(node.op, (ast.LShift, ast.RShift)):
            right = f'({right}).toInt()'
        return f'({left} {OPS[type(node.op)]} {right})'
    if isinstance(node, ast.UnaryOp):
        value = expr(node.operand)
        if isinstance(node.op, ast.Invert):
            return f'({value}).inv()'
        if isinstance(node.op, ast.USub):
            return f'(0uL - {value})'
    if isinstance(node, ast.IfExp):
        return f'(if ({expr(node.test)}) {expr(node.body)} else {expr(node.orelse)})'
    if isinstance(node, ast.Compare) and len(node.ops) == 1:
        op = {ast.Eq: '==', ast.NotEq: '!=', ast.Lt: '<'}[type(node.ops[0])]
        return f'({expr(node.left)} {op} {expr(node.comparators[0])})'
    raise ValueError(ast.dump(node))

HEADER = '/* SPDX-License-Identifier: MIT\n * Copyright (c) 2026 WorldObservationLog\n * Kotone _guid_f1.py @ ed1618b640e09cccba9c447673118d2ca8119ea2.\n * Modified for Fantastic-Android: generated literal Kotlin unsigned arithmetic, 2026-12-09.\n * MIT permission and warranty notice: assets/licenses/kotone-mit.txt.\n * Generated straight-line bodies preserve upstream statement order and 64-bit masks.\n */\n@file:OptIn(ExperimentalUnsignedTypes::class)\n@file:Suppress("UNUSED_PARAMETER")\npackage io.github.kid141252010.fantastic.apple.hiro\n\ninternal object HiroGuidF1 {\n    private fun rol(x: ULong, r: Int): ULong = ((x shl r) or (x shr (8-r))) and 255uL\n    private fun ror(x: ULong, r: Int): ULong = ((x shr r) or (x shl (8-r))) and 255uL\n    private fun bytes(hex: String): ULongArray = HiroCrypto.unhex(hex).let { data -> ULongArray(data.size) { data[it].toUByte().toULong() } }\n    private fun mix(input: ULongArray, mask: ULong): ULongArray {\n        val b = ULongArray(328) { input[it % input.size] }\n        for (i in 0 until 1312) {\n            val j = i % 328\n            val a = rol(b[(j+315)%328],3)\n            val c = rol(b[(j+271)%328],5)\n            val d = ror(b[(j+173)%328],1)\n            b[j] = ((a xor b[j]) + c - d) and 255uL\n        }\n        for (i in b.indices) b[i] = b[i] xor mask\n        return b\n    }\n    private fun absorb(out: ULongArray, s: ULongArray, k: ULongArray, b: ULongArray, mask: ULong) {\n        for (a in arrayOf(s,k,b)) for (i in a.indices) out[i % out.size] = out[i % out.size] xor (a[i] xor mask)\n    }\n    fun digest(androidId: String): ByteArray {\n        require(androidId.matches(Regex("[0-9a-f]{16}")))\n        val aid = androidId.toByteArray(Charsets.US_ASCII).let { data -> ULongArray(data.size) { data[it].toUByte().toULong() } }\n        var sum = 0\n        for (i in 0 until 371) sum += aid[i % aid.size].toInt()\n        val n = 80 + Math.floorMod(5-sum,121)\n        val b1 = mix(aid,0x54uL)\n        val k1 = bytes(K1_INIT)\n        val s1 = ULongArray(64)\n        val t1 = ULongArray(2048)\n        val m = ULongArray(n) { 0x72uL }\n        c1sl1(b1,k1,s1,t1,m,n.toULong(),ULongArray(0))\n        c1sl2(b1,k1,s1,t1,m,n.toULong(),ULongArray(0))\n        absorb(m,s1,k1,b1,0x54uL)\n        for (i in m.indices) m[i] = m[i] xor 0x47uL\n        for (i in 0 until 256) {\n            val j = i % n\n            m[j] = m[j] xor rol(m[(i+n-(7%n))%n],1) xor rol(m[(i+n-(37%n))%n],6) xor rol(m[(i+n-(177%n))%n],5)\n        }\n        val b2 = mix(m,0x47uL)\n        val k2 = bytes(K2_INIT)\n        val s2 = ULongArray(64)\n        val t2 = ULongArray(2048)\n        val out = ULongArray(20) { 0xc5uL }\n        c2sl1(b2,k2,s2,t2,m,n.toULong(),out)\n        c2sl2(b2,k2,s2,t2,m,n.toULong(),out)\n        absorb(out,s2,k2,b2,0x47uL)\n        for (i in 0 until 256) {\n            val j = i % 20\n            val c = 20L + i\n            out[j] = out[j] xor rol(out[((c-7) and 0xffffffffL).rem(20).toInt()],1) xor\n                rol(out[((c-37) and 0xffffffffL).rem(20).toInt()],6) xor rol(out[((c-177) and 0xffffffffL).rem(20).toInt()],5)\n        }\n        return ByteArray(20) { out[it].toByte() }\n    }\n'

def generate(source):
    tree = ast.parse(Path(source).read_text(encoding='utf-8'))
    names = ('_c1_sl1', '_c1_sl2', '_c2_sl1', '_c2_sl2')
    steps = [node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name in names]
    if tuple(node.name for node in steps) != names:
        raise ValueError('Unsupported GUID source layout')
    result = [HEADER]
    for node in tree.body:
        if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name) and node.targets[0].id in ('K1_INIT', 'TBL1', 'K2_INIT', 'TBL2'):
            value = ast.literal_eval(node.value.args[0])
            if node.targets[0].id.startswith('TBL'):
                result.append(f'    private val {node.targets[0].id} = bytes("{value}")\n')
            else:
                result.append(f'    private const val {node.targets[0].id} = "{value}"\n')
    signature = 'B: ULongArray, K: ULongArray, S: ULongArray, T: ULongArray, M: ULongArray, N: ULong, out: ULongArray'
    for fn in steps:
        name = fn.name.replace('_', '')
        chunks = [fn.body[i:i+140] for i in range(0, len(fn.body), 140)]
        maximum = max(int(node.id[1:]) for node in ast.walk(fn) if isinstance(node, ast.Name) and node.id.startswith('v') and node.id[1:].isdigit())
        result.append(f'    private fun {name}({signature}) {{\n        val V = ULongArray({maximum+1})\n')
        for i in range(len(chunks)):
            result.append(f'        {name}p{i}(B,K,S,T,M,N,out,V)\n')
        result.append('    }\n')
        for i, chunk in enumerate(chunks):
            result.append(f'    private fun {name}p{i}({signature}, V: ULongArray) {{\n')
            for statement in chunk:
                if not isinstance(statement, ast.Assign) or len(statement.targets) != 1:
                    raise ValueError(ast.dump(statement))
                result.append(f'        {expr(statement.targets[0])} = {expr(statement.value)}\n')
            result.append('    }\n')
    result.append('}\n')
    return ''.join(result)

if __name__ == '__main__':
    sys.stdout.write(generate(sys.argv[1]))
