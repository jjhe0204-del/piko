package dev.piko.shared.media.ts

import kotlin.math.abs

/**
 * 把 PikPak 转码档那种 MPEG-TS（HEVC 视频 + ADTS 的 AAC）边读边转封装成分片 MP4（fMP4），不转码。
 *
 * 为 iOS 而写：AVPlayer 解不了 TS 里的 HEVC，走 HLS 播转码切片时只出声音、画面全黑。Apple 的 HLS 要求 HEVC
 * 装在 fMP4 里（`hvc1` 样本描述，参数集放在 `hvcC`），于是把 TS 拆成样本，重新装进 `moof` + `mdat`。
 *
 * 用法：按到达顺序 [feed] TS 字节（怎么切都行）。[initSegment] 就绪后作 HLS 的 `#EXT-X-MAP`；
 * [feed] 与 [finish] 返回的是媒体分片，按顺序拼起来就是一个媒体段。同样的字节每次转出的结果相同，
 * 所以初始化段与媒体段可以分两次读同一条流各转各的。
 *
 * - 只认一路 HEVC（stream_type 0x24）与至多一路 ADTS 的 AAC（0x0F）。节目表里的视频不是 HEVC 时 [isHevc] 为 false，
 *   调用方照旧交 TS 给播放器（H.264 的 TS AVPlayer 本来就能播）。
 * - 视频从第一个带齐 VPS/SPS/PPS 的关键帧起，之前的帧与更早的音频丢掉。时间轴从这个关键帧的解码时间起算为 0，
 *   与 AVPlayer 播 TS 切片时“从 0 起的短文件”一致（见 PreparedClip）。
 * - 每到一个关键帧、或攒满约 1 秒视频，交出一个分片；最后一帧的时长要等下一帧的时间，所以总留着最新的一帧。
 * - continuity counter 断了的 PES 整个丢掉，PTS 的 33 位回绕按就近方向展开。
 *
 * @param audio 强制有没有音轨：null 时按节目表与流里的 ADTS 头决定；读媒体段时传入初始化段那次的结论，保证两边轨道一致。
 */
class TsFmp4Remuxer(private val audio: Boolean? = null) {

    /** 节目表里的视频是不是 HEVC。还没读到节目表时为 null。 */
    var isHevc: Boolean? = null
        private set

    /** ftyp + moov。视频参数集与（若有）音频参数都读到后才有。 */
    var initSegment: ByteArray? = null
        private set

    /** 初始化段里有没有音轨，[initSegment] 就绪后才有意义。 */
    val hasAudio: Boolean get() = audioConfig != null

    private val carry = ByteArray(PACKET)
    private var carried = 0

    private var pmtPid = -1
    private var videoPid = -1
    private var audioPid = -1
    private val assembler = PesAssembler()

    private var videoConfig: HevcDecoderConfig? = null
    private var audioConfig: AacConfig? = null
    private var audioEnabled = audio != false
    private var videoPesWithoutAudioConfig = 0

    private var timeReference: Long? = null
    private var origin: Long? = null
    private var firstKeyPts = 0L

    /**
     * 从 CRA（或带前导图像的 BLA）开始时，紧随其后的 RASL 帧引用的是开始点之前的画面，永远解不出来，
     * 解码器本来也不输出它们。直接丢掉，免得 AVPlayer 在开头遇到坏帧。遇到第一个非前导帧后就不再丢。
     */
    private var droppingRasl = false

    private val pendingAudio = ArrayList<AudioFrame>()
    private val videoQueue = ArrayList<VideoSample>()
    private val audioQueue = ArrayList<AudioFrame>()
    private var lastVideoDuration = DEFAULT_VIDEO_DURATION
    private var sequence = 0

    /** 下一个音频分片按样本数累加应在的起点（以采样率为时基）；与 PTS 换算差出半帧以上才说明流有缺口，改用 PTS。 */
    private var nextAudioTicks: Long? = null

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = offset
        val end = offset + length
        while (at < end) {
            if (carried == 0) {
                // 包边界上不是同步字节就往后找，切片总是按包对齐，这里只为容错
                if (bytes[at] != SYNC) {
                    at++
                    continue
                }
                if (end - at >= PACKET) {
                    onPacket(bytes, at, out)
                    at += PACKET
                    continue
                }
            }
            val take = minOf(PACKET - carried, end - at)
            bytes.copyInto(carry, carried, at, at + take)
            carried += take
            at += take
            if (carried == PACKET) {
                carried = 0
                onPacket(carry, 0, out)
            }
        }
        return out
    }

    /** 流读完了：交出还拼着的 PES 与留着的最后几帧。 */
    fun finish(): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (pes in assembler.drain()) onPes(pes, out)
        if (initSegment != null) flush(nextVideoDts = null, out)
        return out
    }

    private fun onPacket(bytes: ByteArray, at: Int, out: MutableList<ByteArray>) {
        val packet = Packet(bytes, at)
        // 只有适配域、没有负载的包（或适配域长度是乱码）没有可读的内容
        if (!packet.hasPayload) return
        when (val pid = packet.pid) {
            0 -> if (packet.start && pmtPid < 0) pmtPid = parsePat(packet)
            pmtPid -> if (packet.start && isHevc == null) parsePmt(packet)
            videoPid, audioPid -> if (pid >= 0 && isHevc == true) assembler.feed(packet)?.let { onPes(it, out) }
        }
    }

    private fun onPes(pes: Pes, out: MutableList<ByteArray>) {
        if (pes.pid == videoPid) onVideo(pes, out) else if (pes.pid == audioPid && audioEnabled) onAudio(pes, out)
    }

    private fun onVideo(pes: Pes, out: MutableList<ByteArray>) {
        val dts = unwrap(pes.dtsTicks)
        val pts = unwrap(pes.ptsTicks)
        val nals = nalUnits(pes.payload)
        val key = nals.any { it.type in HEVC_IRAP }
        val pictureType = nals.firstOrNull { it.type < HEVC_VPS }?.type ?: return
        if (videoConfig == null) {
            if (!key) return
            val config = HevcDecoderConfig.from(pes.payload, nals) ?: return
            videoConfig = config
            origin = dts
            firstKeyPts = pts
            droppingRasl = pictureType in HEVC_IRAP_WITH_RASL
            pendingAudio.filter { it.pts >= pts }.forEach(audioQueue::add)
            pendingAudio.clear()
        } else if (droppingRasl) {
            if (pictureType in HEVC_RASL) return
            if (pictureType !in HEVC_RADL) droppingRasl = false
        }
        if (audioConfig == null && audioPid >= 0 && audioEnabled) videoPesWithoutAudioConfig++
        val data = lengthPrefixed(pes.payload, nals)
        if (data.isEmpty()) return
        val sample = VideoSample(dts, pts, key, data)
        if (initSegment == null && !tryBuildInit()) {
            videoQueue += sample
            return
        }
        val first = videoQueue.firstOrNull()
        if (first != null && (key || dts - first.dts >= FRAGMENT_TICKS)) flush(nextVideoDts = dts, out)
        videoQueue += sample
    }

    private fun onAudio(pes: Pes, out: MutableList<ByteArray>) {
        val pts = unwrap(pes.ptsTicks)
        val frames = adtsFrames(pes.payload)
        if (frames.isEmpty()) return
        if (audioConfig == null) audioConfig = AacConfig.fromAdts(pes.payload) ?: return
        val rate = audioConfig!!.sampleRate
        frames.forEachIndexed { index, frame ->
            val time = pts + index * AAC_FRAME_SAMPLES * 90_000L / rate
            when {
                videoConfig == null -> {
                    pendingAudio += AudioFrame(time, frame)
                    // 迟迟等不到关键帧时只留最近的几秒，免得探测时无限堆积
                    if (pendingAudio.size > MAX_PENDING_AUDIO) pendingAudio.removeAt(0)
                }
                time >= firstKeyPts -> audioQueue += AudioFrame(time, frame)
            }
        }
        if (initSegment == null) tryBuildInit()
    }

    /** 视频参数集到手、音频要么不要要么也到手，就生成初始化段。迟迟等不到音频头就不要音轨。 */
    private fun tryBuildInit(): Boolean {
        val video = videoConfig ?: return false
        val wantAudio = when (audio) {
            false -> false
            true -> true
            null -> audioPid >= 0 && (audioConfig != null || videoPesWithoutAudioConfig <= MAX_VIDEO_PES_BEFORE_AUDIO)
        }
        if (wantAudio && audioConfig == null) return false
        if (!wantAudio) {
            audioEnabled = false
            audioConfig = null
            audioQueue.clear()
        }
        initSegment = Fmp4Boxes.initSegment(video, audioConfig)
        return true
    }

    /**
     * 交出一个分片：排着的视频帧（最后一帧的时长用 [nextVideoDts] 算，流尾时沿用上一帧的时长），
     * 与时间早于下一帧的音频帧（流尾时全部）。
     */
    private fun flush(nextVideoDts: Long?, out: MutableList<ByteArray>) {
        val base = origin ?: return
        if (videoQueue.isEmpty() && (nextVideoDts != null || audioQueue.isEmpty())) return
        val video = videoQueue.toList()
        videoQueue.clear()
        val durations = IntArray(video.size) { index ->
            val next = if (index + 1 < video.size) video[index + 1].dts else nextVideoDts
            val delta = next?.let { it - video[index].dts } ?: lastVideoDuration.toLong()
            (if (delta in 1..MAX_SAMPLE_TICKS) delta.toInt() else lastVideoDuration).also { lastVideoDuration = it }
        }
        val audioConfig = audioConfig
        val audioFrames = if (audioConfig == null) {
            emptyList()
        } else {
            val cut = if (nextVideoDts == null) audioQueue.size else audioQueue.indexOfFirst { it.pts >= nextVideoDts }.let { if (it < 0) audioQueue.size else it }
            val taken = audioQueue.subList(0, cut)
            taken.toList().also { taken.clear() }
        }
        if (video.isEmpty() && audioFrames.isEmpty()) return
        // 逐分片由 PTS 换算会有 ±1 个样本的截断误差，前后分片就会重叠或留缝，所以按累加的样本数接上
        val audioBase = audioFrames.firstOrNull()?.let { first ->
            val fromPts = audioConfig!!.ticks(first.pts - base)
            val continued = nextAudioTicks
            val start = if (continued != null && abs(fromPts - continued) <= AAC_FRAME_SAMPLES / 2) continued else fromPts
            nextAudioTicks = start + audioFrames.size.toLong() * AAC_FRAME_SAMPLES
            start
        } ?: 0L
        sequence++
        out += Fmp4Boxes.fragment(
            sequence = sequence,
            video = video,
            videoDurations = durations,
            videoBase = video.firstOrNull()?.let { it.dts - base } ?: 0L,
            audio = audioFrames,
            audioBase = audioBase,
        )
    }

    private fun unwrap(ticks: Long): Long {
        val reference = timeReference ?: return ticks.also { timeReference = it }
        val diff = (ticks - reference).mod(WRAP)
        val unwrapped = reference + if (diff >= WRAP / 2) diff - WRAP else diff
        timeReference = unwrapped
        return unwrapped
    }

    private fun parsePat(packet: Packet): Int {
        val section = packet.payloadStart + 1 + packet.byte(packet.payloadStart)
        if (section + 8 > PACKET) return -1
        var at = section + 8
        val end = section + 3 + (((packet.byte(section + 1) and 0x0F) shl 8) or packet.byte(section + 2)) - 4
        while (at + 4 <= end && at + 4 <= PACKET) {
            val program = (packet.byte(at) shl 8) or packet.byte(at + 1)
            if (program != 0) return ((packet.byte(at + 2) and 0x1F) shl 8) or packet.byte(at + 3)
            at += 4
        }
        return -1
    }

    private fun parsePmt(packet: Packet) {
        val section = packet.payloadStart + 1 + packet.byte(packet.payloadStart)
        if (section + 12 > PACKET || packet.byte(section) != 0x02) return
        val end = section + 3 + (((packet.byte(section + 1) and 0x0F) shl 8) or packet.byte(section + 2)) - 4
        val programInfo = ((packet.byte(section + 10) and 0x0F) shl 8) or packet.byte(section + 11)
        var at = section + 12 + programInfo
        var videoStream = -1
        var videoType = -1
        var audioStream = -1
        while (at + 5 <= end && at + 5 <= PACKET) {
            val type = packet.byte(at)
            val pid = ((packet.byte(at + 1) and 0x1F) shl 8) or packet.byte(at + 2)
            if (type in VIDEO_STREAM_TYPES && videoStream < 0) {
                videoStream = pid
                videoType = type
            }
            if (type == STREAM_AAC_ADTS && audioStream < 0) audioStream = pid
            at += 5 + (((packet.byte(at + 3) and 0x0F) shl 8) or packet.byte(at + 4))
        }
        if (videoStream < 0) return
        videoPid = videoStream
        audioPid = audioStream
        isHevc = videoType == STREAM_HEVC
    }

    private class VideoSample(val dts: Long, val pts: Long, val key: Boolean, val data: ByteArray)

    private class AudioFrame(val pts: Long, val data: ByteArray)

    /** AAC 的 AudioSpecificConfig 与采样率、声道，由第一个 ADTS 头换算。 */
    private class AacConfig(val asc: ByteArray, val sampleRate: Int, val channels: Int) {
        /** 90 kHz 刻度换成以采样率为时基的刻度。 */
        fun ticks(ticks90k: Long): Long = ticks90k * sampleRate / 90_000L

        companion object {
            fun fromAdts(payload: ByteArray): AacConfig? {
                if (payload.size < 7 || payload[0] != 0xFF.toByte() || payload[1].toInt() and 0xF0 != 0xF0) return null
                val objectType = ((payload[2].toInt() ushr 6) and 0x3) + 1
                val frequencyIndex = (payload[2].toInt() ushr 2) and 0xF
                val channels = ((payload[2].toInt() and 0x1) shl 2) or ((payload[3].toInt() ushr 6) and 0x3)
                val rate = ADTS_RATES.getOrNull(frequencyIndex) ?: return null
                val asc = byteArrayOf(
                    ((objectType shl 3) or (frequencyIndex ushr 1)).toByte(),
                    (((frequencyIndex and 1) shl 7) or (channels shl 3)).toByte(),
                )
                return AacConfig(asc, rate, channels)
            }
        }
    }

    /** HEVC 的参数集与写 `hvcC`、样本描述要的字段，读自 SPS。 */
    private class HevcDecoderConfig(
        val vps: ByteArray,
        val sps: ByteArray,
        val pps: ByteArray,
        /** profile_tier_level 开头 12 字节：profile_space 到 general_level_idc，hvcC 原样照抄。 */
        val generalProfile: ByteArray,
        val chromaFormat: Int,
        val bitDepthLumaMinus8: Int,
        val bitDepthChromaMinus8: Int,
        val temporalLayers: Int,
        val temporalIdNested: Boolean,
        val width: Int,
        val height: Int,
    ) {
        companion object {
            fun from(accessUnit: ByteArray, nals: List<Nal>): HevcDecoderConfig? {
                val vps = nals.firstOrNull { it.type == HEVC_VPS } ?: return null
                val sps = nals.firstOrNull { it.type == HEVC_SPS } ?: return null
                val pps = nals.firstOrNull { it.type == HEVC_PPS } ?: return null
                val spsBytes = accessUnit.copyOfRange(sps.start, sps.end)
                return runCatching {
                    val rbsp = unescape(spsBytes)
                    val bits = BitReader(rbsp, startByte = 2)
                    bits.skip(4)
                    val maxSubLayersMinus1 = bits.read(3)
                    val nested = bits.read(1) == 1
                    val generalProfile = rbsp.copyOfRange(3, 15)
                    bits.skip(96)
                    val profilePresent = BooleanArray(maxSubLayersMinus1)
                    val levelPresent = BooleanArray(maxSubLayersMinus1)
                    for (i in 0 until maxSubLayersMinus1) {
                        profilePresent[i] = bits.read(1) == 1
                        levelPresent[i] = bits.read(1) == 1
                    }
                    if (maxSubLayersMinus1 > 0) for (i in maxSubLayersMinus1 until 8) bits.skip(2)
                    for (i in 0 until maxSubLayersMinus1) {
                        if (profilePresent[i]) bits.skip(88)
                        if (levelPresent[i]) bits.skip(8)
                    }
                    bits.ue()
                    val chroma = bits.ue()
                    if (chroma == 3) bits.skip(1)
                    var width = bits.ue()
                    var height = bits.ue()
                    if (bits.read(1) == 1) {
                        val subWidth = if (chroma == 1 || chroma == 2) 2 else 1
                        val subHeight = if (chroma == 1) 2 else 1
                        width -= subWidth * (bits.ue() + bits.ue())
                        height -= subHeight * (bits.ue() + bits.ue())
                    }
                    val lumaMinus8 = bits.ue()
                    val chromaMinus8 = bits.ue()
                    require(width > 0 && height > 0 && chroma in 0..3 && lumaMinus8 in 0..7 && chromaMinus8 in 0..7)
                    HevcDecoderConfig(
                        vps = accessUnit.copyOfRange(vps.start, vps.end),
                        sps = spsBytes,
                        pps = accessUnit.copyOfRange(pps.start, pps.end),
                        generalProfile = generalProfile,
                        chromaFormat = chroma,
                        bitDepthLumaMinus8 = lumaMinus8,
                        bitDepthChromaMinus8 = chromaMinus8,
                        temporalLayers = maxSubLayersMinus1 + 1,
                        temporalIdNested = nested,
                        width = width,
                        height = height,
                    )
                }.getOrNull()
            }

            // 去掉防竞争字节：00 00 03 里的 03
            private fun unescape(nal: ByteArray): ByteArray {
                val out = ByteArray(nal.size)
                var size = 0
                var zeros = 0
                for (byte in nal) {
                    if (zeros >= 2 && byte == 3.toByte()) {
                        zeros = 0
                        continue
                    }
                    out[size++] = byte
                    zeros = if (byte == 0.toByte()) zeros + 1 else 0
                }
                return out.copyOf(size)
            }
        }
    }

    private class BitReader(private val bytes: ByteArray, startByte: Int) {
        private var position = startByte * 8

        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                require(position / 8 < bytes.size) { "SPS truncated" }
                val bit = (bytes[position / 8].toInt() ushr (7 - position % 8)) and 1
                value = (value shl 1) or bit
                position++
            }
            return value
        }

        fun skip(count: Int) {
            position += count
        }

        fun ue(): Int {
            var zeros = 0
            while (read(1) == 0) {
                zeros++
                require(zeros < 32) { "Exp-Golomb code too long" }
            }
            return (1 shl zeros) - 1 + read(zeros)
        }
    }

    /** 一个 TS 包的视图，不复制。 */
    private class Packet(val bytes: ByteArray, val at: Int) {
        fun byte(offset: Int): Int = bytes[at + offset].toInt() and 0xFF
        val pid: Int get() = ((byte(1) and 0x1F) shl 8) or byte(2)
        val start: Boolean get() = byte(1) and 0x40 != 0
        val continuity: Int get() = byte(3) and 0x0F
        private val adaptation: Int get() = (byte(3) ushr 4) and 0x3
        val payloadStart: Int get() = if (adaptation and 0x2 != 0) 5 + byte(4) else 4
        val hasPayload: Boolean get() = adaptation and 0x1 != 0 && payloadStart < PACKET

        fun payload(): ByteArray = bytes.copyOfRange(at + payloadStart, at + PACKET)
    }

    /** 时间戳是 90 kHz 的原始值，未展开回绕。 */
    private class Pes(val pid: Int, val ptsTicks: Long, val dtsTicks: Long, val payload: ByteArray)

    /**
     * 按 PID 把包拼成 PES：下一个 PES 起头时，上一个才算完整。continuity counter 跳号说明丢了包，
     * 正在拼的那个 PES 缺了字节，整个丢掉；计数不变的是重复包，跳过。与 TsDemuxer 同一套规则。
     */
    private class PesAssembler {
        private class Pending(val parts: MutableList<ByteArray>, var broken: Boolean = false)

        private val open = HashMap<Int, Pending>()
        private val counters = HashMap<Int, Int>()

        fun feed(packet: Packet): Pes? {
            if (!packet.hasPayload) return null
            val last = counters.put(packet.pid, packet.continuity)
            if (last == packet.continuity) return null
            if (last != null && packet.continuity != (last + 1) and 0x0F) open[packet.pid]?.broken = true
            val finished = if (packet.start) open.remove(packet.pid)?.let { build(packet.pid, it) } else null
            if (packet.start) {
                open[packet.pid] = Pending(mutableListOf(packet.payload()))
            } else {
                open[packet.pid]?.parts?.add(packet.payload())
            }
            return finished
        }

        fun drain(): List<Pes> = open.entries.mapNotNull { (pid, pending) -> build(pid, pending) }.also { open.clear() }

        private fun build(pid: Int, pending: Pending): Pes? {
            if (pending.broken) return null
            val bytes = ByteArray(pending.parts.sumOf { it.size })
            var at = 0
            for (part in pending.parts) {
                part.copyInto(bytes, at)
                at += part.size
            }
            if (bytes.size < 14 || bytes[0] != 0.toByte() || bytes[1] != 0.toByte() || bytes[2] != 1.toByte()) return null
            val flags = (bytes[7].toInt() ushr 6) and 0x3
            if (flags and 0x2 == 0) return null
            val headerEnd = 9 + (bytes[8].toInt() and 0xFF)
            if (headerEnd > bytes.size) return null
            val declared = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
            // 长度为 0 是视频 PES 不写长度；写了长度却没拼够，说明末尾的包丢了
            if (declared != 0 && bytes.size < 6 + declared) return null
            val end = if (declared == 0) bytes.size else 6 + declared
            if (end < headerEnd) return null
            val pts = timestamp(bytes, 9)
            val dts = if (flags == 0x3 && bytes.size >= 19) timestamp(bytes, 14) else pts
            return Pes(pid, pts, dts, bytes.copyOfRange(headerEnd, end))
        }
    }

    private class Nal(val type: Int, val start: Int, val end: Int)

    /** fMP4 的盒子。只写播放要的最小集合，字段含义见 ISO/IEC 14496-12 与 14496-15。 */
    private object Fmp4Boxes {
        private const val VIDEO_TRACK = 1
        private const val AUDIO_TRACK = 2
        private val MATRIX = intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)

        fun initSegment(video: HevcDecoderConfig, audio: AacConfig?): ByteArray = ByteSink().apply {
            box("ftyp") {
                fourcc("isom")
                u32(0x200)
                fourcc("isom")
                fourcc("iso6")
                fourcc("mp41")
            }
            box("moov") {
                fullBox("mvhd", 0, 0) {
                    u32(0)
                    u32(0)
                    u32(1000)
                    u32(0)
                    u32(0x00010000)
                    u16(0x0100)
                    zeros(10)
                    MATRIX.forEach(::u32)
                    zeros(24)
                    u32(if (audio != null) 3 else 2)
                }
                videoTrak(video)
                audio?.let { audioTrak(it) }
                box("mvex") {
                    trex(VIDEO_TRACK)
                    if (audio != null) trex(AUDIO_TRACK)
                }
            }
        }.toByteArray()

        private fun ByteSink.trex(track: Int) = fullBox("trex", 0, 0) {
            u32(track)
            u32(1)
            u32(0)
            u32(0)
            u32(0)
        }

        private fun ByteSink.tkhd(track: Int, volume: Int, width: Int, height: Int) = fullBox("tkhd", 0, 0x000003) {
            u32(0)
            u32(0)
            u32(track)
            u32(0)
            u32(0)
            zeros(8)
            u16(0)
            u16(0)
            u16(volume)
            u16(0)
            MATRIX.forEach(::u32)
            u32(width shl 16)
            u32(height shl 16)
        }

        private fun ByteSink.mdhd(timescale: Int) = fullBox("mdhd", 0, 0) {
            u32(0)
            u32(0)
            u32(timescale)
            u32(0)
            u16(0x55C4) // und
            u16(0)
        }

        private fun ByteSink.hdlr(type: String, name: String) = fullBox("hdlr", 0, 0) {
            u32(0)
            fourcc(type)
            zeros(12)
            bytes(name.encodeToByteArray())
            u8(0)
        }

        private fun ByteSink.dinf() = box("dinf") {
            fullBox("dref", 0, 0) {
                u32(1)
                fullBox("url ", 0, 1) {}
            }
        }

        private fun ByteSink.emptySampleTables() {
            fullBox("stts", 0, 0) { u32(0) }
            fullBox("stsc", 0, 0) { u32(0) }
            fullBox("stsz", 0, 0) {
                u32(0)
                u32(0)
            }
            fullBox("stco", 0, 0) { u32(0) }
        }

        private fun ByteSink.videoTrak(video: HevcDecoderConfig) = box("trak") {
            tkhd(VIDEO_TRACK, volume = 0, width = video.width, height = video.height)
            box("mdia") {
                mdhd(90_000)
                hdlr("vide", "VideoHandler")
                box("minf") {
                    fullBox("vmhd", 0, 1) {
                        u16(0)
                        zeros(6)
                    }
                    dinf()
                    box("stbl") {
                        fullBox("stsd", 0, 0) {
                            u32(1)
                            box("hvc1") {
                                zeros(6)
                                u16(1)
                                zeros(16)
                                u16(video.width)
                                u16(video.height)
                                u32(0x00480000)
                                u32(0x00480000)
                                u32(0)
                                u16(1)
                                zeros(32)
                                u16(0x0018)
                                u16(0xFFFF)
                                hvcC(video)
                            }
                        }
                        emptySampleTables()
                    }
                }
            }
        }

        private fun ByteSink.hvcC(video: HevcDecoderConfig) = box("hvcC") {
            u8(1)
            bytes(video.generalProfile)
            u16(0xF000) // min_spatial_segmentation_idc = 0
            u8(0xFC) // parallelismType = 0
            u8(0xFC or video.chromaFormat)
            u8(0xF8 or video.bitDepthLumaMinus8)
            u8(0xF8 or video.bitDepthChromaMinus8)
            u16(0) // avgFrameRate
            // constantFrameRate = 0、numTemporalLayers、temporalIdNested、lengthSizeMinusOne = 3
            u8(((video.temporalLayers and 0x7) shl 3) or ((if (video.temporalIdNested) 1 else 0) shl 2) or 3)
            u8(3)
            for ((type, nal) in listOf(HEVC_VPS to video.vps, HEVC_SPS to video.sps, HEVC_PPS to video.pps)) {
                u8(0x80 or type) // array_completeness = 1：样本里不再带参数集
                u16(1)
                u16(nal.size)
                bytes(nal)
            }
        }

        private fun ByteSink.audioTrak(audio: AacConfig) = box("trak") {
            tkhd(AUDIO_TRACK, volume = 0x0100, width = 0, height = 0)
            box("mdia") {
                mdhd(audio.sampleRate)
                hdlr("soun", "SoundHandler")
                box("minf") {
                    fullBox("smhd", 0, 0) {
                        u16(0)
                        u16(0)
                    }
                    dinf()
                    box("stbl") {
                        fullBox("stsd", 0, 0) {
                            u32(1)
                            box("mp4a") {
                                zeros(6)
                                u16(1)
                                zeros(8)
                                u16(if (audio.channels in 1..2) audio.channels else 2)
                                u16(16)
                                u16(0)
                                u16(0)
                                u32((audio.sampleRate and 0xFFFF) shl 16)
                                esds(audio)
                            }
                        }
                        emptySampleTables()
                    }
                }
            }
        }

        private fun ByteSink.esds(audio: AacConfig) = fullBox("esds", 0, 0) {
            val decoderSpecific = 2 + audio.asc.size
            val decoderConfig = 13 + decoderSpecific
            val es = 3 + 2 + decoderConfig + 3
            u8(0x03)
            u8(es)
            u16(0)
            u8(0)
            u8(0x04)
            u8(decoderConfig)
            u8(0x40) // MPEG-4 AAC
            u8(0x15) // AudioStream
            zeros(3)
            u32(0)
            u32(0)
            u8(0x05)
            u8(audio.asc.size)
            bytes(audio.asc)
            u8(0x06)
            u8(1)
            u8(0x02)
        }

        fun fragment(
            sequence: Int,
            video: List<VideoSample>,
            videoDurations: IntArray,
            videoBase: Long,
            audio: List<AudioFrame>,
            audioBase: Long,
        ): ByteArray {
            val sink = ByteSink()
            var videoOffsetAt = -1
            var audioOffsetAt = -1
            val moofStart = sink.size
            sink.box("moof") {
                fullBox("mfhd", 0, 0) { u32(sequence) }
                if (video.isNotEmpty()) {
                    box("traf") {
                        fullBox("tfhd", 0, 0x020000) { u32(VIDEO_TRACK) } // default-base-is-moof
                        fullBox("tfdt", 1, 0) { u64(videoBase) }
                        // data-offset、时长、大小、标志、显示时间偏移，各样本都写
                        fullBox("trun", 1, 0x000F01) {
                            u32(video.size)
                            videoOffsetAt = size
                            u32(0)
                            video.forEachIndexed { index, sample ->
                                u32(videoDurations[index])
                                u32(sample.data.size)
                                u32(if (sample.key) SYNC_SAMPLE_FLAGS else NON_SYNC_SAMPLE_FLAGS)
                                u32((sample.pts - sample.dts).toInt())
                            }
                        }
                    }
                }
                if (audio.isNotEmpty()) {
                    box("traf") {
                        fullBox("tfhd", 0, 0x020000) { u32(AUDIO_TRACK) }
                        fullBox("tfdt", 1, 0) { u64(audioBase) }
                        fullBox("trun", 0, 0x000301) {
                            u32(audio.size)
                            audioOffsetAt = size
                            u32(0)
                            audio.forEach { frame ->
                                u32(AAC_FRAME_SAMPLES.toInt())
                                u32(frame.data.size)
                            }
                        }
                    }
                }
            }
            val moofSize = sink.size - moofStart
            val videoBytes = video.sumOf { it.data.size }
            val audioBytes = audio.sumOf { it.data.size }
            if (videoOffsetAt >= 0) sink.patchU32(videoOffsetAt, moofSize + 8)
            if (audioOffsetAt >= 0) sink.patchU32(audioOffsetAt, moofSize + 8 + videoBytes)
            sink.u32(8 + videoBytes + audioBytes)
            sink.fourcc("mdat")
            video.forEach { sink.bytes(it.data) }
            audio.forEach { sink.bytes(it.data) }
            return sink.toByteArray()
        }
    }

    /** 可增长的大端字节缓冲，盒子长度在写完内容后回填。 */
    private class ByteSink {
        private var buffer = ByteArray(4096)
        var size = 0
            private set

        private fun ensure(extra: Int) {
            if (size + extra <= buffer.size) return
            var capacity = buffer.size * 2
            while (capacity < size + extra) capacity *= 2
            buffer = buffer.copyOf(capacity)
        }

        fun u8(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun u16(value: Int) {
            u8(value ushr 8)
            u8(value)
        }

        fun u32(value: Int) {
            u8(value ushr 24)
            u8(value ushr 16)
            u8(value ushr 8)
            u8(value)
        }

        fun u64(value: Long) {
            u32((value ushr 32).toInt())
            u32(value.toInt())
        }

        fun zeros(count: Int) = repeat(count) { u8(0) }

        fun fourcc(code: String) = bytes(code.encodeToByteArray())

        fun bytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buffer, size)
            size += data.size
        }

        fun patchU32(at: Int, value: Int) {
            buffer[at] = (value ushr 24).toByte()
            buffer[at + 1] = (value ushr 16).toByte()
            buffer[at + 2] = (value ushr 8).toByte()
            buffer[at + 3] = value.toByte()
        }

        inline fun box(type: String, body: ByteSink.() -> Unit) {
            val start = size
            u32(0)
            fourcc(type)
            body()
            patchU32(start, size - start)
        }

        inline fun fullBox(type: String, version: Int, flags: Int, body: ByteSink.() -> Unit) = box(type) {
            u8(version)
            u8(flags ushr 16)
            u8(flags ushr 8)
            u8(flags)
            body()
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }

    private companion object {
        const val PACKET = 188
        const val SYNC = 0x47.toByte()
        const val STREAM_HEVC = 0x24
        const val STREAM_AAC_ADTS = 0x0F
        val VIDEO_STREAM_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, STREAM_HEVC)
        const val HEVC_VPS = 32
        const val HEVC_SPS = 33
        const val HEVC_PPS = 34
        const val HEVC_AUD = 35
        val HEVC_IRAP = 16..21
        val HEVC_RADL = 6..7
        val HEVC_RASL = 8..9

        /** BLA_W_LP、CRA 之后可能跟着 RASL；IDR、BLA_W_RADL、BLA_N_LP 不会。 */
        val HEVC_IRAP_WITH_RASL = setOf(16, 21)
        const val WRAP = 1L shl 33
        const val FRAGMENT_TICKS = 90_000L
        const val DEFAULT_VIDEO_DURATION = 3003
        const val MAX_SAMPLE_TICKS = 90_000L * 10
        const val MAX_VIDEO_PES_BEFORE_AUDIO = 120
        const val MAX_PENDING_AUDIO = 512
        const val AAC_FRAME_SAMPLES = 1024L
        const val SYNC_SAMPLE_FLAGS = 0x02000000
        const val NON_SYNC_SAMPLE_FLAGS = 0x01010000
        val ADTS_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        fun timestamp(bytes: ByteArray, at: Int): Long =
            ((bytes[at].toLong() and 0x0E) shl 29) or
                ((bytes[at + 1].toLong() and 0xFF) shl 22) or
                ((bytes[at + 2].toLong() and 0xFE) shl 14) or
                ((bytes[at + 3].toLong() and 0xFF) shl 7) or
                ((bytes[at + 4].toLong() and 0xFE) ushr 1)

        /** Annex B 里的各个 NAL（不含起始码，去掉尾随的 0），type 是 HEVC 的 nal_unit_type。 */
        fun nalUnits(bytes: ByteArray): List<Nal> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 <= bytes.size) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte()) {
                    starts += i + 3
                    i += 3
                } else {
                    i++
                }
            }
            return starts.mapIndexedNotNull { index, start ->
                var end = if (index + 1 < starts.size) starts[index + 1] - 3 else bytes.size
                while (end > start && bytes[end - 1] == 0.toByte()) end--
                if (end - start < 2) null else Nal((bytes[start].toInt() ushr 1) and 0x3F, start, end)
            }
        }

        /** Annex B 的访问单元改写成 4 字节长度前缀的样本，参数集已在 hvcC 里，连同访问单元分隔符一起去掉。 */
        fun lengthPrefixed(accessUnit: ByteArray, nals: List<Nal>): ByteArray {
            val kept = nals.filter { it.type !in HEVC_VPS..HEVC_AUD }
            val out = ByteArray(kept.sumOf { 4 + it.end - it.start })
            var at = 0
            for (nal in kept) {
                val length = nal.end - nal.start
                out[at] = (length ushr 24).toByte()
                out[at + 1] = (length ushr 16).toByte()
                out[at + 2] = (length ushr 8).toByte()
                out[at + 3] = length.toByte()
                accessUnit.copyInto(out, at + 4, nal.start, nal.end)
                at += 4 + length
            }
            return out
        }

        fun adtsFrames(payload: ByteArray): List<ByteArray> = buildList {
            var at = 0
            while (at + 7 <= payload.size && payload[at] == 0xFF.toByte() && payload[at + 1].toInt() and 0xF0 == 0xF0) {
                val header = if (payload[at + 1].toInt() and 0x1 == 0) 9 else 7
                val length = ((payload[at + 3].toInt() and 0x3) shl 11) or ((payload[at + 4].toInt() and 0xFF) shl 3) or
                    ((payload[at + 5].toInt() and 0xFF) ushr 5)
                if (length < header || at + length > payload.size) break
                add(payload.copyOfRange(at + header, at + length))
                at += length
            }
        }
    }
}
