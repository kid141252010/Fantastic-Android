package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.BackendText
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32

/** One payload writer, one append-only commit journal; no whole-track audio buffer or spool copy. */
internal class AppleMp4Download(
    target: File,
    init: ByteArray,
    private val identity: String?,
    private val maxBytes: Long,
    private val segmentCount: Int,
    private val reserve: (Long) -> Unit,
) : AutoCloseable {
    private val source = parseInit(init)
    private val file = RandomAccessFile(target, "rw")
    private val checkpoint = File(target.path + ".checkpoint")
    private val journal = if (identity != null) RandomAccessFile(checkpoint, "rw") else null
    private val chunks = ArrayList<Chunk>()
    private val samples = ArrayList<Sample>()
    private val offsets = ArrayList<Long>()
    private var durationTicks = 0L
    private var committedEnd = 48L
    var nextSegment = 0
        private set

    init {
        try {
            if (source.timescale <= 0 || segmentCount <= 0) throw badMp4()
            if (journal == null) Files.deleteIfExists(checkpoint.toPath())
            if (!restore()) reset()
            file.setLength(committedEnd) // discard only bytes not covered by a durable commit
            file.seek(committedEnd)
            reserveEnd(committedEnd)
        } catch (error: Throwable) {
            try { journal?.close() } finally { file.close() }
            throw error
        }
    }

    private fun reset() {
        chunks.clear(); samples.clear(); offsets.clear()
        nextSegment = 0; durationTicks = 0L; committedEnd = 48L
        file.setLength(0)
        file.write(box("ftyp", concat(bytes("M4A "), u32(1), bytes("M4A "), bytes("mp42"), bytes("isom"), bytes("iso5"))))
        file.write(u32(1)); file.write(bytes("mdat")); file.write(u64(0))
        file.fd.sync()
        journal?.let {
            it.setLength(0); it.seek(0)
            it.writeInt(0x414d4431); it.writeUTF(checkNotNull(identity)); it.writeInt(segmentCount)
            it.fd.sync()
        }
    }

    private fun restore(): Boolean {
        val journal = journal ?: return false
        if (journal.length() == 0L || file.length() < 48L) return false
        try {
            journal.seek(0)
            if (journal.readInt() != 0x414d4431 || journal.readUTF() != identity || journal.readInt() != segmentCount) return false
            var committedJournal = journal.filePointer
            while (journal.filePointer < journal.length() && nextSegment < segmentCount) {
                if (journal.length() - journal.filePointer < 4L) break
                val length = journal.readInt()
                if (length !in 24..1_048_576 || journal.length() - journal.filePointer < length + 4L) break
                val bytes = ByteArray(length)
                journal.readFully(bytes)
                if (journal.readInt() != CRC32().apply { update(bytes) }.value.toInt()) break
                val savedChunks = ArrayList<Chunk>()
                var position = committedEnd
                var ticks = 0L
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readInt() != nextSegment) return false
                    val end = input.readLong()
                    val count = input.readInt()
                    if (end > file.length() || end > maxBytes || count !in 1..(length / 12)) return false
                    repeat(count) {
                        val countSamples = input.readInt()
                        if (countSamples !in 1..(input.available() / 8)) return false
                        val saved = ArrayList<Sample>(countSamples)
                        repeat(countSamples) {
                            val duration = input.readInt(); val size = input.readInt()
                            if (duration <= 0 || size <= 0 || position > end - size) return false
                            saved += Sample(duration, size, position)
                            position += size; ticks = Math.addExact(ticks, duration.toLong())
                        }
                        savedChunks += Chunk(saved)
                    }
                    if (position != end || input.available() != 0) return false
                }
                for (chunk in savedChunks) {
                    offsets += chunk.samples.first().dataOffset
                    chunks += chunk; samples += chunk.samples
                }
                committedEnd = position; durationTicks = Math.addExact(durationTicks, ticks)
                nextSegment++; committedJournal = journal.filePointer
            }
            journal.setLength(committedJournal)
            journal.seek(committedJournal)
            return true
        } catch (_: EOFException) {
            // Torn journal header cannot authorize reusing the payload.
            return false
        }
    }

    fun append(raw: ByteArray, decryptWidevine: ((ByteArray, Int, Int, ByteArray) -> Unit)? = null) {
        check(nextSegment < segmentCount)
        val fragment = parseFragment(raw, source.trackId, decryptWidevine != null, source.ivSize)
        val data = if (decryptWidevine == null) raw else raw.copyOf().also { clear ->
            for (sample in fragment.samples) decryptWidevine(clear, sample.offset, sample.size, sample.iv ?: throw badMp4())
        }
        val savedChunks = ArrayList<Chunk>()
        var position = committedEnd
        var ticks = 0L
        for (chunk in fragment.chunks) {
            if (chunk.samples.isEmpty()) continue
            val saved = ArrayList<Sample>(chunk.samples.size)
            for (sample in chunk.samples) {
                if (sample.size <= 0 || sample.duration <= 0) throw badMp4()
                saved += Sample(sample.duration, sample.size, position)
                position = Math.addExact(position, sample.size.toLong())
                ticks = Math.addExact(ticks, sample.duration.toLong())
            }
            reserveEnd(position)
            var start = chunk.samples.first().offset
            var remaining = Math.toIntExact(position - saved.first().dataOffset)
            while (remaining > 0) {
                val count = minOf(remaining, 64 * 1024)
                file.write(data, start, count); start += count; remaining -= count
            }
            savedChunks += Chunk(saved)
        }
        if (savedChunks.isEmpty() || ticks <= 0) throw badMp4()
        file.fd.sync() // publish payload before its commit, never the other way round
        journal?.let {
            val record = ByteArrayOutputStream()
            DataOutputStream(record).use { output ->
                output.writeInt(nextSegment); output.writeLong(position); output.writeInt(savedChunks.size)
                for (chunk in savedChunks) {
                    output.writeInt(chunk.samples.size)
                    for (sample in chunk.samples) { output.writeInt(sample.duration); output.writeInt(sample.size) }
                }
            }
            val bytes = record.toByteArray()
            if (bytes.size > 1_048_576) throw badMp4()
            it.writeInt(bytes.size); it.write(bytes)
            it.writeInt(CRC32().apply { update(bytes) }.value.toInt()); it.fd.sync()
        }
        for (chunk in savedChunks) {
            offsets += chunk.samples.first().dataOffset
            chunks += chunk; samples += chunk.samples
        }
        committedEnd = position; durationTicks = Math.addExact(durationTicks, ticks); nextSegment++
    }

    fun finish(): Long {
        check(nextSegment == segmentCount)
        if (samples.isEmpty() || durationTicks <= 0) throw badMp4()
        val moov = buildMoov(source, chunks, samples, offsets, offsets.any { it > 0xffff_ffffL }, durationTicks)
        reserveEnd(Math.addExact(committedEnd, moov.size.toLong()))
        file.seek(40L); file.write(u64(committedEnd - 32L))
        file.seek(committedEnd); file.write(moov); file.setLength(file.filePointer); file.fd.sync()
        return Math.multiplyExact(durationTicks, 1000L) / source.timescale
    }

    private fun reserveEnd(end: Long) {
        if (end <= 0 || end > maxBytes) throw IOException(BackendText.downloadFileTooLarge)
        reserve(end)
    }

    override fun close() { try { journal?.close() } finally { file.close() } }

    private data class Box(val type: String, val start: Int, val body: Int, val end: Int) { val size get() = end - start }
    private data class Sample(val duration: Int, val size: Int, val dataOffset: Long)
    private data class Chunk(val samples: List<Sample>)
    private data class Source(val init: ByteArray, val moov: Box, val trak: Box, val stsd: ByteArray,
        val trackId: Long, val timescale: Long, val ivSize: Int, val defaultDuration: Long?, val defaultSize: Long?)
    private data class LocatedSample(val offset: Int, val size: Int, val duration: Int, val iv: ByteArray?)
    private data class FragmentChunk(val samples: List<LocatedSample>)
    private data class Fragment(val chunks: List<FragmentChunk>, val samples: List<LocatedSample>)
    private fun parseInit(data: ByteArray): Source {
        val top = boxes(data)
        val moov = top.firstOrNull { it.type == "moov" } ?: throw badMp4()
        for (trak in children(data, moov).filter { it.type == "trak" }) {
            val mdia = child(data, trak, "mdia") ?: continue
            val hdlr = child(data, mdia, "hdlr") ?: continue
            if (hdlr.body + 12 > hdlr.end || type(data, hdlr.body + 8) != "soun") continue
            val minf = child(data, mdia, "minf") ?: throw badMp4()
            val stbl = child(data, minf, "stbl") ?: throw badMp4()
            val stsd = child(data, stbl, "stsd") ?: throw badMp4()
            val originalEntry = boxes(data, stsd.body + 8, stsd.end).firstOrNull() ?: throw badMp4()
            val sinf = boxes(data, originalEntry.body + 28, originalEntry.end).firstOrNull { it.type == "sinf" }
            val schi = sinf?.let { child(data, it, "schi") }
            val tenc = schi?.let { child(data, it, "tenc") }
            val ivSize = tenc?.let { if (it.body + 7 <= it.end) u8(data, it.body + 6) else 0 } ?: 0
            val patched = patchSampleEntry(data.copyOfRange(stsd.start, stsd.end))
            val tkhd = child(data, trak, "tkhd") ?: throw badMp4()
            val trackIdAt = tkhd.body + if (u8(data, tkhd.body) == 1) 20 else 12
            val trackId = u32(data, trackIdAt)
            val mdhd = child(data, mdia, "mdhd") ?: throw badMp4()
            val version = u8(data, mdhd.body)
            val timescaleAt = mdhd.body + if (version == 1) 20 else 12
            val trex = child(data, moov, "mvex")?.let { children(data, it) }?.firstOrNull {
                it.type == "trex" && it.body + 24 <= it.end && u32(data, it.body + 4) == trackId
            }
            return Source(data, moov, trak, patched, trackId, u32(data, timescaleAt), ivSize,
                trex?.let { u32(data, it.body + 12).takeIf { duration -> duration > 0 } },
                trex?.let { u32(data, it.body + 16).takeIf { size -> size > 0 } })
        }
        throw IOException(BackendText.appleAudioTrackMissing)
    }

    private fun patchSampleEntry(stsd: ByteArray): ByteArray {
        val patched = stsd.copyOf()
        val entries = boxes(patched, 16, patched.size)
        for (entry in entries) {
            if (entry.type != "enca") continue
            val sinf = boxes(patched, entry.body + 28, entry.end).firstOrNull { it.type == "sinf" } ?: continue
            val frma = child(patched, sinf, "frma") ?: continue
            if (frma.body + 4 > frma.end) throw badMp4()
            typeBytes(patched, entry.start, type(patched, frma.body))
            typeBytes(patched, sinf.start, "free")
            patched.fill(0, sinf.body, sinf.end)
        }
        return patched
    }

    private fun parseFragment(data: ByteArray, audioTrackId: Long, widevine: Boolean, ivSize: Int): Fragment {
        val chunks = ArrayList<FragmentChunk>()
        val all = ArrayList<LocatedSample>()
        val ivs = ArrayList<ByteArray>()
        for (moof in boxes(data).filter { it.type == "moof" }) {
        for (traf in children(data, moof).filter { it.type == "traf" }) {
            val trafChildren = children(data, traf)
            val tfhd = trafChildren.firstOrNull { it.type == "tfhd" } ?: throw badMp4()
            if (tfhd.body + 8 > tfhd.end) throw badMp4()
            val flags = u24(data, tfhd.body + 1)
            var cursor = tfhd.body + 4
            val trackId = u32(data, cursor); cursor += 4
            var defaultDuration: Long? = source.defaultDuration
            var defaultSize: Long? = source.defaultSize
            if (flags and 1 != 0) throw IOException(BackendText.appleAbsoluteOffsetUnsupported)
            if (flags and 2 != 0) cursor += 4
            if (flags and 8 != 0) { if (cursor + 4 > tfhd.end) throw badMp4(); defaultDuration = u32(data, cursor); cursor += 4 }
            if (flags and 16 != 0) { if (cursor + 4 > tfhd.end) throw badMp4(); defaultSize = u32(data, cursor); cursor += 4 }
            if (trackId != audioTrackId) continue
            if (widevine) {
                val senc = trafChildren.firstOrNull { it.type == "senc" } ?: throw IOException(BackendText.licenseRejected)
                if (u24(data, senc.body + 1) and 2 != 0) throw IOException(BackendText.licenseRejected)
                var p = senc.body + 8
                val count = u32(data, senc.body + 4).toInt()
                if (count <= 0 || count > data.size / 8) throw IOException(BackendText.licenseRejected)
                val ivBytes = senc.end - (senc.body + 8)
                val entryIvSize = when {
                    ivSize == 8 || ivSize == 16 -> ivSize
                    ivBytes == count * 8 -> 8
                    ivBytes == count * 16 -> 16
                    else -> throw IOException(BackendText.licenseRejected)
                }
                repeat(count) {
                    if (p + entryIvSize > senc.end) throw IOException(BackendText.licenseRejected)
                    ivs += ByteArray(16).also { data.copyInto(it, 0, p, p + entryIvSize) }
                    p += entryIvSize
                }
            }
            var next = moof.start.toLong()
            for (trun in trafChildren.filter { it.type == "trun" }) {
                val samples = ArrayList<LocatedSample>()
                if (trun.body + 8 > trun.end) throw badMp4()
                val f = u24(data, trun.body + 1)
                val count = u32(data, trun.body + 4)
                if (count > data.size.toLong()) throw badMp4()
                var p = trun.body + 8
                var offset = next
                if (f and 1 != 0) { if (p + 4 > trun.end) throw badMp4(); offset = moof.start.toLong() + i32(data, p); p += 4 }
                if (f and 4 != 0) p += 4
                repeat(count.toInt()) {
                    val sampleDuration = if (f and 0x100 != 0) { if (p + 4 > trun.end) throw badMp4(); u32(data, p).also { p += 4 } } else defaultDuration ?: throw badMp4()
                    val size = if (f and 0x200 != 0) { if (p + 4 > trun.end) throw badMp4(); u32(data, p).also { p += 4 } } else defaultSize ?: throw badMp4()
                    if (f and 0x400 != 0) p += 4
                    if (f and 0x800 != 0) p += 4
                    if (p > trun.end || size > Int.MAX_VALUE.toLong() || offset < 0 || offset + size > data.size.toLong() || sampleDuration > Int.MAX_VALUE.toLong()) throw badMp4()
                    val sample = LocatedSample(offset.toInt(), size.toInt(), sampleDuration.toInt(), null)
                    samples += sample; all += sample; offset += size
                }
                next = offset
                chunks += FragmentChunk(samples)
            }
        }
        }
        if (chunks.isEmpty()) throw badMp4()
        if (widevine) {
            if (ivs.size != all.size) throw IOException(BackendText.licenseRejected)
            for (i in all.indices) all[i] = all[i].copy(iv = ivs[i])
            var at = 0
            for (i in chunks.indices) { val count = chunks[i].samples.size; chunks[i] = FragmentChunk(all.subList(at, at + count).toList()); at += count }
        }
        return Fragment(chunks, all)
    }

    private fun buildMoov(source: Source, chunks: List<Chunk>, samples: List<Sample>, chunkOffsets: List<Long>, co64: Boolean, duration: Long): ByteArray {
        val data = source.init
        val moovChildren = children(data, source.moov)
        val mvhd = moovChildren.firstOrNull { it.type == "mvhd" } ?: throw badMp4()
        val mvhdVersion = u8(data, mvhd.body)
        val movieTimescale = u32(data, mvhd.body + if (mvhdVersion == 1) 20 else 12)
        val movieDuration = duration * movieTimescale / source.timescale
        val trakBytes = rebuildTrak(data, source.trak, source.stsd, chunks, samples, chunkOffsets, co64, duration, movieDuration)
        val contents = ByteArrayOutputStream()
        for (child in moovChildren) when {
            child.type == "trak" && child.start == source.trak.start -> contents.write(trakBytes)
            child.type == "trak" || child.type == "mvex" || child.type == "pssh" || child.type == "udta" -> Unit
            child.type == "mvhd" -> contents.write(patchDuration(data.copyOfRange(child.start, child.end), movieDuration,
                if (mvhdVersion == 1) 32 else 24, mvhdVersion == 1))
            else -> contents.write(data, child.start, child.size)
        }
        return box("moov", contents.toByteArray())
    }

    private fun rebuildTrak(data: ByteArray, trak: Box, stsd: ByteArray, chunks: List<Chunk>, samples: List<Sample>, offsets: List<Long>, co64: Boolean, duration: Long, movieDuration: Long): ByteArray {
        val mdia = child(data, trak, "mdia") ?: throw badMp4()
        val minf = child(data, mdia, "minf") ?: throw badMp4()
        val stbl = child(data, minf, "stbl") ?: throw badMp4()
        val newStblContent = ByteArrayOutputStream()
        for (box in children(data, stbl)) when (box.type) {
            "stsd" -> newStblContent.write(stsd)
            "stts" -> newStblContent.write(tableStts(samples))
            "stsc" -> newStblContent.write(tableStsc(chunks))
            "stsz" -> newStblContent.write(tableStsz(samples))
            "stco", "co64" -> newStblContent.write(tableOffsets(offsets, co64))
        }
        val stblNew = box("stbl", newStblContent.toByteArray())
        val minfNew = replaceChild(data, minf, stbl.start, stbl.end, stblNew)
        val mdiaContent = ByteArrayOutputStream()
        for (child in children(data, mdia)) when {
            child.type == "minf" -> mdiaContent.write(minfNew)
            child.type == "mdhd" -> mdiaContent.write(patchDuration(data.copyOfRange(child.start, child.end), duration,
                if (u8(data, child.body) == 1) 32 else 24, u8(data, child.body) == 1))
            else -> mdiaContent.write(data, child.start, child.size)
        }
        val mdiaNew = box("mdia", mdiaContent.toByteArray())
        val trakContent = ByteArrayOutputStream()
        for (child in children(data, trak)) when {
            child.type == "mdia" -> trakContent.write(mdiaNew)
            child.type == "tkhd" -> trakContent.write(patchDuration(data.copyOfRange(child.start, child.end), movieDuration,
                if (u8(data, child.body) == 1) 36 else 28, u8(data, child.body) == 1))
            else -> trakContent.write(data, child.start, child.size)
        }
        return box("trak", trakContent.toByteArray())
    }


    private fun patchDuration(box: ByteArray, duration: Long, durationOffset: Int, wide: Boolean): ByteArray {
        if (box.size < durationOffset + if (wide) 8 else 4) throw badMp4()
        val result = box.copyOf()
        if (wide) put64(result, durationOffset, duration) else put32(result, durationOffset, duration.coerceAtMost(0xffff_ffffL))
        return result
    }

    private fun tableStts(samples: List<Sample>): ByteArray {
        val runs = ArrayList<Pair<Int, Int>>()
        for (sample in samples) {
            val previous = runs.lastOrNull()
            if (previous != null && previous.second == sample.duration) runs[runs.lastIndex] = previous.first + 1 to previous.second else runs += 1 to sample.duration
        }
        val body = ByteArrayOutputStream().apply { write(byteArrayOf(0, 0, 0, 0)); write(u32(runs.size.toLong())); runs.forEach { write(u32(it.first.toLong())); write(u32(it.second.toLong())) } }
        return box("stts", body.toByteArray())
    }
    private fun tableStsc(chunks: List<Chunk>): ByteArray {
        val entries = ArrayList<Triple<Int, Int, Int>>()
        for ((index, chunk) in chunks.withIndex()) {
            val count = chunk.samples.size
            if (index == 0 || chunks[index - 1].samples.size != count) entries += Triple(index + 1, count, 1)
        }
        val body = ByteArrayOutputStream().apply {
            write(ByteArray(4)); write(u32(entries.size.toLong()))
            entries.forEach { (first, count, description) -> write(u32(first.toLong())); write(u32(count.toLong())); write(u32(description.toLong())) }
        }
        return box("stsc", body.toByteArray())
    }
    private fun tableOffsets(offsets: List<Long>, co64: Boolean) = box(if (co64) "co64" else "stco", ByteArrayOutputStream().apply { write(ByteArray(4)); write(u32(offsets.size.toLong())); offsets.forEach { write(if (co64) u64(it) else u32(it)) } }.toByteArray())
    private fun tableStsz(samples: List<Sample>) = box("stsz", ByteArrayOutputStream().apply {
        write(ByteArray(4)); write(u32(0)); write(u32(samples.size.toLong())); samples.forEach { write(u32(it.size.toLong())) }
    }.toByteArray())

    private fun replaceChild(data: ByteArray, parent: Box, start: Int, end: Int, replacement: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); var cursor = parent.body
        out.write(data, cursor, start - cursor); out.write(replacement); cursor = end
        out.write(data, cursor, parent.end - cursor)
        return box(parent.type, out.toByteArray())
    }

    private fun boxes(data: ByteArray, start: Int = 0, end: Int = data.size): List<Box> {
        if (start < 0 || end < start || end > data.size) throw badMp4()
        val out = ArrayList<Box>(); var p = start
        while (p < end) {
            if (end - p < 8) throw badMp4()
            val size32 = u32(data, p); val header = if (size32 == 1L) 16 else 8
            val size = when (size32) { 0L -> (end - p).toLong(); 1L -> { if (end - p < 16) throw badMp4(); u64(data, p + 8) }; else -> size32 }
            if (size < header || size > Int.MAX_VALUE.toLong() || p.toLong() + size > end.toLong()) throw badMp4()
            out += Box(type(data, p + 4), p, p + header, p + size.toInt()); p += size.toInt()
        }
        return out
    }
    private fun children(data: ByteArray, box: Box) = boxes(data, box.body, box.end)
    private fun child(data: ByteArray, box: Box, name: String) = children(data, box).firstOrNull { it.type == name }
    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(parts.sumOf { it.size })
        for (part in parts) out.write(part)
        return out.toByteArray()
    }
    private fun box(type: String, payload: ByteArray): ByteArray = boxHeader(payload.size.toLong() + 8, type) + payload
    private fun boxHeader(size: Long, type: String): ByteArray { if (size !in 8..0xffff_ffffL) throw badMp4(); return u32(size) + bytes(type) }
    private fun type(data: ByteArray, at: Int) = String(data, at, 4, Charsets.ISO_8859_1)
    private fun typeBytes(data: ByteArray, at: Int, value: String) = bytes(value).copyInto(data, at + 4)
    private fun bytes(value: String) = value.toByteArray(Charsets.ISO_8859_1)
    private fun u8(data: ByteArray, at: Int) = data[at].toInt() and 255
    private fun u24(data: ByteArray, at: Int) = (u8(data, at) shl 16) or (u8(data, at + 1) shl 8) or u8(data, at + 2)
    private fun u32(data: ByteArray, at: Int) = ByteBuffer.wrap(data, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffff_ffffL
    private fun i32(data: ByteArray, at: Int) = ByteBuffer.wrap(data, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
    private fun u64(data: ByteArray, at: Int) = ByteBuffer.wrap(data, at, 8).order(ByteOrder.BIG_ENDIAN).long
    private fun u32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v.toInt()).array()
    private fun u64(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()
    private fun put32(data: ByteArray, at: Int, value: Long) { u32(value).copyInto(data, at) }
    private fun put64(data: ByteArray, at: Int, value: Long) { u64(value).copyInto(data, at) }
    private fun badMp4() = IOException(BackendText.appleSegmentFormatInvalid)
}
