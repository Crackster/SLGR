package io.github.crackster.slgr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Microphone: audio.wav, audio.aac or audio.m4a, and loudness.csv with one row per 0.1 s. Each row says
 * when its first sound sample was captured, so sound and video can be aligned exactly.
 */
class MicLogger(context: Context, private val dir: File, private val csv: DataFile) {
    private val mode = Settings.microphone.get(context)
    val sampleRate = if (mode == "48 kHz WAV") 48_000 else 16_000
    @Volatile var samples = 0L; private set
    @Volatile var writeFailed = false; private set
    /** "audio_timestamp" = capture time from the sound hardware, "arrival" = when it reached us. */
    @Volatile var timeSource = "no_data"; private set
    @Volatile private var peak = SILENCE

    /** The loudest 0.1 s since the last call. For the rules. */
    fun takePeak(): Double {
        val p = peak
        peak = SILENCE
        return p
    }

    @Volatile private var running = true
    private var thread: Thread? = null

    /** The permission is checked before the service is started. */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val bytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (bytes <= 0) return false
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(bytes, sampleRate * 2)   // 1 s
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }
        thread = Thread({ loop(recorder) }, "microphone").apply { start() }
        return true
    }

    /** Waits until the file is complete. */
    fun stop() {
        running = false
        thread?.join()
    }

    private fun loop(recorder: AudioRecord) {
        var file: SoundFile? = null
        try {
            file = when (mode) {
                "Loudness only" -> null
                "Compressed" -> AacFile(File(dir, "audio.aac"), sampleRate)
                "Compressed (M4A)" -> M4aFile(File(dir, "audio.m4a"), sampleRate)
                else -> WavFile(File(dir, "audio.wav"), sampleRate)
            }
            recorder.startRecording()
            val block = ShortArray(sampleRate / 10)
            val stamp = AudioTimestamp()
            var readTotal = 0L   // including what is thrown away while paused
            while (running) {
                val n = recorder.read(block, 0, block.size)
                if (n <= 0) throw IllegalStateException("microphone error $n")
                val t = timeOf(recorder, stamp, readTotal, n)
                readTotal += n
                val loudness = dbfs(block, n)
                if (loudness > peak) peak = loudness
                if (Status.pausedAt(t)) {
                    if (LiveHub.wantsPaused) LiveHub.publishPaused(Sample("microphone", t, KEYS, doubleArrayOf(loudness)))
                    continue
                }
                csv.line("$t,$samples,${"%.1f".format(Locale.US, loudness)}")
                LiveHub.publish("microphone", t, KEYS, loudness)
                file?.write(block, n)
                samples += n
            }
        } catch (e: IOException) {
            Log.e("SLGR", "cannot write sound", e)
            writeFailed = true
        } catch (e: Exception) {
            Log.e("SLGR", "microphone failed", e)
            Status.message = "Microphone stopped: ${e.message}"
        } finally {
            try {
                file?.close()
            } catch (e: Exception) {
                Log.e("SLGR", "cannot finish the sound file", e)
            }
            recorder.release()
        }
    }

    /** Capture time of the block's first sample. The hardware reports "sample X was captured at time T". */
    private fun timeOf(recorder: AudioRecord, stamp: AudioTimestamp, first: Long, n: Int): Long {
        if (recorder.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
            timeSource = "audio_timestamp"
            return stamp.nanoTime + (first - stamp.framePosition) * 1_000_000_000L / sampleRate
        }
        timeSource = "arrival"
        return SystemClock.elapsedRealtimeNanos() - n * 1_000_000_000L / sampleRate
    }

    /** Loudness relative to the largest possible value: 0 = maximum, -120 = silence. */
    private fun dbfs(block: ShortArray, n: Int): Double {
        var sum = 0.0
        for (i in 0 until n) sum += block[i].toDouble() * block[i]
        val rms = sqrt(sum / n) / 32768.0
        return if (rms < 1e-6) SILENCE else 20 * log10(rms)
    }

    private interface SoundFile {
        fun write(block: ShortArray, n: Int)
        fun close()
    }

    /** WAV = a 44 byte header with the sizes, then the plain samples. */
    private class WavFile(file: File, private val rate: Int) : SoundFile {
        private val out = RandomAccessFile(file, "rw")
        private var size = 0L
        private var blocks = 0

        init {
            header()
        }

        /**
         * Rewritten once per second, so the file stays valid after a crash. The sizes have 32 bits:
         * beyond 4 GiB (12 h at 48 kHz) both become 0xFFFFFFFF, the usual mark for "size unknown"
         * (FFmpeg then reads to the end of the file), instead of wrapping round to a small size.
         */
        private fun header() {
            val tooLarge = size > MAX_WAV_DATA
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(if (tooLarge) -1 else (36 + size).toInt()).put("WAVEfmt ".toByteArray())
            h.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(if (tooLarge) -1 else size.toInt())
            out.seek(0)
            out.write(h.array())
            out.seek(44 + size)
        }

        override fun write(block: ShortArray, n: Int) {
            out.write(toBytes(block, n))
            size += n * 2
            if (++blocks % 10 == 0) header()
        }

        override fun close() {
            header()
            out.close()
        }
    }

    /** AAC at 32 kbit/s, 14 MB per hour. */
    private abstract class Encoded(protected val rate: Int) : SoundFile {
        /** Comes once, before the first packet. */
        abstract fun onFormat(format: MediaFormat)
        abstract fun onPacket(data: ByteBuffer, info: MediaCodec.BufferInfo)
        abstract fun finish()

        private val info = MediaCodec.BufferInfo()
        private var given = 0L   // samples handed to the encoder
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        override fun write(block: ShortArray, n: Int) {
            val bytes = toBytes(block, n)
            var from = 0
            while (from < bytes.size) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buffer = codec.getInputBuffer(i)!!
                    val count = minOf(buffer.remaining(), bytes.size - from)
                    buffer.put(bytes, from, count)
                    codec.queueInputBuffer(i, 0, count, given * 1_000_000 / rate, 0)
                    from += count
                    given += count / 2
                }
                drain(0)
            }
        }

        /** Writes the finished packets. Waits at most [waitUs] for each. */
        private fun drain(waitUs: Long) {
            while (true) {
                val i = codec.dequeueOutputBuffer(info, waitUs)
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) onFormat(codec.outputFormat)
                if (i < 0) continue
                val buffer = codec.getOutputBuffer(i)!!
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    onPacket(buffer, info)
                }
                codec.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }

        override fun close() {
            val i = codec.dequeueInputBuffer(500_000)
            if (i >= 0) {
                codec.queueInputBuffer(i, 0, 0, given * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(500_000)
            }
            codec.release()
            finish()
        }
    }

    /** Each AAC packet gets a 7 byte "ADTS" header. */
    private class AacFile(file: File, rate: Int) : Encoded(rate) {
        private val out: OutputStream = BufferedOutputStream(file.outputStream())

        override fun onFormat(format: MediaFormat) {}   // the headers say it all

        override fun onPacket(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            val packet = ByteArray(info.size)
            data.get(packet)
            out.write(adtsHeader(packet.size + 7))
            out.write(packet)
        }

        override fun finish() = out.close()

        private fun adtsHeader(length: Int): ByteArray {
            val rateIndex = 8   // 16 kHz
            return byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(),                          // start of a packet
                ((1 shl 6) or (rateIndex shl 2)).toByte(),             // AAC-LC, rate
                ((1 shl 6) or (length shr 11)).toByte(),               // mono, length
                (length shr 3).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte(),
            )
        }

    }

    /** The same packets in an MP4 file, which more programs can open. */
    @OptIn(UnstableApi::class)
    private class M4aFile(file: File, rate: Int) : Encoded(rate) {
        private val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(file.path)).build()
        private var track = -1

        override fun onFormat(format: MediaFormat) {
            val csd = format.getByteBuffer("csd-0") ?: return
            val header = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
            track = muxer.addTrack(
                Format.Builder()
                    .setSampleMimeType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    .setSampleRate(rate)
                    .setChannelCount(1)
                    .setInitializationData(listOf(header))
                    .build()
            )
        }

        override fun onPacket(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (track >= 0) muxer.writeSampleData(track, data, BufferInfo(info.presentationTimeUs, info.size, info.flags))
        }

        override fun finish() = muxer.close()
    }

    private companion object {
        const val SILENCE = -120.0
        val KEYS = listOf("dBFS")
        const val MAX_WAV_DATA = 0xFFFFFFFFL - 36   // the RIFF size (36 more) must still fit in 32 bits

        /** 16 bit numbers as bytes, low byte first. */
        fun toBytes(block: ShortArray, n: Int): ByteArray {
            val bytes = ByteArray(n * 2)
            for (i in 0 until n) {
                bytes[2 * i] = block[i].toByte()
                bytes[2 * i + 1] = (block[i].toInt() shr 8).toByte()
            }
            return bytes
        }
    }
}
