package com.bartixxx.oneplusarbchecker.utils

import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object ArbExtractor {
    private const val TAG = "ARB_CHECKER"

    private const val MAX_MAJOR = 10
    private const val MAX_MINOR = 10
    private const val MAX_ARB = 100
    private const val MAX_EMBEDDED_SCANS = 64

    private val ELF_MAGIC = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

    data class ArbMetadata(
        val arb: Int,
        val major: Int,
        val minor: Int
    )

    private data class HashSegment(
        val offset: Int,
        val length: Int
    )

    private data class HashHeader(
        val offset: Int,
        val commonSize: Int,
        val qtiSize: Int,
        val version: Int
    )

    private data class ArbRecord(
        val major: Int,
        val minor: Int,
        val arb: Int,
        val reserved: Int
    )

    /**
     * Parse an ELF64 image (or a container with embedded ELF64 images) and
     * return the ARB metadata with the highest ARB index.
     *
     * Mirrors the checker's arb_parser.py: supports classic hash-table layouts,
     * hash-table v8 (extra 16-byte record shifting the OEM metadata), and
     * multi-image containers (e.g. OnePlus 13 xbl ELF32 wrappers with an
     * embedded ELF64 image).
     */
    fun parseElf64Arb(data: ByteArray): ArbMetadata? {
        if (data.size < 64) return null

        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var best: ArbMetadata? = null
        var offset = 0
        var scanned = 0

        while (scanned < MAX_EMBEDDED_SCANS) {
            val found = indexOfElfMagic(data, offset)
            if (found < 0) break
            offset = found
            scanned++

            if (offset <= data.size - 64 && (data[offset + 4].toInt() and 0xFF) == 2) {
                val result = parseSingleElf64Arb(data, buffer, offset)
                if (result != null && (best == null || result.arb > best.arb)) {
                    best = result
                }
            }
            offset += 4
        }
        return best
    }

    fun parseFile(file: File): ArbMetadata? {
        if (!file.exists()) {
            Log.e(TAG, "parseFile: File does not exist: ${file.absolutePath}")
            return null
        }
        return try {
            parseElf64Arb(file.readBytes())
        } catch (e: Exception) {
            Log.e(TAG, "parseFile: Error reading ${file.absolutePath}: ${e.message}")
            null
        }
    }

    /** Backwards-compatible single-value API used by older callers/tests. */
    fun extractArbFromImage(file: File): Int? = parseFile(file)?.arb

    private fun parseSingleElf64Arb(
        data: ByteArray,
        buffer: ByteBuffer,
        base: Int
    ): ArbMetadata? {
        val segment = findHashSegment(data, buffer, base) ?: return null
        if (segment.length <= 0 || segment.offset < 0 ||
            segment.offset.toLong() + segment.length.toLong() > data.size.toLong()
        ) {
            return null
        }

        val header = findHashHeader(data, buffer, segment) ?: return null
        val headerSize = if (header.version >= 8) 56 else 40

        // Proper layout: header is 40 bytes (v7 and older) or 56 bytes (v8,
        // extra signature-2 fields), then common, QTI and OEM blocks.
        val properPos = segment.offset + (header.offset - 4) + headerSize +
            header.commonSize + header.qtiSize
        var record = readRecord(data, buffer, properPos)
        if (record != null && isPlausible(record) &&
            (header.version < 8 || record.major >= 1)
        ) {
            return ArbMetadata(record.arb, record.major, record.minor)
        }

        // Classic layout used by older images / the original arbextract math.
        val classicPos = segment.offset + header.offset + 36 +
            header.commonSize + header.qtiSize
        record = readRecord(data, buffer, classicPos)
        if (record != null && isPlausible(record)) {
            return ArbMetadata(record.arb, record.major, record.minor)
        }

        // Newer layout (hash-table v8, e.g. OnePlus 16) shifts the OEM
        // metadata by 16 bytes. Records are 16-byte aligned; scan in steps of
        // 16 to avoid misaligned false positives.
        val limit = minOf(
            segment.offset + segment.length - 16,
            classicPos + 0x400
        )
        var pos = classicPos + 16
        while (pos <= limit) {
            record = readRecord(data, buffer, pos)
            if (record != null && record.major in 1..MAX_MAJOR && isPlausible(record)) {
                return ArbMetadata(record.arb, record.major, record.minor)
            }
            pos += 16
        }
        return null
    }

    private fun findHashSegment(
        data: ByteArray,
        buffer: ByteBuffer,
        base: Int
    ): HashSegment? {
        if (base > data.size - 64) return null

        val phoff = buffer.getLong(base + 0x20)
        val phentsize = buffer.getShort(base + 0x36).toInt() and 0xFFFF
        val phnum = buffer.getShort(base + 0x38).toInt() and 0xFFFF
        if (phoff < 0 || phoff > data.size.toLong() || phentsize < 56) return null

        val candidates = mutableListOf<HashSegment>()
        for (i in 0 until phnum) {
            val posLong = base.toLong() + phoff + i.toLong() * phentsize
            if (posLong < 0 || posLong + 56 > data.size.toLong()) break
            val pos = posLong.toInt()
            val pType = buffer.getInt(pos)
            val pOffset = buffer.getLong(pos + 8)
            val pFilesz = buffer.getLong(pos + 32)
            if (pType == 0 && pFilesz > 0x100) {
                val absOffset = base.toLong() + pOffset
                if (pOffset >= 0 &&
                    absOffset in 0..Int.MAX_VALUE.toLong() &&
                    pFilesz in 1..Int.MAX_VALUE.toLong()
                ) {
                    candidates.add(HashSegment(absOffset.toInt(), pFilesz.toInt()))
                }
            }
        }
        return candidates.lastOrNull()
    }

    private fun findHashHeader(
        data: ByteArray,
        buffer: ByteBuffer,
        segment: HashSegment
    ): HashHeader? {
        val scanLimit = minOf(0x1000, maxOf(0, segment.length - 36))
        var off = 0
        while (off < scanLimit) {
            val pos = segment.offset + off
            if (pos + 36 > data.size) break
            val version = buffer.getInt(pos)
            val common = buffer.getInt(pos + 4)
            val qti = buffer.getInt(pos + 8)
            val oem = buffer.getInt(pos + 12)
            val hashTbl = buffer.getInt(pos + 16)
            if (version in 1..10 &&
                common in 0..0x1000 &&
                qti >= 0 &&
                oem in 0..0x4000 &&
                hashTbl in 0..0x4000 &&
                off.toLong() + 36 + common + qti + oem <= segment.length.toLong()
            ) {
                return HashHeader(off, common, qti, version)
            }
            off += 4
        }
        return null
    }

    private fun readRecord(
        data: ByteArray,
        buffer: ByteBuffer,
        pos: Int
    ): ArbRecord? {
        if (pos < 0 || pos.toLong() + 16 > data.size.toLong()) return null
        return ArbRecord(
            major = buffer.getInt(pos),
            minor = buffer.getInt(pos + 4),
            arb = buffer.getInt(pos + 8),
            reserved = buffer.getInt(pos + 12)
        )
    }

    private fun isPlausible(record: ArbRecord): Boolean {
        return record.major in 0..MAX_MAJOR &&
            record.minor in 0..MAX_MINOR &&
            record.arb in 0..MAX_ARB &&
            record.reserved == 0
    }

    private fun indexOfElfMagic(data: ByteArray, start: Int): Int {
        if (start < 0 || start + ELF_MAGIC.size > data.size) return -1
        val last = data.size - ELF_MAGIC.size
        for (i in start..last) {
            if (data[i] == ELF_MAGIC[0] &&
                data[i + 1] == ELF_MAGIC[1] &&
                data[i + 2] == ELF_MAGIC[2] &&
                data[i + 3] == ELF_MAGIC[3]
            ) {
                return i
            }
        }
        return -1
    }
}
