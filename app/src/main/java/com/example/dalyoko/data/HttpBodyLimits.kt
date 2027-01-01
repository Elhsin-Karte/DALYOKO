package com.example.dalyoko.data

import java.io.IOException
import okio.BufferedSource

/** Hard memory bounds for HTTP/SSE response reads so a broken/compromised endpoint cannot OOM the app. */
object HttpBodyLimits {
    const val MAX_ERROR_BODY_BYTES = 256L * 1024L // 256 KiB is ample for error JSON and stream_options checks
    const val MAX_NON_STREAM_BODY_BYTES = 32L * 1024L * 1024L // 32 MiB hard cap for non-stream JSON bodies
    const val MAX_SSE_LINE_BYTES = 8L * 1024L * 1024L // 8 MiB per SSE line
    const val MAX_SSE_EVENT_BYTES = 16L * 1024L * 1024L // 16 MiB per multi-line SSE event

    /** Reads at most [maxBytes] from source (stops downloading further body once buffer exceeds cap). */
    fun readPreviewLimited(source: BufferedSource, maxBytes: Long = MAX_ERROR_BODY_BYTES): String {
        source.request(maxBytes + 1L)
        val n = minOf(source.buffer.size, maxBytes)
        return source.readUtf8(n)
    }

    /** Reads whole non-stream body but throws immediately once buffered bytes exceed [maxBytes] (never buffers GB payloads). */
    fun readNonStreamStrict(source: BufferedSource, maxBytes: Long = MAX_NON_STREAM_BODY_BYTES): String {
        source.request(maxBytes + 1L)
        if (source.buffer.size > maxBytes) {
            throw IOException("响应体超过 ${maxBytes / (1024 * 1024)} MiB 安全上限，已中止读取以防内存溢出")
        }
        return source.readUtf8(source.buffer.size)
    }

    /**
     * Equivalent to Okio readUtf8Line (strips \n and optional preceding \r) but enforces [maxLineBytes].
     * Incrementally scans only newly arrived buffer bytes via indexOf(..., fromIndex) -> O(n), never unbounded.
     */
    fun readUtf8LineLimited(source: BufferedSource, maxLineBytes: Long = MAX_SSE_LINE_BYTES): String? {
        val newlineByte = '\n'.code.toByte()
        val crByte = '\r'.code.toByte()
        var scanFrom = 0L
        var reachedEof = false
        while (true) {
            val size = source.buffer.size
            val nl = source.buffer.indexOf(newlineByte, scanFrom)
            if (nl >= 0L) {
                val lineEnd = if (nl > 0L && source.buffer[nl - 1L] == crByte) nl - 1L else nl
                if (lineEnd > maxLineBytes) {
                    throw IOException("SSE 单行超过 ${maxLineBytes / (1024 * 1024)} MiB 安全上限，已中止流读取以防内存溢出")
                }
                val line = source.readUtf8(lineEnd)
                source.skip(nl - lineEnd + 1L)
                return line
            }
            if (size > maxLineBytes) {
                throw IOException("SSE 单行超过 ${maxLineBytes / (1024 * 1024)} MiB 安全上限，已中止流读取以防内存溢出")
            }
            if (reachedEof) {
                if (size == 0L) return null
                val raw = source.readByteArray(size)
                var end = raw.size
                if (end > 0 && raw[end - 1] == crByte) end--
                return String(raw, 0, end, Charsets.UTF_8)
            }
            // Same non-blocking-per-line semantics as Okio readUtf8Line: wakes as soon as >=1 new byte is available,
            // never waits to accumulate maxLineBytes while lines are streaming.
            reachedEof = !source.request(size + 1L)
            scanFrom = size
        }
    }
}
