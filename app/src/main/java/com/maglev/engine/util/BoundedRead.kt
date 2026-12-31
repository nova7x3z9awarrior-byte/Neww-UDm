package com.maglev.engine.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * All of [input], or null once it passes [max] bytes. The size is counted while reading, because a server can leave the
 * length out or state a false one, and reading an endless reply whole would run the app out of memory.
 */
internal fun readAtMost(input: InputStream, max: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) return null
        out.write(buf, 0, n)
    }
}
