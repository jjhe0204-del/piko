package dev.piko.shared.media

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * iOS 的 AI 字幕音轨解码（AudioToolbox 读回调、TS 拆包）把短读当成文件尾。
 * 网络源一次往往只给几 KB，所以给它的读取必须读满。
 */
class RandomAccessReadFullyTest {
    /** 每次最多给 [chunk] 字节，像边下边给的网络源。 */
    private class TricklingSource(override val size: Long, private val chunk: Int) : RandomAccessMediaSource {
        var calls = 0

        override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            calls++
            if (position >= size) return -1
            val n = minOf(chunk.toLong(), length.toLong(), size - position).toInt()
            for (i in 0 until n) buffer[offset + i] = byteAt(position + i)
            return n
        }

        override fun close() = Unit

        fun expected(from: Long, count: Int) = ByteArray(count) { byteAt(from + it) }
    }

    private class StalledSource(override val size: Long) : RandomAccessMediaSource {
        var calls = 0

        override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            calls++
            return 0
        }

        override fun close() = Unit
    }

    @Test
    fun shortReadsAreJoinedUntilTheBufferIsFull() = runBlocking {
        // 首块只给 7 KB 正是设备日志里 AI 字幕失败时的情形
        val source = TricklingSource(size = 1_000_000, chunk = 7 * 1024)
        val buffer = ByteArray(48_128)
        val n = source.readFully(0, buffer, 0, buffer.size)
        assertEquals(buffer.size, n)
        assertContentEquals(source.expected(0, buffer.size), buffer)
        assertEquals(7, source.calls)
    }

    @Test
    fun readingStopsAtTheEndOfTheFile() = runBlocking {
        val source = TricklingSource(size = 1_000, chunk = 100)
        val buffer = ByteArray(564)
        val n = source.readFully(800, buffer, 0, buffer.size)
        assertEquals(200, n)
        assertContentEquals(source.expected(800, 200), buffer.copyOfRange(0, 200))
        assertEquals(-1, source.readFully(1_000, buffer, 0, buffer.size))
    }

    @Test
    fun offsetIntoTheBufferIsHonoured() = runBlocking {
        val source = TricklingSource(size = 10_000, chunk = 3)
        val buffer = ByteArray(20)
        assertEquals(10, source.readFully(5_000, buffer, 6, 10))
        assertContentEquals(source.expected(5_000, 10), buffer.copyOfRange(6, 16))
        assertEquals(0, source.readFully(5_000, buffer, 0, 0))
    }

    @Test
    fun aSourceThatReturnsNothingDoesNotSpinForever() = runBlocking {
        val source = StalledSource(size = 10_000)
        assertEquals(-1, source.readFully(0, ByteArray(100), 0, 100))
        assertEquals(1, source.calls)
    }
}

private fun byteAt(position: Long): Byte = ((position * 31 + 7) % 251).toByte()
