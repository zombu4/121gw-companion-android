// Raw deflate for the packed transfers (ports Model/Zip.swift): java.util.zip with `nowrap` is raw DEFLATE (RFC 1951,
// without the zlib header), the same stream Apple's COMPRESSION_ZLIB writes.  The meter's inflater takes one final block
// with the dynamic code only; Transfer.packStream checks every piece and sends the raw bytes where the block is of
// another kind.

package io.github.zombu4.meter121.model

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

object Zip {
    /** The raw deflate stream of `raw` (one final block), or null when it is empty or does not fit in raw.size + 64 bytes. */
    fun deflate(raw: ByteArray): ByteArray? {
        if (raw.isEmpty()) return null
        val d = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            d.setInput(raw)
            d.finish()
            val out = ByteArrayOutputStream(raw.size + 64)
            val buf = ByteArray(8192)
            while (!d.finished()) {
                val n = d.deflate(buf)
                if (n == 0 && d.needsInput()) break
                out.write(buf, 0, n)
                if (out.size() > raw.size + 64) return null
            }
            return if (d.finished() && out.size() > 0) out.toByteArray() else null
        } finally {
            d.end()
        }
    }

    /** The raw deflate stream unpacked to exactly n bytes, else null (the CRC-32 of the window is checked after). */
    fun inflate(z: ByteArray, n: Int): ByteArray? {
        if (n <= 0 || z.isEmpty()) return null
        val inf = Inflater(true)
        try {
            inf.setInput(z + byteArrayOf(0))              // one spare byte: zlib's raw mode may read past the last block
            val dst = ByteArray(n + 1)
            var got = 0
            while (got < dst.size && !inf.finished()) {
                val k = inf.inflate(dst, got, dst.size - got)
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break
                got += k
            }
            return if (got == n) dst.copyOf(n) else null
        } catch (_: DataFormatException) {
            return null
        } finally {
            inf.end()
        }
    }
}
