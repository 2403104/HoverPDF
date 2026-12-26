package com.hoverpdf.reader

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Read-only sorted key/value store that lives in a memory-mapped asset (see tools/build_dictionaries.py).
 * A lookup is one binary search over mapped memory: no database, no copying, no parsing at start-up.
 */
class Dictionary(source: ByteBuffer) {
    private val b: ByteBuffer = source.slice().order(ByteOrder.LITTLE_ENDIAN)
    val size: Int
    private val keyOffsets = 8
    private val valueOffsets: Int
    private val keys: Int
    private val values: Int

    init {
        require(b.get(0) == 'H'.code.toByte() && b.get(3) == '1'.code.toByte()) { "Not a dictionary file" }
        size = b.getInt(4)
        valueOffsets = keyOffsets + 4 * (size + 1)
        keys = valueOffsets + 4 * (size + 1)
        values = keys + b.getInt(keyOffsets + 4 * size)
    }

    operator fun get(word: String): String? {
        val w = word.toByteArray(Charsets.UTF_8)
        var lo = 0
        var hi = size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = compare(mid, w)
            when {
                c < 0 -> lo = mid + 1
                c > 0 -> hi = mid - 1
                else -> return value(mid)
            }
        }
        return null
    }

    private fun compare(i: Int, w: ByteArray): Int {
        val start = keys + b.getInt(keyOffsets + 4 * i)
        val len = keys + b.getInt(keyOffsets + 4 * i + 4) - start
        val n = minOf(len, w.size)
        for (k in 0 until n) {
            val d = (b.get(start + k).toInt() and 0xFF) - (w[k].toInt() and 0xFF)
            if (d != 0) return d
        }
        return len - w.size
    }

    private fun value(i: Int): String {
        val start = values + b.getInt(valueOffsets + 4 * i)
        val out = ByteArray(values + b.getInt(valueOffsets + 4 * i + 4) - start)
        for (k in out.indices) out[k] = b.get(start + k)
        return String(out, Charsets.UTF_8)
    }
}
