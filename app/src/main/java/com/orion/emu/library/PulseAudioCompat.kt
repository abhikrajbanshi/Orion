package com.orion.emu.library

import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ensures PulseAudio 17.0.0 ELF binaries and shared libraries link cleanly on Android 9–12 (API < 33):
 * Bionic added `backtrace`/`backtrace_symbols` in API 33 and `memfd_create` in API 30, while
 * `libpulsecommon-17.0.so` references them with strong `LIBC_T`/`LIBC_R` version requirements.
 *
 * Clearing those specific undefined symbols' ELF symbol-version tags to `VER_NDX_GLOBAL` (1) and
 * marking them `STB_WEAK` allows our `libpulse_compat.so` (via `LD_PRELOAD` or `RTLD_GLOBAL`) to
 * resolve them cleanly without `CANNOT LINK EXECUTABLE` errors on older Android versions.
 */
object PulseAudioCompat {
    private const val ELF_MAGIC0 = 0x7f.toByte()
    private const val ELF_CLASS_64 = 2
    private const val ELF_DATA_LE = 1
    private const val SHT_DYNSYM = 11
    private const val SHT_GNU_VERSYM = 0x6fffffff
    private const val SHN_UNDEF = 0
    private const val STB_WEAK = 2
    private const val VER_NDX_GLOBAL: Short = 1

    private val API33_SYMBOLS = setOf("backtrace", "backtrace_symbols", "backtrace_symbols_fd")
    private val API30_SYMBOLS = setOf("memfd_create")

    @JvmStatic
    fun compatLibPath(context: Context): String? {
        val lib = File(context.applicationInfo.nativeLibraryDir, "libpulse_compat.so")
        return if (lib.isFile) lib.absolutePath else null
    }

    @JvmStatic
    fun missingSymbolsForSdk(sdkInt: Int): Set<String> = buildSet {
        if (sdkInt < 33) addAll(API33_SYMBOLS)
        if (sdkInt < 30) addAll(API30_SYMBOLS)
    }

    @JvmStatic
    @JvmOverloads
    fun ensureCompat(context: Context, workingDir: File, sdkInt: Int = Build.VERSION.SDK_INT) {
        val missing = missingSymbolsForSdk(sdkInt)
        if (missing.isEmpty() || !workingDir.isDirectory) return
        val marker = File(workingDir, ".pulse_compat_v1_$sdkInt")
        if (marker.isFile) return

        val targets = buildList {
            workingDir.listFiles { f -> f.isFile }?.let { addAll(it) }
            File(workingDir, "modules").listFiles { f -> f.isFile }?.let { addAll(it) }
        }
        for (file in targets) {
            runCatching { patchMissingSymbols(file, missing) }
        }
        runCatching { marker.writeText("ok\n") }
    }

    /**
     * Updates [SHT_DYNSYM] (`STB_WEAK`) and [SHT_GNU_VERSYM] (`VER_NDX_GLOBAL`) in-place for any
     * undefined symbol in [symbols] within an ELF64 little-endian file. Returns the count patched.
     */
    fun patchMissingSymbols(file: File, symbols: Set<String>): Int {
        if (!file.isFile || file.length() < 64L || symbols.isEmpty()) return 0
        if (!file.canWrite()) file.setWritable(true, true)

        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            val ehdr = ByteArray(64)
            raf.seek(0)
            raf.readFully(ehdr)
            if (ehdr[0] != ELF_MAGIC0 || ehdr[1] != 'E'.code.toByte() ||
                ehdr[2] != 'L'.code.toByte() || ehdr[3] != 'F'.code.toByte() ||
                ehdr[4].toInt() != ELF_CLASS_64 || ehdr[5].toInt() != ELF_DATA_LE
            ) return 0

            val eh = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN)
            val shOff = eh.getLong(40)
            val shEntSize = eh.getShort(58).toInt() and 0xffff
            val shNum = eh.getShort(60).toInt() and 0xffff
            if (shOff <= 0L || shEntSize < 64 || shNum <= 0 || shOff + shEntSize.toLong() * shNum > len) return 0

            var dynsymOff = -1L
            var dynsymSize = 0L
            var dynsymEnt = 24L
            var dynstrIdx = -1
            var versymOff = -1L
            var versymSize = 0L

            data class Sec(val type: Int, val offset: Long, val size: Long, val link: Int, val entSize: Long)
            val sections = ArrayList<Sec>(shNum)
            val shBuf = ByteArray(shEntSize)
            for (i in 0 until shNum) {
                raf.seek(shOff + i.toLong() * shEntSize)
                raf.readFully(shBuf)
                val sb = ByteBuffer.wrap(shBuf).order(ByteOrder.LITTLE_ENDIAN)
                val type = sb.getInt(4)
                val offset = sb.getLong(24)
                val size = sb.getLong(32)
                val link = sb.getInt(40)
                val entSize = sb.getLong(56)
                sections += Sec(type, offset, size, link, entSize)
                when (type) {
                    SHT_DYNSYM -> {
                        dynsymOff = offset
                        dynsymSize = size
                        dynsymEnt = if (entSize >= 24L) entSize else 24L
                        dynstrIdx = link
                    }
                    SHT_GNU_VERSYM -> {
                        versymOff = offset
                        versymSize = size
                    }
                }
            }

            if (dynsymOff <= 0L || dynstrIdx !in sections.indices) return 0
            val dynstrSec = sections[dynstrIdx]
            if (dynstrSec.offset <= 0L || dynstrSec.size <= 0L || dynstrSec.size > 4L * 1024 * 1024) return 0
            val dynstr = ByteArray(dynstrSec.size.toInt())
            raf.seek(dynstrSec.offset)
            raf.readFully(dynstr)

            val count = (dynsymSize / dynsymEnt).toInt()
            if (count <= 0) return 0

            val symBuf = ByteArray(24)
            val verBuf = ByteArray(2)
            var patched = 0
            for (i in 0 until count) {
                val symPos = dynsymOff + i.toLong() * dynsymEnt
                raf.seek(symPos)
                raf.readFully(symBuf)
                val sbb = ByteBuffer.wrap(symBuf).order(ByteOrder.LITTLE_ENDIAN)
                val stName = sbb.getInt(0)
                val stInfo = sbb.get(4).toInt() and 0xff
                val stShndx = sbb.getShort(6).toInt() and 0xffff
                if (stShndx != SHN_UNDEF) continue
                val name = readCString(dynstr, stName) ?: continue
                if (name !in symbols) continue

                var touched = false
                if ((stInfo ushr 4) != STB_WEAK) {
                    raf.seek(symPos + 4L)
                    raf.writeByte((STB_WEAK shl 4) or (stInfo and 0x0f))
                    touched = true
                }
                if (versymOff > 0L && (i.toLong() + 1L) * 2L <= versymSize) {
                    val vPos = versymOff + i.toLong() * 2L
                    raf.seek(vPos)
                    raf.readFully(verBuf)
                    val curVer = ByteBuffer.wrap(verBuf).order(ByteOrder.LITTLE_ENDIAN).getShort(0)
                    if (curVer != VER_NDX_GLOBAL) {
                        ByteBuffer.wrap(verBuf).order(ByteOrder.LITTLE_ENDIAN).putShort(0, VER_NDX_GLOBAL)
                        raf.seek(vPos)
                        raf.write(verBuf)
                        touched = true
                    }
                }
                if (touched) patched++
            }
            return patched
        }
    }

    private fun readCString(buf: ByteArray, offset: Int): String? {
        if (offset < 0 || offset >= buf.size) return null
        var end = offset
        while (end < buf.size && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.US_ASCII)
    }
}
