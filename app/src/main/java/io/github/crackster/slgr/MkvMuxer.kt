package io.github.crackster.slgr

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Writes one H.264 or H.265 video track as a Matroska file (.mkv), which VLC, ffmpeg, OBS, Android
 * and most players open. Media3 has no such writer: its WebmMuxer only takes VP8 and VP9.
 *
 * The frames are collected per cluster (from one full picture to the next, about one second) and
 * each finished cluster is written at once. After a crash all but the last second can still be
 * played. close() adds the length, the duration and an index (Cues) for fast seeking.
 *
 * Times in the file are in ms. The exact capture time of every frame is in frames.csv.
 *
 * [rotationDegrees] (clockwise, as in MP4) is written as the roll of a flat "projection", the
 * place Matroska has for it. FFmpeg and the players built on it (mpv, ffplay, ...) turn the
 * picture by it; others show it as recorded. session.json has it too.
 */
@OptIn(UnstableApi::class)
class MkvMuxer(private val file: File, private val rotationDegrees: Int = 0) : Muxer {
    private val out = BufferedOutputStream(FileOutputStream(file), 256 * 1024)
    private var position = 0L          // bytes written so far
    private var segmentSizeAt = 0L     // where the size of the Segment is, patched in close()
    private var segmentStart = 0L      // positions in SeekHead and Cues count from here
    private var voidAt = 0L            // room kept for the SeekHead
    private var durationAt = 0L        // the 8 bytes of Duration
    private var infoAt = 0L
    private var tracksAt = 0L
    private var hasTrack = false
    private var closed = false

    private val blocks = ByteArrayOutputStream()   // the SimpleBlocks of the open cluster
    private var clusterMs = -1L
    private var lastMs = 0L
    private var lastStepMs = 0L
    private val cues = mutableListOf<LongArray>()   // time in ms, position of the cluster

    override fun addTrack(format: Format): Int {
        check(!hasTrack) { "an .mkv of SLGR has one video track" }
        val mime = format.sampleMimeType
        val nals = format.initializationData.flatMap { nalUnits(it) }
        val (codec, private) = when (mime) {
            MimeTypes.VIDEO_H264 -> "V_MPEG4/ISO/AVC" to avcC(nals)
            MimeTypes.VIDEO_H265 -> "V_MPEGH/ISO/HEVC" to hvcC(nals)
            else -> throw IllegalArgumentException("MKV: $mime is not supported")
        }
        write(Ebml().apply {
            master(EBML) {
                uint(EBML_VERSION, 1)
                uint(EBML_READ_VERSION, 1)
                uint(EBML_MAX_ID_LENGTH, 4)
                uint(EBML_MAX_SIZE_LENGTH, 8)
                string(DOC_TYPE, "matroska")
                uint(DOC_TYPE_VERSION, 2)        // 2 = SimpleBlock
                uint(DOC_TYPE_READ_VERSION, 2)
            }
            id(SEGMENT)
        }.toByteArray())
        segmentSizeAt = position
        write(UNKNOWN_SIZE)   // a file cut off by a crash is still valid
        segmentStart = position
        voidAt = position
        write(void(VOID_BYTES))
        infoAt = position - segmentStart
        val info = Ebml().apply {
            master(INFO) {
                uint(TIMESTAMP_SCALE, 1_000_000)   // ns per unit: times in ms
                string(MUXING_APP, "SLGR")
                string(WRITING_APP, "SLGR")
                float(DURATION, 0.0)   // last, so its 8 bytes end the element
            }
        }.toByteArray()
        durationAt = position + info.size - 8
        write(info)
        tracksAt = position - segmentStart
        write(Ebml().apply {
            master(TRACKS) {
                master(TRACK_ENTRY) {
                    uint(TRACK_NUMBER, 1)
                    uint(TRACK_UID, (SecureRandom().nextLong() ushr 1) or 1)
                    uint(TRACK_TYPE, 1)   // video
                    uint(FLAG_LACING, 0)
                    string(LANGUAGE, "und")
                    string(CODEC_ID, codec)
                    bytes(CODEC_PRIVATE, private)
                    master(VIDEO) {
                        uint(PIXEL_WIDTH, format.width.toLong())
                        uint(PIXEL_HEIGHT, format.height.toLong())
                        val roll = projectionRoll(rotationDegrees)
                        if (roll != 0.0) master(PROJECTION) {
                            uint(PROJECTION_TYPE, 0)   // flat
                            float(PROJECTION_POSE_ROLL, roll)
                        }
                    }
                }
            }
        }.toByteArray())
        out.flush()
        hasTrack = true
        return 0
    }

    override fun writeSampleData(trackId: Int, data: ByteBuffer, bufferInfo: BufferInfo) {
        check(hasTrack && !closed)
        val bytes = ByteArray(data.remaining())
        data.duplicate().get(bytes)
        val ms = bufferInfo.presentationTimeUs / 1000
        val isKey = bufferInfo.flags and KEY_FRAME != 0
        // A new cluster at each full picture; also before the 16-bit time in a block would overflow.
        if (clusterMs < 0 || (isKey && ms > clusterMs) || ms - clusterMs > 30_000 || blocks.size() > 64 shl 20) {
            writeCluster()
            clusterMs = ms
            if (isKey) cues += longArrayOf(ms, position - segmentStart)
        }
        val frame = lengthPrefixed(bytes)
        val block = ByteArrayOutputStream(frame.size + 4)
        block.write(0x81)   // track 1
        val relative = (ms - clusterMs).toInt()
        block.write(relative shr 8)
        block.write(relative)
        block.write(if (isKey) 0x80 else 0)
        block.write(frame)
        Ebml(blocks).element(SIMPLE_BLOCK, block.toByteArray())
        if (ms > lastMs) lastStepMs = ms - lastMs
        lastMs = maxOf(lastMs, ms)
    }

    override fun addMetadataEntry(entry: Metadata.Entry) {}   // the rotation is in session.json

    override fun close() {
        if (closed) return
        closed = true
        if (!hasTrack) {
            out.close()
            return
        }
        writeCluster()
        val cuesAt = position - segmentStart
        if (cues.isNotEmpty()) write(Ebml().apply {
            master(CUES) {
                for ((ms, at) in cues) master(CUE_POINT) {
                    uint(CUE_TIME, ms)
                    master(CUE_TRACK_POSITIONS) {
                        uint(CUE_TRACK, 1)
                        uint(CUE_CLUSTER_POSITION, at)
                    }
                }
            }
        }.toByteArray())
        out.close()
        RandomAccessFile(file, "rw").use { f ->
            f.seek(segmentSizeAt)
            f.write(size8(position - segmentStart))
            f.seek(durationAt)
            f.writeDouble((lastMs + lastStepMs).toDouble())
            val seekHead = Ebml().apply {
                master(SEEK_HEAD) {
                    seek(INFO, infoAt)
                    seek(TRACKS, tracksAt)
                    if (cues.isNotEmpty()) seek(CUES, cuesAt)
                }
            }.toByteArray()
            f.seek(voidAt)
            f.write(seekHead)
            f.write(void(VOID_BYTES - seekHead.size))
        }
    }

    private fun writeCluster() {
        if (blocks.size() == 0) return
        val time = Ebml().apply { uint(TIMESTAMP, clusterMs) }.toByteArray()
        val head = Ebml().apply {
            id(CLUSTER)
            size(time.size + blocks.size().toLong())
        }.toByteArray()
        write(head)
        write(time)
        blocks.writeTo(out)
        position += blocks.size()
        blocks.reset()
        out.flush()   // on the disk now: a crash after this loses at most the cluster being collected
    }

    private fun write(bytes: ByteArray) {
        out.write(bytes)
        position += bytes.size
    }

    private fun Ebml.seek(target: Long, at: Long) = master(SEEK) {
        bytes(SEEK_ID, idBytes(target))
        bytes(SEEK_POSITION, ByteBuffer.allocate(8).putLong(at).array())
    }

    /** Builds EBML elements: an ID, the size of the content, the content. */
    class Ebml(private val to: ByteArrayOutputStream = ByteArrayOutputStream()) {
        fun toByteArray(): ByteArray = to.toByteArray()
        fun id(id: Long) = to.write(idBytes(id))
        fun size(n: Long) = to.write(sizeBytes(n))
        fun element(id: Long, content: ByteArray) {
            id(id)
            size(content.size.toLong())
            to.write(content)
        }
        fun bytes(id: Long, content: ByteArray) = element(id, content)
        fun uint(id: Long, value: Long) {
            var n = 1
            while (n < 8 && value ushr (8 * n) != 0L) n++
            element(id, ByteArray(n) { (value ushr (8 * (n - 1 - it))).toByte() })
        }
        fun string(id: Long, text: String) = element(id, text.toByteArray(Charsets.UTF_8))
        fun float(id: Long, value: Double) = element(id, ByteBuffer.allocate(8).putDouble(value).array())
        fun master(id: Long, fill: Ebml.() -> Unit) = element(id, Ebml().apply(fill).toByteArray())
    }

    companion object {
        private const val KEY_FRAME = 1   // MediaCodec.BUFFER_FLAG_KEY_FRAME
        private const val VOID_BYTES = 100   // room for a SeekHead with three entries (68 bytes)
        private val UNKNOWN_SIZE = byteArrayOf(1, -1, -1, -1, -1, -1, -1, -1)

        // Element IDs of the Matroska specification
        const val EBML = 0x1A45DFA3L
        const val EBML_VERSION = 0x4286L
        const val EBML_READ_VERSION = 0x42F7L
        const val EBML_MAX_ID_LENGTH = 0x42F2L
        const val EBML_MAX_SIZE_LENGTH = 0x42F3L
        const val DOC_TYPE = 0x4282L
        const val DOC_TYPE_VERSION = 0x4287L
        const val DOC_TYPE_READ_VERSION = 0x4285L
        const val SEGMENT = 0x18538067L
        const val SEEK_HEAD = 0x114D9B74L
        const val SEEK = 0x4DBBL
        const val SEEK_ID = 0x53ABL
        const val SEEK_POSITION = 0x53ACL
        const val INFO = 0x1549A966L
        const val TIMESTAMP_SCALE = 0x2AD7B1L
        const val DURATION = 0x4489L
        const val MUXING_APP = 0x4D80L
        const val WRITING_APP = 0x5741L
        const val TRACKS = 0x1654AE6BL
        const val TRACK_ENTRY = 0xAEL
        const val TRACK_NUMBER = 0xD7L
        const val TRACK_UID = 0x73C5L
        const val TRACK_TYPE = 0x83L
        const val FLAG_LACING = 0x9CL
        const val LANGUAGE = 0x22B59CL
        const val CODEC_ID = 0x86L
        const val CODEC_PRIVATE = 0x63A2L
        const val VIDEO = 0xE0L
        const val PIXEL_WIDTH = 0xB0L
        const val PIXEL_HEIGHT = 0xBAL
        const val PROJECTION = 0x7670L
        const val PROJECTION_TYPE = 0x7671L
        const val PROJECTION_POSE_ROLL = 0x7675L
        const val CLUSTER = 0x1F43B675L
        const val TIMESTAMP = 0xE7L
        const val SIMPLE_BLOCK = 0xA3L
        const val CUES = 0x1C53BB6BL
        const val CUE_POINT = 0xBBL
        const val CUE_TIME = 0xB3L
        const val CUE_TRACK_POSITIONS = 0xB7L
        const val CUE_TRACK = 0xF7L
        const val CUE_CLUSTER_POSITION = 0xF1L
        const val VOID = 0xECL

        /** Matroska's roll turns counter-clockwise, from -180 to 180: clockwise 90 -> -90, 270 -> 90. */
        fun projectionRoll(clockwise: Int): Double {
            val ccw = Math.floorMod(-clockwise, 360)
            return (if (ccw > 180) ccw - 360 else ccw).toDouble()
        }

        /** An ID is written with its own length marker, as it is. */
        fun idBytes(id: Long): ByteArray {
            var n = 1
            while (n < 4 && id ushr (8 * n) != 0L) n++
            return ByteArray(n) { (id ushr (8 * (n - 1 - it))).toByte() }
        }

        /** A size as an EBML number: as few bytes as possible, the first one says how many. */
        fun sizeBytes(n: Long): ByteArray {
            var length = 1
            while (length < 8 && n >= (1L shl (7 * length)) - 1) length++
            val bytes = ByteArray(length) { (n ushr (8 * (length - 1 - it))).toByte() }
            bytes[0] = (bytes[0].toInt() or (0x80 ushr (length - 1))).toByte()
            return bytes
        }

        /** A size in exactly 8 bytes, for a place that is filled in later. */
        private fun size8(n: Long): ByteArray =
            ByteArray(8) { if (it == 0) 1 else (n ushr (8 * (7 - it))).toByte() }

        /** An empty element of [total] bytes (2 to 128) that players skip. */
        private fun void(total: Int): ByteArray =
            ByteArray(total).also {
                it[0] = VOID.toByte()
                it[1] = (0x80 or (total - 2)).toByte()
            }

        /** The NAL units of H.264/H.265 data with start codes (00 00 01 or 00 00 00 01). */
        fun nalUnits(data: ByteArray): List<ByteArray> {
            val starts = mutableListOf<Int>()
            var i = 0
            while (i + 2 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    starts += i + 3
                    i += 3
                } else i++
            }
            if (starts.isEmpty()) return if (data.isEmpty()) emptyList() else listOf(data)
            return starts.mapIndexedNotNull { k, start ->
                var end = if (k + 1 < starts.size) starts[k + 1] - 3 else data.size
                while (end > start && data[end - 1].toInt() == 0) end--   // the first 00 of a 4-byte start code
                if (end > start) data.copyOfRange(start, end) else null
            }
        }

        /** Matroska (like MP4) wants each NAL unit with its length in front instead of a start code. */
        fun lengthPrefixed(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(data.size + 16)
            for (nal in nalUnits(data)) {
                out.write(ByteBuffer.allocate(4).putInt(nal.size).array())
                out.write(nal)
            }
            return out.toByteArray()
        }

        /** AVCDecoderConfigurationRecord (ISO 14496-15) from the SPS and PPS. */
        fun avcC(nals: List<ByteArray>): ByteArray {
            val sps = nals.filter { it[0].toInt() and 0x1F == 7 }
            val pps = nals.filter { it[0].toInt() and 0x1F == 8 }
            require(sps.isNotEmpty() && sps[0].size >= 4 && pps.isNotEmpty()) { "MKV: no SPS or PPS from the encoder" }
            val out = ByteArrayOutputStream()
            out.write(1)
            out.write(sps[0], 1, 3)   // profile, compatibility, level
            out.write(0xFF)           // 4-byte lengths
            out.write(0xE0 or sps.size)
            for (n in sps) writeWithLength(out, n)
            out.write(pps.size)
            for (n in pps) writeWithLength(out, n)
            val profile = sps[0][1].toInt() and 0xFF
            if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
                // Phone encoders give 4:2:0 with 8 bits (10 bits only in profile 110).
                val depth = if (profile == 110) 2 else 0
                out.write(0xFD)
                out.write(0xF8 or depth)
                out.write(0xF8 or depth)
                out.write(0)
            }
            return out.toByteArray()
        }

        /** HEVCDecoderConfigurationRecord (ISO 14496-15) from the VPS, SPS and PPS. */
        fun hvcC(nals: List<ByteArray>): ByteArray {
            fun type(nal: ByteArray) = (nal[0].toInt() shr 1) and 0x3F
            val vps = nals.filter { type(it) == 32 }
            val sps = nals.filter { type(it) == 33 }
            val pps = nals.filter { type(it) == 34 }
            require(vps.isNotEmpty() && sps.isNotEmpty() && pps.isNotEmpty()) { "MKV: no VPS, SPS or PPS from the encoder" }
            val s = unescape(sps[0])
            require(s.size >= 15) { "MKV: SPS too short" }
            val subLayers = ((s[2].toInt() shr 1) and 7) + 1
            val nested = s[2].toInt() and 1
            val profile = s[3].toInt() and 0x1F
            val depth = if (profile == 2) 2 else 0   // Main 10
            val out = ByteArrayOutputStream()
            out.write(1)
            out.write(s, 3, 12)        // profile space, tier, profile, compatibility (4), constraints (6), level
            out.write(0xF0)
            out.write(0)               // min_spatial_segmentation_idc
            out.write(0xFC)            // parallelismType
            out.write(0xFD)            // 4:2:0
            out.write(0xF8 or depth)
            out.write(0xF8 or depth)
            out.write(0)
            out.write(0)               // avgFrameRate unknown
            out.write((subLayers shl 3) or (nested shl 2) or 3)   // 4-byte lengths
            out.write(3)
            for ((t, list) in listOf(32 to vps, 33 to sps, 34 to pps)) {
                out.write(0x80 or t)   // complete: all of this type are here
                out.write(list.size shr 8)
                out.write(list.size)
                for (n in list) writeWithLength(out, n)
            }
            return out.toByteArray()
        }

        private fun writeWithLength(out: ByteArrayOutputStream, nal: ByteArray) {
            out.write(nal.size shr 8)
            out.write(nal.size)
            out.write(nal)
        }

        /** Removes the emulation prevention bytes: 00 00 03 -> 00 00. */
        private fun unescape(nal: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(nal.size)
            var zeros = 0
            for (b in nal) {
                val v = b.toInt() and 0xFF
                if (zeros >= 2 && v == 3) {
                    zeros = 0
                    continue
                }
                zeros = if (v == 0) zeros + 1 else 0
                out.write(v)
            }
            return out.toByteArray()
        }
    }
}
