package com.bartixxx.oneplusarbchecker

import com.bartixxx.oneplusarbchecker.utils.ArbExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ArbExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildXblImage(
        version: Int,
        oemRecord: IntArray,
        extraRecord: IntArray? = null
    ): ByteArray {
        val segOff = 0x200
        val segSize = 0x200
        val hashHdrOff = 0x4
        val commonSize = 0x18
        val oemSize = 0xE0

        val elf = ByteArray(segOff + segSize)
        val buffer = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)

        elf[0] = 0x7F
        elf[1] = 'E'.code.toByte()
        elf[2] = 'L'.code.toByte()
        elf[3] = 'F'.code.toByte()
        elf[4] = 2 // ELFCLASS64
        buffer.putLong(0x20, 64L)   // e_phoff
        buffer.putShort(0x36, 56)   // e_phentsize
        buffer.putShort(0x38, 1)    // e_phnum

        // Single PT_NULL program header pointing at the hash segment.
        buffer.putInt(64, 0)                      // p_type
        buffer.putLong(64 + 8, segOff.toLong())   // p_offset
        buffer.putLong(64 + 32, segSize.toLong()) // p_filesz
        buffer.putLong(64 + 40, segSize.toLong()) // p_memsz

        val segBase = segOff
        buffer.putInt(segBase + hashHdrOff, version)
        buffer.putInt(segBase + hashHdrOff + 4, commonSize)
        buffer.putInt(segBase + hashHdrOff + 8, 0)
        buffer.putInt(segBase + hashHdrOff + 12, oemSize)
        buffer.putInt(segBase + hashHdrOff + 16, 0x120)

        var recordOff = 0x40
        if (extraRecord != null) {
            buffer.putInt(segBase + 0x40, extraRecord[0])
            buffer.putInt(segBase + 0x44, extraRecord[1])
            buffer.putInt(segBase + 0x48, extraRecord[2])
            buffer.putInt(segBase + 0x4C, extraRecord[3])
            recordOff = 0x50
        }
        buffer.putInt(segBase + recordOff, oemRecord[0])       // major
        buffer.putInt(segBase + recordOff + 4, oemRecord[1])   // minor
        buffer.putInt(segBase + recordOff + 8, oemRecord[2])   // ARB
        buffer.putInt(segBase + recordOff + 12, oemRecord[3])  // reserved
        buffer.putInt(segBase + recordOff + 0x10, 0xA023)

        return elf
    }

    private fun elf32Wrapper(size: Int = 256): ByteArray {
        val elf = ByteArray(size)
        elf[0] = 0x7F
        elf[1] = 'E'.code.toByte()
        elf[2] = 'L'.code.toByte()
        elf[3] = 'F'.code.toByte()
        elf[4] = 1 // ELFCLASS32
        return elf
    }

    @Test
    fun `legacy v7 layout is parsed`() {
        val result = ArbExtractor.parseElf64Arb(buildXblImage(7, intArrayOf(3, 0, 1, 0)))
        assertEquals(ArbExtractor.ArbMetadata(arb = 1, major = 3, minor = 0), result)
    }

    @Test
    fun `v8 layout reads shifted record`() {
        val image = buildXblImage(
            8,
            intArrayOf(4, 0, 0, 0),
            extraRecord = intArrayOf(0x25, 0, 3, 0)
        )
        assertEquals(
            ArbExtractor.ArbMetadata(arb = 0, major = 4, minor = 0),
            ArbExtractor.parseElf64Arb(image)
        )
    }

    @Test
    fun `v8 layout does not return misaligned record`() {
        val image = buildXblImage(
            8,
            intArrayOf(4, 0, 0, 0),
            extraRecord = intArrayOf(0x25, 0, 3, 0)
        )
        val result = ArbExtractor.parseElf64Arb(image)
        assertEquals(4, result?.major)
        assertEquals(0, result?.arb)
    }

    @Test
    fun `legacy layout allows zero major`() {
        val result = ArbExtractor.parseElf64Arb(buildXblImage(6, intArrayOf(0, 0, 0, 0)))
        assertEquals(ArbExtractor.ArbMetadata(arb = 0, major = 0, minor = 0), result)
    }

    @Test
    fun `non elf returns null`() {
        assertNull(ArbExtractor.parseElf64Arb(ByteArray(1600) { 0x41 }))
    }

    @Test
    fun `truncated image returns null`() {
        val image = buildXblImage(
            8,
            intArrayOf(4, 0, 0, 0),
            extraRecord = intArrayOf(0x25, 0, 3, 0)
        )
        assertNull(ArbExtractor.parseElf64Arb(image.copyOf(100)))
    }

    @Test
    fun `embedded elf64 record is found in multi image container`() {
        val image = elf32Wrapper() + elf32Wrapper(512) +
            buildXblImage(7, intArrayOf(3, 0, 0, 0))
        assertEquals(
            ArbExtractor.ArbMetadata(arb = 0, major = 3, minor = 0),
            ArbExtractor.parseElf64Arb(image)
        )
    }

    @Test
    fun `embedded bump wins over top level zero`() {
        val image = buildXblImage(7, intArrayOf(3, 0, 0, 0)) +
            buildXblImage(7, intArrayOf(3, 0, 2, 0))
        assertEquals(2, ArbExtractor.parseElf64Arb(image)?.arb)
    }

    @Test
    fun `bare elf magic without hash segment is ignored`() {
        val image = elf32Wrapper() + byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2) +
            ByteArray(512)
        assertNull(ArbExtractor.parseElf64Arb(image))
    }

    @Test
    fun `test ARB extraction from dummy ELF`() {
        val file = tempFolder.newFile("xbl_config.img")
        val content = ByteArray(8192)
        val buffer = ByteBuffer.wrap(content).order(ByteOrder.LITTLE_ENDIAN)

        buffer.put(0x7F.toByte())
        buffer.put('E'.code.toByte())
        buffer.put('L'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put(4, 2.toByte()) // ELFCLASS64

        val phoff = 1024L
        buffer.putLong(0x20, phoff)
        buffer.putShort(0x36, 56.toShort()) // e_phentsz
        buffer.putShort(0x38, 1.toShort())  // e_phnum

        val pOffset = 2048L
        val pFilesz = 1024L
        buffer.putInt(phoff.toInt(), 0) // p_type = PT_NULL
        buffer.putLong(phoff.toInt() + 8, pOffset)
        buffer.putLong(phoff.toInt() + 32, pFilesz)

        val headerOff = pOffset.toInt() + 128
        buffer.putInt(headerOff, 1)      // version
        buffer.putInt(headerOff + 4, 64) // common_sz
        buffer.putInt(headerOff + 8, 32) // qti_sz
        buffer.putInt(headerOff + 12, 32) // oem_sz
        buffer.putInt(headerOff + 16, 128) // hash_tbl_sz

        val oemMdOff = headerOff + 36 + 64 + 32
        buffer.putInt(oemMdOff, 2)     // Major
        buffer.putInt(oemMdOff + 4, 1) // Minor
        buffer.putInt(oemMdOff + 8, 4) // ARB VALUE

        file.writeBytes(content)

        val result = ArbExtractor.extractArbFromImage(file)
        assertEquals(4, result)
    }

    @Test
    fun `parse file returns metadata`() {
        val file = tempFolder.newFile("tz.img")
        file.writeBytes(buildXblImage(8, intArrayOf(4, 0, 0, 0), intArrayOf(0x25, 0, 3, 0)))
        assertEquals(
            ArbExtractor.ArbMetadata(arb = 0, major = 4, minor = 0),
            ArbExtractor.parseFile(file)
        )
    }

    @Test
    fun `missing file returns null`() {
        assertNull(ArbExtractor.parseFile(File(tempFolder.root, "missing.img")))
    }
}
