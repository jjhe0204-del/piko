@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.shared.media

import dev.piko.shared.media.proxy.LoopbackListeners
import dev.piko.shared.media.proxy.PikoMediaProxy
import dev.piko.shared.media.proxy.ProxyByteSource
import dev.piko.shared.media.proxy.ProxyReader
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readRemaining
import dev.piko.shared.media.ts.TsFmp4Remuxer
import io.ktor.utils.io.writeFully
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.AVFoundation.*
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.Foundation.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosAvPlayerMediaBridgeTest {
    @Test
    fun mpegTsAndMimeDetectionHandlesQueriesAndCases() {
        assertTrue(isMpegTsUrl("http://127.0.0.1:41234/abc/media.ts"))
        assertTrue(isMpegTsUrl("https://cdn.example.com/v/CLIP.TS?token=1"))
        assertTrue(isMpegTsUrl("/tmp/clip.m2ts"))
        assertFalse(isMpegTsUrl("http://127.0.0.1:41234/abc/media.mp4"))
        assertFalse(isMpegTsUrl("http://127.0.0.1:41234/abc/media"))

        assertEquals("video/mp2t", mimeTypeForMediaUrl("http://127.0.0.1:1234/t/media.ts"))
        assertEquals("video/mp4", mimeTypeForMediaUrl("http://127.0.0.1:1234/t/media.mp4"))
        assertEquals("video/quicktime", mimeTypeForMediaUrl("http://127.0.0.1:1234/t/media.mov"))
        assertEquals("audio/mp4", mimeTypeForMediaUrl("http://127.0.0.1:1234/t/media.m4a"))
        assertEquals("application/octet-stream", mimeTypeForMediaUrl("http://127.0.0.1:1234/t/media"))
    }

    @Test
    fun clipFeedPlaysOnlyAvPlayerFriendlyOriginals() {
        assertTrue(avPlayerPlaysOriginal("movie.mp4"))
        assertTrue(avPlayerPlaysOriginal("Holiday CLIP.MOV"))
        assertTrue(avPlayerPlaysOriginal("episode.m4v"))
        // 文件名里的 # 与 ? 不是 URL 片段或查询
        assertTrue(avPlayerPlaysOriginal("part #2 (what?).mp4"))
        assertFalse(avPlayerPlaysOriginal("movie.mkv"))
        assertFalse(avPlayerPlaysOriginal("movie.avi"))
        assertFalse(avPlayerPlaysOriginal("movie.mp4.part"))
        assertFalse(avPlayerPlaysOriginal("no-extension"))
        assertFalse(avPlayerPlaysOriginal(""))
    }

    @Test
    fun parseLoopbackAndRewriteHeadersPreserveRangeAndReplaceMime() {
        val target = parseLoopbackUrl("http://127.0.0.1:54321/tok/media.ts")
        assertNotNull(target)
        assertEquals(54321, target.port)
        assertEquals("/tok/media.ts", target.path)
        assertNull(parseLoopbackUrl("https://example.com/media.ts"))
        assertNull(parseLoopbackUrl("http://127.0.0.1:99999/media.ts"))

        val rewritten = rewriteResponseHeaders(
            listOf(
                "Content-Type" to "application/octet-stream",
                "Accept-Ranges" to "bytes",
                "Content-Length" to "1024",
                "Content-Range" to "bytes 0-1023/4096",
                "Connection" to "close",
            ),
            contentType = "video/mp2t",
        )
        assertEquals(
            listOf(
                "Content-Type" to "video/mp2t",
                "Accept-Ranges" to "bytes",
                "Content-Length" to "1024",
                "Content-Range" to "bytes 0-1023/4096",
            ),
            rewritten,
        )
    }

    @Test
    fun vodPlaylistContainsRequiredHlsTags() {
        val playlist = buildVodPlaylist("http://127.0.0.1:8080/abc/segment.ts", durationSeconds = 180L)
        assertTrue(playlist.startsWith("#EXTM3U\n"))
        assertTrue("#EXT-X-VERSION:3\n" in playlist)
        assertTrue("#EXT-X-TARGETDURATION:180\n" in playlist)
        assertTrue("#EXT-X-PLAYLIST-TYPE:VOD\n" in playlist)
        assertTrue("#EXTINF:180.0,\nhttp://127.0.0.1:8080/abc/segment.ts\n" in playlist)
        assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test
    fun bridgeWrapsLoopbackTsIntoHlsPlaylistAndRewritesSegmentMime() = runBlocking {
        val payload = ByteArray(188 * 4) { idx -> (idx % 251).toByte() }
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(payload), fileName = "clip.ts")
            val wrapped = bridge.wrap(stream.url, durationSeconds = 30L)
            try {
                assertTrue(wrapped.isHls)
                assertTrue(wrapped.playbackUrl.endsWith("/playlist.m3u8"))
                val m3u8 = httpGet(wrapped.playbackUrl)
                assertEquals(200, m3u8.status)
                assertEquals(IosAvPlayerMediaBridge.HLS_MIME_TYPE, m3u8.headers["content-type"])
                val bodyText = m3u8.body.decodeToString()
                val segmentLine = bodyText.lineSequence().firstOrNull { it.startsWith("http://127.0.0.1:") }
                assertNotNull(segmentLine)

                val ranged = httpGet(segmentLine, range = "bytes=0-187")
                assertEquals(206, ranged.status)
                assertEquals(IosAvPlayerMediaBridge.VIDEO_MP2T_MIME, ranged.headers["content-type"])
                assertEquals("bytes 0-187/${payload.size}", ranged.headers["content-range"])
                assertContentEquals(payload.copyOfRange(0, 188), ranged.body)
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }

    @Test
    fun fmp4PlaylistPointsAtInitSegment() {
        val playlist = buildFmp4VodPlaylist("http://127.0.0.1:8080/abc/init.mp4", "http://127.0.0.1:8080/abc/segment.m4s", 180L)
        assertTrue(playlist.startsWith("#EXTM3U\n"))
        assertTrue("#EXT-X-VERSION:7\n" in playlist)
        assertTrue("#EXT-X-MAP:URI=\"http://127.0.0.1:8080/abc/init.mp4\"\n" in playlist)
        assertTrue("#EXTINF:180.0,\nhttp://127.0.0.1:8080/abc/segment.m4s\n" in playlist)
        assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test
    fun hevcTsFromLoopbackProxyIsServedAsFmp4Hls() = runBlocking {
        val expected = remuxAll(TINY_HEVC_AAC_TS)
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(TINY_HEVC_AAC_TS), fileName = "clip.ts")
            val wrapped = bridge.wrap(stream.url, durationSeconds = 2L)
            try {
                assertServesFmp4Hls(wrapped.playbackUrl, expected)
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }

    @Test
    fun hevcTsLocalFileIsServedAsFmp4Hls() = runBlocking {
        val expected = remuxAll(TINY_HEVC_AAC_TS)
        val path = writeTempFile("piko-bridge-hevc.ts", TINY_HEVC_AAC_TS)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val wrapped = assertNotNull(bridge.wrapLocalTsFile(path, durationSeconds = 2L))
            try {
                assertServesFmp4Hls(wrapped.playbackUrl, expected)
            } finally {
                wrapped.close()
            }
        } finally {
            bridge.close()
            SystemFileSystem.delete(Path(path), mustExist = false)
        }
    }

    /** 转出来的 fMP4 真的能被 AVFoundation 解码：读出 hvc1 视频轨与音轨，并能取出一帧画面。 */
    @Test
    fun remuxedHevcDecodesWithAvFoundation() {
        val remuxed = remuxAll(TINY_HEVC_AAC_TS)
        val path = writeTempFile("piko-remux-hevc.mp4", remuxed.init + remuxed.media)
        try {
            val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path), options = null)
            val videoTracks = asset.tracksWithMediaType(AVMediaTypeVideo)
            assertEquals(1, videoTracks.size, "video tracks")
            val track = assertNotNull(videoTracks.first() as? AVAssetTrack)
            assertEquals(128.0, track.naturalSize.useContents { width })
            assertEquals(72.0, track.naturalSize.useContents { height })
            assertEquals(1, asset.tracksWithMediaType(AVMediaTypeAudio).size, "audio tracks")
            println("remuxed fMP4 duration according to AVFoundation: ${CMTimeGetSeconds(asset.duration)} s")
            val generator = AVAssetImageGenerator(asset = asset)
            val image = memScoped {
                val err = alloc<ObjCObjectVar<NSError?>>()
                err.value = null
                val frame = generator.copyCGImageAtTime(CMTimeMake(0, 1000), actualTime = null, error = err.ptr)
                assertNotNull(frame, "AVAssetImageGenerator failed: ${err.value?.localizedDescription}")
            }
            try {
                assertEquals(128uL, CGImageGetWidth(image))
            } finally {
                CGImageRelease(image)
            }
        } finally {
            SystemFileSystem.delete(Path(path), mustExist = false)
        }
    }

    /**
     * 端到端：AVPlayer 经桥播 HEVC 的 TS，要有画面、播放位置要往前走。修好之前这里只出声音：
     * 直接把 TS 当 HLS 给 AVPlayer，它一直到不了 readyToPlay，presentationSize 是 0，也取不到画面。
     *
     * 用无音轨的样本：模拟器的测试进程放不了音频，带音轨的内容（包括 ffmpeg 做的 fMP4、本地 MP4 文件）
     * 在这里一律报 CoreMediaErrorDomain -12746，与流本身无关。音轨能否被解析由上面的 AVFoundation 解码测试覆盖。
     */
    @Test
    fun avPlayerShowsVideoForHevcTsThroughBridge() = runBlocking {
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(TINY_HEVC_VIDEO_TS), fileName = "clip.ts")
            val wrapped = bridge.wrap(stream.url, durationSeconds = 2L)
            try {
                val url = assertNotNull(NSURL.URLWithString(wrapped.playbackUrl))
                val item = AVPlayerItem.playerItemWithAsset(AVURLAsset.URLAssetWithURL(url, options = null))
                val output = AVPlayerItemVideoOutput(pixelBufferAttributes = null)
                item.addOutput(output)
                val player = AVPlayer()
                player.muted = true
                player.replaceCurrentItemWithPlayerItem(item)
                player.play()
                var width = 0.0
                var frames = 0
                var position = 0.0
                val deadline = TimeSource.Monotonic.markNow() + 45.seconds
                while (deadline.hasNotPassedNow()) {
                    NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
                    if (item.status == AVPlayerItemStatusFailed) break
                    width = item.presentationSize.useContents { this.width }
                    position = maxOf(position, CMTimeGetSeconds(item.currentTime()))
                    val time = item.currentTime()
                    if (output.hasNewPixelBufferForItemTime(time)) {
                        output.copyPixelBufferForItemTime(time, itemTimeForDisplay = null)?.let {
                            frames++
                            CFRelease(it)
                        }
                    }
                    if (width > 0.0 && frames >= 5 && position > 1.0) break
                }
                player.pause()
                player.replaceCurrentItemWithPlayerItem(null)
                val failure = item.error?.let { "${it.domain} (${it.code}): ${it.localizedDescription}" }
                println("AVPlayer HEVC-over-bridge: status=${item.status} width=$width frames=$frames position=$position error=$failure")
                assertTrue(item.status != AVPlayerItemStatusFailed, "AVPlayerItem failed: $failure")
                assertEquals(AVPlayerItemStatusReadyToPlay, item.status, "AVPlayerItem never became ready")
                assertEquals(128.0, width, "presentationSize.width")
                assertTrue(frames >= 5, "only $frames decoded frames from AVPlayerItemVideoOutput")
                assertTrue(position > 1.0, "playback stuck at ${position}s")
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }

    @Test
    fun bridgeRewritesMp4LoopbackMimeType() = runBlocking {
        val payload = "ftypisom0123456789".encodeToByteArray()
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(payload), fileName = "movie.mp4")
            val wrapped = bridge.wrap(stream.url)
            try {
                assertFalse(wrapped.isHls)
                assertTrue(wrapped.playbackUrl.endsWith("/media.mp4"))
                val resp = httpGet(wrapped.playbackUrl)
                assertEquals(200, resp.status)
                assertEquals("video/mp4", resp.headers["content-type"])
                assertContentEquals(payload, resp.body)
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }

    /**
     * 应用挂起后系统收走了代理与桥的监听 socket（设备日志里整片 NSURLErrorDomain -1004，直到杀掉应用）。
     * 回到前台后两者都要在原端口重新监听，播放器手里的旧地址照样能播。
     */
    @Test
    fun bridgeAndProxyListenAgainOnTheirOldPortsWhenTheAppComesBack() = runBlocking {
        val payload = "ftypisom0123456789".encodeToByteArray()
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(payload), fileName = "movie.mp4")
            val wrapped = bridge.wrap(stream.url)
            try {
                assertEquals(200, httpGet(wrapped.playbackUrl).status)
                val bridgePort = assertNotNull(bridge.listener.activePort)
                val proxyPort = assertNotNull(proxy.listener.activePort)

                LoopbackListeners.onAppBackgrounded()
                bridge.listener.dropListenerForTest()
                proxy.listener.dropListenerForTest()
                val deadline = TimeSource.Monotonic.markNow() + 5.seconds
                while ((bridge.listener.activePort != null || proxy.listener.activePort != null) && deadline.hasNotPassedNow()) {
                    kotlinx.coroutines.delay(10)
                }
                assertTrue(runCatching { httpGet(wrapped.playbackUrl) }.isFailure, "dropped listener still answered")

                LoopbackListeners.onAppForegrounded()
                assertEquals(bridgePort, bridge.listener.activePort)
                assertEquals(proxyPort, proxy.listener.activePort)
                val resp = httpGet(wrapped.playbackUrl)
                assertEquals(200, resp.status)
                assertContentEquals(payload, resp.body)
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }

    /** 设备上更常见的是 accept 不报错、只是连接被拒：用自检结果模拟，回前台后同样在原端口重新监听。 */
    @Test
    fun bridgeThatStopsAnsweringIsReplacedWhenTheAppComesBack() = runBlocking {
        val payload = "ftypisom0123456789".encodeToByteArray()
        val proxy = PikoMediaProxy(Dispatchers.IO)
        val bridge = IosAvPlayerMediaBridge(Dispatchers.IO)
        try {
            val stream = proxy.register(MemoryByteSource(payload), fileName = "movie.mp4")
            val wrapped = bridge.wrap(stream.url)
            try {
                val port = assertNotNull(bridge.listener.activePort)
                bridge.listener.aliveCheck = { _, _ -> false }
                bridge.ensureListening()
                assertEquals(2, bridge.listener.bindCount)
                assertEquals(port, bridge.listener.activePort)
                assertContentEquals(payload, httpGet(wrapped.playbackUrl).body)
            } finally {
                wrapped.close()
                stream.close()
            }
        } finally {
            bridge.close()
            proxy.close()
        }
    }
}

private class Remuxed(val init: ByteArray, val media: ByteArray)

private fun remuxAll(ts: ByteArray): Remuxed {
    val remuxer = TsFmp4Remuxer()
    val fragments = remuxer.feed(ts) + remuxer.finish()
    return Remuxed(assertNotNull(remuxer.initSegment), concat(fragments))
}

private fun concat(parts: List<ByteArray>): ByteArray {
    val all = ByteArray(parts.sumOf { it.size })
    var at = 0
    for (part in parts) {
        part.copyInto(all, at)
        at += part.size
    }
    return all
}

private fun writeTempFile(name: String, bytes: ByteArray): String {
    val path = NSTemporaryDirectory().trimEnd('/') + "/" + name
    SystemFileSystem.sink(Path(path)).buffered().use { it.write(bytes) }
    return path
}

private suspend fun assertServesFmp4Hls(playlistUrl: String, expected: Remuxed) {
    val m3u8 = httpGet(playlistUrl)
    assertEquals(200, m3u8.status)
    assertEquals(IosAvPlayerMediaBridge.HLS_MIME_TYPE, m3u8.headers["content-type"])
    val text = m3u8.body.decodeToString()
    assertTrue("#EXT-X-VERSION:7\n" in text, text)
    val initUrl = assertNotNull(Regex("#EXT-X-MAP:URI=\"([^\"]+)\"").find(text)?.groupValues?.get(1), text)
    val segmentUrl = assertNotNull(text.lineSequence().firstOrNull { it.startsWith("http://127.0.0.1:") }, text)
    assertTrue(segmentUrl.endsWith("/segment.m4s"), segmentUrl)

    val init = httpGet(initUrl)
    assertEquals(200, init.status)
    assertEquals("video/mp4", init.headers["content-type"])
    assertContentEquals(expected.init, init.body)

    val segment = httpGet(segmentUrl)
    assertEquals(200, segment.status)
    assertEquals("video/mp4", segment.headers["content-type"])
    assertEquals("chunked", segment.headers["transfer-encoding"])
    assertContentEquals(expected.media, segment.body)
}

/** 解 chunked 编码的响应体。 */
private fun dechunk(raw: ByteArray): ByteArray {
    val parts = ArrayList<ByteArray>()
    var at = 0
    while (true) {
        var lineEnd = at
        while (lineEnd + 1 < raw.size && !(raw[lineEnd] == '\r'.code.toByte() && raw[lineEnd + 1] == '\n'.code.toByte())) lineEnd++
        require(lineEnd + 1 < raw.size) { "truncated chunked body" }
        val size = raw.decodeToString(at, lineEnd).substringBefore(';').trim().toInt(16)
        at = lineEnd + 2
        if (size == 0) break
        parts += raw.copyOfRange(at, at + size)
        at += size + 2
    }
    return concat(parts)
}

private data class SimpleHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

private suspend fun httpGet(url: String, range: String? = null): SimpleHttpResponse {
    val target = requireNotNull(parseLoopbackUrl(url)) { "Expected loopback URL: $url" }
    val selector = SelectorManager(Dispatchers.IO)
    try {
        val socket = aSocket(selector).tcp().connect("127.0.0.1", target.port)
        try {
            val out = socket.openWriteChannel(autoFlush = false)
            val req = buildString {
                append("GET ").append(target.path).append(" HTTP/1.1\r\n")
                append("Host: 127.0.0.1:").append(target.port).append("\r\n")
                if (range != null) append("Range: ").append(range).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.writeFully(req.encodeToByteArray())
            out.flush()
            val raw = socket.openReadChannel().readRemaining().readByteArray()
            val text = raw.decodeToString()
            val sep = text.indexOf("\r\n\r\n")
            val headerPart = if (sep >= 0) text.substring(0, sep) else text
            val bodyStart = if (sep >= 0) sep + 4 else raw.size
            val lines = headerPart.split("\r\n")
            val status = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val headers = HashMap<String, String>()
            lines.drop(1).forEach { line ->
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val body = raw.copyOfRange(bodyStart, raw.size)
            return SimpleHttpResponse(status, headers, if (headers["transfer-encoding"] == "chunked") dechunk(body) else body)
        } finally {
            socket.close()
        }
    } finally {
        selector.close()
    }
}

private class MemoryByteSource(private val data: ByteArray) : ProxyByteSource {
    override val size: Long get() = data.size.toLong()
    override suspend fun openReader(): ProxyReader = object : ProxyReader {
        private var pos = 0L
        override val position: Long get() = pos
        override suspend fun seekTo(position: Long) {
            pos = position.coerceIn(0L, size)
        }
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= size) return -1
            val count = minOf(length.toLong(), size - pos).toInt()
            data.copyInto(buffer, destinationOffset = offset, startIndex = pos.toInt(), endIndex = pos.toInt() + count)
            pos += count
            return count
        }
        override fun close() = Unit
    }
    override fun close() = Unit
}
