package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

class PulseAudioCompatTest {

    @Test
    fun `missingSymbolsForSdk gates backtrace below API 33 and memfd below API 30`() {
        assertTrue(PulseAudioCompat.missingSymbolsForSdk(30).contains("backtrace"))
        assertFalse(PulseAudioCompat.missingSymbolsForSdk(30).contains("memfd_create"))
        assertTrue(PulseAudioCompat.missingSymbolsForSdk(29).contains("memfd_create"))
        assertTrue(PulseAudioCompat.missingSymbolsForSdk(33).isEmpty())
    }

    @Test
    fun `patchMissingSymbols clears versym and weakens only requested undefined symbols`() {
        val dir = createTempDirectory("pa_compat_test").toFile()
        try {
            val elf = File(dir, "libpulsecommon-17.0.so")
            val dynstr = "\u0000fprintf\u0000backtrace\u0000backtrace_symbols\u0000memfd_create\u0000".toByteArray(Charsets.US_ASCII)
            val fprintfOff = 1
            val btOff = 9
            val btsOff = 19
            val memfdOff = 37

            val ehdrSize = 64
            val dynstrOff = ehdrSize
            val dynsymOff = dynstrOff + dynstr.size
            val dynsymCount = 5 // null, fprintf, backtrace, backtrace_symbols, memfd_create (defined = 0 skipped cleanly via shndx)
            val dynsymSize = dynsymCount * 24
            val versymOff = dynsymOff + dynsymSize
            val versymSize = dynsymCount * 2
            val shOff = versymOff + versymSize
            val shCount = 4 // null, dynstr, dynsym, versym
            val total = shOff + shCount * 64

            val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            // Elf64_Ehdr
            buf.put(0, 0x7f.toByte())
            buf.put(1, 'E'.code.toByte())
            buf.put(2, 'L'.code.toByte())
            buf.put(3, 'F'.code.toByte())
            buf.put(4, 2) // ELFCLASS64
            buf.put(5, 1) // ELFDATA2LSB
            buf.putLong(40, shOff.toLong())
            buf.putShort(58, 64)
            buf.putShort(60, shCount.toShort())

            // .dynstr
            System.arraycopy(dynstr, 0, buf.array(), dynstrOff, dynstr.size)

            fun writeSym(idx: Int, nameOff: Int, info: Int, shndx: Int) {
                val base = dynsymOff + idx * 24
                buf.putInt(base + 0, nameOff)
                buf.put(base + 4, info.toByte())
                buf.putShort(base + 6, shndx.toShort())
            }
            writeSym(0, 0, 0, 0)
            writeSym(1, fprintfOff, 0x12, 0) // STB_GLOBAL | STT_FUNC, UND
            writeSym(2, btOff, 0x12, 0)
            writeSym(3, btsOff, 0x12, 0)
            writeSym(4, memfdOff, 0x12, 0)

            // .gnu.version
            buf.putShort(versymOff + 0, 0)
            buf.putShort(versymOff + 2, 2) // fprintf@LIBC (version 2)
            buf.putShort(versymOff + 4, 6) // backtrace@LIBC_T (version 6)
            buf.putShort(versymOff + 6, 6) // backtrace_symbols@LIBC_T
            buf.putShort(versymOff + 8, 7) // memfd_create@LIBC_R

            fun writeSh(idx: Int, type: Int, offset: Int, size: Int, link: Int, entSize: Int) {
                val base = shOff + idx * 64
                buf.putInt(base + 4, type)
                buf.putLong(base + 24, offset.toLong())
                buf.putLong(base + 32, size.toLong())
                buf.putInt(base + 40, link)
                buf.putLong(base + 56, entSize.toLong())
            }
            writeSh(0, 0, 0, 0, 0, 0)
            writeSh(1, 3, dynstrOff, dynstr.size, 0, 0)
            writeSh(2, 11, dynsymOff, dynsymSize, 1, 24)
            writeSh(3, 0x6fffffff, versymOff, versymSize, 2, 2)

            elf.writeBytes(buf.array())

            val patched = PulseAudioCompat.patchMissingSymbols(elf, PulseAudioCompat.missingSymbolsForSdk(30))
            assertEquals(2, patched)

            val out = ByteBuffer.wrap(elf.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            // fprintf stayed global + LIBC(2)
            assertEquals(0x12, out.get(dynsymOff + 1 * 24 + 4).toInt() and 0xff)
            assertEquals(2.toShort(), out.getShort(versymOff + 2))
            // backtrace & backtrace_symbols weakened + VER_NDX_GLOBAL(1)
            assertEquals(0x22, out.get(dynsymOff + 2 * 24 + 4).toInt() and 0xff)
            assertEquals(1.toShort(), out.getShort(versymOff + 4))
            assertEquals(0x22, out.get(dynsymOff + 3 * 24 + 4).toInt() and 0xff)
            assertEquals(1.toShort(), out.getShort(versymOff + 6))
            // memfd_create untouched for API 30
            assertEquals(0x12, out.get(dynsymOff + 4 * 24 + 4).toInt() and 0xff)
            assertEquals(7.toShort(), out.getShort(versymOff + 8))

            // Idempotent second call
            assertEquals(0, PulseAudioCompat.patchMissingSymbols(elf, PulseAudioCompat.missingSymbolsForSdk(30)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
