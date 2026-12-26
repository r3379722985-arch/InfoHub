package com.infohub.app.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class SizeLimitExceededException(val limitBytes: Long) :
    IOException("Response body exceeded size limit of $limitBytes bytes")

/**
 * InputStream wrapper enforcing a strict upper bound on bytes read to prevent OOM / zip bombs.
 */
class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long
) : InputStream() {

    private var bytesRead: Long = 0

    override fun read(): Int {
        if (bytesRead >= maxBytes) {
            throw SizeLimitExceededException(maxBytes)
        }
        val b = delegate.read()
        if (b != -1) {
            bytesRead++
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val remaining = maxBytes - bytesRead
        if (remaining <= 0) {
            val probe = delegate.read()
            if (probe == -1) return -1
            throw SizeLimitExceededException(maxBytes)
        }
        val toRead = minOf(len.toLong(), remaining).toInt()
        val count = delegate.read(b, off, toRead)
        if (count > 0) {
            bytesRead += count
        }
        return count
    }

    override fun close() {
        delegate.close()
    }

    companion object {
        const val LIMIT_FEED_BYTES: Long = 2L * 1024L * 1024L
        const val LIMIT_WEB_BYTES: Long = 3L * 1024L * 1024L
        const val LIMIT_OPML_BYTES: Long = 5L * 1024L * 1024L

        fun readAllBytesBounded(input: InputStream, maxBytes: Long): ByteArray {
            BoundedInputStream(input, maxBytes).use { bounded ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = bounded.read(buffer)
                    if (n == -1) break
                    total += n
                    if (total > maxBytes) {
                        throw SizeLimitExceededException(maxBytes)
                    }
                    out.write(buffer, 0, n)
                }
                return out.toByteArray()
            }
        }
    }
}
