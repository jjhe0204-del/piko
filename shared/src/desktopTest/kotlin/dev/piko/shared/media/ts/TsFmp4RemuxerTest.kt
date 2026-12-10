package dev.piko.shared.media.ts

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TsFmp4RemuxerTest {
    private val sample: ByteArray by lazy { testdata("transcode-hevc-aac.ts") }

    /** 48 kHz 单声道、时间戳从 10 秒起的另一段，iOS 测试内嵌的也是它。 */
    private val tiny: ByteArray by lazy { testdata("tiny-hevc-aac.ts") }

    /** tiny-hevc-aac.ts 去掉音轨（ffmpeg -map 0:v -c copy -f mpegts）。 */
    private val videoOnly: ByteArray by lazy { testdata("tiny-hevc-video.ts") }

    private fun testdata(name: String): ByteArray =
        generateSequence(File(System.getProperty("user.dir")).canonicalFile) { it.parentFile }
            .map { it.resolve("testdata/media/$name") }
            .first { it.isFile }
            .readBytes()

    @Test
    fun outputDoesNotDependOnHowTheStreamIsChopped() {
        val whole = remux(sample, chunk = sample.size)
        for (chunk in intArrayOf(1, 187, 188, 1000, 65_536)) {
            val chopped = remux(sample, chunk)
            assertContentEquals(whole.init, chopped.init, "init, chunk=$chunk")
            assertContentEquals(whole.media, chopped.media, "media, chunk=$chunk")
        }
    }

    @Test
    fun initSegmentDescribesHevcAndAac() {
        val result = remux(sample, chunk = 4096)
        // 留一份在 build 下，便于用 ffprobe / ffmpeg 人工核对
        File("build/remux").apply { mkdirs() }.resolve("transcode-hevc-aac.mp4").writeBytes(result.init + result.media)
        val tinyResult = remux(tiny, chunk = tiny.size)
        File("build/remux/tiny-hevc-aac.mp4").writeBytes(tinyResult.init + tinyResult.media)
        val init = parseBoxes(result.init)
        assertEquals(listOf("ftyp", "moov"), init.map { it.type })
        val moov = init[1]
        val traks = moov.children.filter { it.type == "trak" }
        assertEquals(2, traks.size)
        val stsdVideo = traks[0].find("mdia", "minf", "stbl", "stsd")
        val hvc1 = assertNotNull(stsdVideo).childrenAt(8).single()
        assertEquals("hvc1", hvc1.type)
        val hvcC = parseBoxes(hvc1.body, 78).single()
        assertEquals("hvcC", hvcC.type)
        assertEquals(1, hvcC.body[0].toInt())
        assertEquals(3, hvcC.body[21].toInt() and 0x3, "lengthSizeMinusOne")
        assertEquals(3, hvcC.body[22].toInt(), "VPS, SPS, PPS")
        val stsdAudio = assertNotNull(traks[1].find("mdia", "minf", "stbl", "stsd"))
        assertEquals("mp4a", stsdAudio.childrenAt(8).single().type)
        assertNotNull(moov.find("mvex"))
        assertTrue(result.remuxer.hasAudio)
        assertEquals(true, result.remuxer.isHevc)
    }

    @Test
    fun samplesMatchTheDemuxerFromTheFirstKeyframe() = assertMatchesDemuxer(sample)

    @Test
    fun tinySampleMatchesTheDemuxerToo() = assertMatchesDemuxer(tiny)

    private fun assertMatchesDemuxer(stream: ByteArray) = runBlocking {
        val result = remux(stream, chunk = 4096)
        val parsed = parseFragments(result.media, stream)
        val expected = demux(stream)
        val firstKey = expected.indexOfFirst { it.video && it.keyframe }
        val video = expected.filter { it.video }.dropWhile { !it.keyframe }
        assertEquals(video.size, parsed.video.size, "video sample count")
        assertTrue(parsed.video.first().key)
        val dts0 = video.first().dtsUs
        video.zip(parsed.video).forEachIndexed { index, (want, got) ->
            assertContentEquals(stripParameterSets(want.data), got.data, "video sample $index")
            assertEquals(want.keyframe, got.key, "keyframe $index")
            assertClose(want.dtsUs - dts0, got.dts * 100 / 9, "dts $index")
            assertClose(want.ptsUs - dts0, got.pts * 100 / 9, "pts $index")
        }
        val keyPts = expected[firstKey].ptsUs
        // 第一个关键帧之前与之后到达的音频，都只留显示时间不早于它的。转换器按 90 kHz 刻度精确比较，
        // TsDemuxer 的微秒时间是截断过的，恰好与关键帧同时的那帧会早 1 µs，所以留 2 µs 余量
        val audioSorted = expected.filter { !it.video && it.ptsUs >= keyPts - 2 }
        assertEquals(audioSorted.size, parsed.audio.size, "audio frame count")
        audioSorted.zip(parsed.audio).forEachIndexed { index, (want, got) ->
            assertContentEquals(want.data, got.data, "audio frame $index")
        }
        // 音频起点与视频共用时间原点
        assertClose(audioSorted.first().ptsUs - dts0, parsed.audioFirstTime * 1_000_000L / parsed.audioTimescale, "audio start", toleranceUs = 1_000)
    }

    @Test
    fun mediaTimelineIsContinuousAcrossFragments() {
        val parsed = parseFragments(remux(sample, chunk = 4096).media, sample)
        assertTrue(parsed.fragments > 1, "fragments=${parsed.fragments}")
        assertEquals(0L, parsed.video.first().dts)
        parsed.video.zipWithNext().forEach { (a, b) -> assertEquals(b.dts, a.dts + a.duration) }
        parsed.audioRuns.zipWithNext().forEach { (a, b) -> assertEquals(b.first, a.first + a.second * 1024L, "audio fragment gap/overlap") }
    }

    @Test
    fun streamJoinedMidwayStartsAtTheNextKeyframe() {
        val offset = sample.size / 3 / 188 * 188
        val joined = sample.copyOfRange(offset, sample.size)
        val result = remux(joined, chunk = 4096)
        File("build/remux").apply { mkdirs() }.resolve("joined-midway.ts").writeBytes(joined)
        File("build/remux/joined-midway.mp4").writeBytes(result.init + result.media)
        assertNotNull(result.init)
        val parsed = parseFragments(result.media, sample)
        assertTrue(parsed.video.isNotEmpty())
        assertTrue(parsed.video.first().key)
        assertEquals(0L, parsed.video.first().dts)
        // 从 CRA 开始：引用开始点之前画面的 RASL 帧被丢掉，留下的帧都不早于这个关键帧显示
        assertEquals(21, firstSliceType(parsed.video.first().data), "this cut starts at a CRA")
        assertTrue(parsed.video.none { firstSliceType(it.data) in 8..9 && it.pts < parsed.video.first().pts }, "RASL frames left in")
        assertTrue(parsed.video.all { it.pts >= parsed.video.first().pts })
    }

    @Test
    fun forcedAudioChoiceIsHonoured() {
        val withoutAudio = TsFmp4Remuxer(audio = false)
        val media = withoutAudio.feed(sample) + withoutAudio.finish()
        assertFalse(withoutAudio.hasAudio)
        val traks = parseBoxes(assertNotNull(withoutAudio.initSegment))[1].children.filter { it.type == "trak" }
        assertEquals(1, traks.size)
        assertTrue(parseFragments(media.flatten(), sample).audio.isEmpty())
    }

    @Test
    fun videoOnlyStreamGetsAVideoOnlyInit() = runBlocking {
        // 没告诉它有没有音轨（audio = null）：短片到结尾都没等到音频，就只描述视频轨
        val result = remux(videoOnly, chunk = 4096)
        assertFalse(result.remuxer.hasAudio)
        val traks = parseBoxes(result.init)[1].children.filter { it.type == "trak" }
        assertEquals(1, traks.size)
        val parsed = parseFragments(result.media, videoOnly)
        assertTrue(parsed.audio.isEmpty())
        val video = demux(videoOnly).filter { it.video }.dropWhile { !it.keyframe }
        assertEquals(video.size, parsed.video.size, "video sample count")
        video.zip(parsed.video).forEachIndexed { index, (want, got) ->
            assertContentEquals(stripParameterSets(want.data), got.data, "video sample $index")
        }
    }

    @Test
    fun h264ProgramIsReportedAsNotHevc() {
        val remuxer = TsFmp4Remuxer()
        remuxer.feed(patPacket() + pmtPacket(streamType = 0x1B))
        assertEquals(false, remuxer.isHevc)
        assertNull(remuxer.initSegment)
    }

    @Test
    fun garbageDoesNotProduceAnything() {
        val remuxer = TsFmp4Remuxer()
        val out = remuxer.feed(ByteArray(10_000) { (it * 31).toByte() }) + remuxer.finish()
        assertTrue(out.isEmpty())
        assertNull(remuxer.isHevc)
        assertNull(remuxer.initSegment)
    }

    // ---- 工具 ----

    private class Result(val remuxer: TsFmp4Remuxer, val init: ByteArray, val media: ByteArray)

    private fun remux(bytes: ByteArray, chunk: Int): Result {
        val remuxer = TsFmp4Remuxer()
        val out = ArrayList<ByteArray>()
        var at = 0
        while (at < bytes.size) {
            val n = minOf(chunk, bytes.size - at)
            out += remuxer.feed(bytes, at, n)
            at += n
        }
        out += remuxer.finish()
        return Result(remuxer, assertNotNull(remuxer.initSegment), out.flatten())
    }

    private fun List<ByteArray>.flatten(): ByteArray {
        val all = ByteArray(sumOf { it.size })
        var at = 0
        forEach {
            it.copyInto(all, at)
            at += it.size
        }
        return all
    }

    private suspend fun demux(bytes: ByteArray): List<TsSample> {
        val demuxer = TsDemuxer(bytes.size.toLong()) { position, buffer, offset, length ->
            if (position >= bytes.size) -1 else {
                val n = minOf(length.toLong(), bytes.size - position).toInt()
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
                n
            }
        }
        val info = assertNotNull(demuxer.probe())
        val samples = ArrayList<TsSample>()
        demuxer.samples(info, 0L) { samples += it; true }
        return samples
    }

    /** TsDemuxer 交出的是 Annex B 的访问单元：改成长度前缀并去掉参数集与分隔符，与 fMP4 样本比。 */
    private fun stripParameterSets(annexB: ByteArray): ByteArray {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= annexB.size) {
            if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte()) {
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        val out = java.io.ByteArrayOutputStream()
        starts.forEachIndexed { index, start ->
            var end = if (index + 1 < starts.size) starts[index + 1] - 3 else annexB.size
            while (end > start && annexB[end - 1] == 0.toByte()) end--
            val type = (annexB[start].toInt() ushr 1) and 0x3F
            if (end - start >= 2 && type !in 32..35) {
                val length = end - start
                out.write(byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()))
                out.write(annexB, start, length)
            }
        }
        return out.toByteArray()
    }

    /** 长度前缀样本里第一个 slice NAL 的类型。 */
    private fun firstSliceType(sample: ByteArray): Int {
        var at = 0
        while (at + 5 <= sample.size) {
            val length = u32(sample, at).toInt()
            val type = (sample[at + 4].toInt() ushr 1) and 0x3F
            if (type < 32) return type
            at += 4 + length
        }
        return -1
    }

    private fun assertClose(expected: Long, actual: Long, message: String, toleranceUs: Long = 20) {
        assertTrue(abs(expected - actual) <= toleranceUs, "$message: expected $expected, got $actual")
    }

    private class Box(val type: String, val body: ByteArray, val children: List<Box>) {
        fun find(vararg path: String): Box? {
            var current: Box = this
            for (type in path) current = current.children.firstOrNull { it.type == type } ?: return null
            return current
        }

        /** 跳过 [skip] 字节的头部字段后，把余下的当成子盒子读。 */
        fun childrenAt(skip: Int): List<Box> = parseBoxes(body, skip)
    }

    private class VideoOut(val dts: Long, val pts: Long, val duration: Long, val key: Boolean, val data: ByteArray)

    private class AudioOut(val data: ByteArray)

    private class Parsed(
        val video: List<VideoOut>,
        val audio: List<AudioOut>,
        /** 每个音频分片的 (tfdt, 帧数)。 */
        val audioRuns: List<Pair<Long, Int>>,
        val fragments: Int,
        val audioFirstTime: Long,
        val audioTimescale: Long,
    )

    private fun parseFragments(media: ByteArray, stream: ByteArray): Parsed {
        val video = ArrayList<VideoOut>()
        val audio = ArrayList<AudioOut>()
        val audioRuns = ArrayList<Pair<Long, Int>>()
        var fragments = 0
        var audioFirst = -1L
        var at = 0
        while (at < media.size) {
            val size = u32(media, at).toInt()
            val type = String(media, at + 4, 4, Charsets.US_ASCII)
            if (type == "moof") {
                fragments++
                val moofStart = at
                for (traf in parseBoxes(media.copyOfRange(at + 8, at + size)).filter { it.type == "traf" }) {
                    val track = u32(traf.children.first { it.type == "tfhd" }.body, 4).toInt()
                    val base = u64(traf.children.first { it.type == "tfdt" }.body, 4)
                    val trun = traf.children.first { it.type == "trun" }.body
                    val version = trun[0].toInt()
                    val flags = u32(trun, 0).toInt() and 0xFFFFFF
                    val count = u32(trun, 4).toInt()
                    var dataAt = moofStart + u32(trun, 8).toInt()
                    var p = 12
                    var time = base
                    if (track != 1) audioRuns += base to count
                    repeat(count) {
                        val duration = if (flags and 0x100 != 0) u32(trun, p).also { p += 4 } else 0L
                        val sampleSize = u32(trun, p).toInt().also { p += 4 }
                        val sampleFlags = if (flags and 0x400 != 0) u32(trun, p).toInt().also { p += 4 } else 0
                        val cto = if (flags and 0x800 != 0) {
                            (if (version == 1) u32(trun, p).toInt().toLong() else u32(trun, p)).also { p += 4 }
                        } else {
                            0L
                        }
                        val data = media.copyOfRange(dataAt, dataAt + sampleSize)
                        dataAt += sampleSize
                        if (track == 1) {
                            video += VideoOut(time, time + cto, duration, sampleFlags and 0x00010000 == 0, data)
                        } else {
                            if (audioFirst < 0) audioFirst = time
                            audio += AudioOut(data)
                        }
                        time += duration
                    }
                }
            }
            at += size
        }
        return Parsed(video, audio, audioRuns, fragments, audioFirst, if (audio.isNotEmpty()) audioTimescaleOf(stream) else 1L)
    }

    private fun audioTimescaleOf(stream: ByteArray): Long {
        val init = parseBoxes(remux(stream, stream.size).init)
        val mdhd = assertNotNull(init[1].children.filter { it.type == "trak" }[1].find("mdia", "mdhd"))
        return u32(mdhd.body, 12)
    }

    private companion object {
        val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "mvex", "dinf", "moof", "traf")

        fun parseBoxes(bytes: ByteArray, from: Int = 0): List<Box> {
            val boxes = ArrayList<Box>()
            var at = from
            while (at + 8 <= bytes.size) {
                val size = u32(bytes, at).toInt()
                require(size >= 8 && at + size <= bytes.size) { "bad box size $size at $at" }
                val type = String(bytes, at + 4, 4, Charsets.US_ASCII)
                val body = bytes.copyOfRange(at + 8, at + size)
                boxes += Box(type, body, if (type in CONTAINERS) parseBoxes(body) else emptyList())
                at += size
            }
            require(at == bytes.size) { "trailing bytes after boxes" }
            return boxes
        }

        fun u32(bytes: ByteArray, at: Int): Long =
            ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
                ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)

        fun u64(bytes: ByteArray, at: Int): Long = (u32(bytes, at) shl 32) or u32(bytes, at + 4)

        fun patPacket(): ByteArray = tsPacket(pid = 0, section = byteArrayOf(0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, 0x00, 0x01, 0xF0.toByte(), 0x00, 0, 0, 0, 0))

        fun pmtPacket(streamType: Int): ByteArray = tsPacket(
            pid = 0x1000,
            section = byteArrayOf(
                0x02, 0xB0.toByte(), 0x12, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00,
                streamType.toByte(), 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00,
                0, 0, 0, 0,
            ),
        )

        private fun tsPacket(pid: Int, section: ByteArray): ByteArray = ByteArray(188) { 0xFF.toByte() }.also {
            it[0] = 0x47
            it[1] = (0x40 or (pid ushr 8)).toByte()
            it[2] = pid.toByte()
            it[3] = 0x10
            it[4] = 0 // pointer_field
            section.copyInto(it, 5)
        }
    }
}
