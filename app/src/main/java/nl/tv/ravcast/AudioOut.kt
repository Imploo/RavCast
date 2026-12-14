package nl.tv.ravcast

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import com.beatofthedrum.alacdecoder.AlacDecoder
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo.CompressionType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * AirPlay audio: ALAC (music, decoded in Java), AAC-ELD (mirroring) and AAC-LC (decoded by MediaCodec),
 * played through one AudioTrack at 44.1 kHz stereo. Packets arrive on a network thread and are decoded
 * on this class's own thread. The backlog is capped so latency can't creep up.
 */
class AudioOut(private val type: CompressionType, private val framesPerPacket: Int) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = true
    @Volatile var volume = 1f
        set(v) { field = v; applyVolume() }
    @Volatile var muted = false
        set(v) { field = v; applyVolume() }

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAudioFormat(AudioFormat.Builder()
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT) * 2, RATE / 5 * 4))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    private val thread = Thread(::loop, "RavCast-audio").apply { start() }

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        queue.offer(bytes.copyOfRange(offset, offset + length))
        // more than ~0.5 s waiting: drop the oldest so the sound stays close to the picture
        while (queue.size > MAX_QUEUE) queue.poll()
    }

    fun release() {
        running = false
        thread.interrupt()
    }

    private fun applyVolume() {
        try { track.setVolume(if (muted) 0f else volume) } catch (_: Exception) {}
    }

    private fun loop() {
        var codec: MediaCodec? = null
        val alac = if (type == CompressionType.ALAC) AlacDecoder(framesPerPacket.takeIf { it > 0 } ?: 352) else null
        val pcm = ShortArray(8192)
        try {
            if (alac == null) codec = openAac()
            applyVolume()
            track.play()
            val info = MediaCodec.BufferInfo()
            while (running) {
                val packet = queue.poll(20, TimeUnit.MILLISECONDS)
                if (alac != null) {
                    if (packet == null) continue
                    val n = try { alac.decode(packet, 0, packet.size, pcm) } catch (e: Exception) { 0 }
                    if (n > 0) track.write(pcm, 0, n)
                } else if (codec != null) {
                    if (packet != null) queueAac(codec, stripAdts(packet))
                    drainAac(codec, info)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.w(TAG, "audio loop", e)
        } finally {
            codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
            try { track.pause(); track.flush() } catch (_: Exception) {}
            track.release()
        }
    }

    private fun openAac(): MediaCodec {
        val eld = type == CompressionType.AAC_ELD
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                if (eld) MediaCodecInfo.CodecProfileLevel.AACObjectELD else MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_IS_ADTS, 0)
            // AudioSpecificConfig: ELD 44.1 kHz stereo, 480 frames (what AirPlay senders use) / LC 44.1 kHz stereo
            val asc = if (eld) byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00) else byteArrayOf(0x12, 0x10)
            setByteBuffer("csd-0", ByteBuffer.wrap(asc))
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, 0)
            start()
        }
    }

    private fun stripAdts(p: ByteArray): ByteArray =
        if (p.size > 7 && p[0] == 0xFF.toByte() && (p[1].toInt() and 0xF0) == 0xF0) {
            val header = if ((p[1].toInt() and 1) == 0) 9 else 7
            p.copyOfRange(header, p.size)
        } else p

    private fun queueAac(c: MediaCodec, p: ByteArray) {
        val idx = c.dequeueInputBuffer(10_000)
        if (idx < 0) return
        val buf = c.getInputBuffer(idx) ?: return
        buf.clear()
        if (p.size > buf.capacity()) { c.queueInputBuffer(idx, 0, 0, 0, 0); return }
        buf.put(p)
        c.queueInputBuffer(idx, 0, p.size, 0, 0)
    }

    private var out = ByteArray(0)

    private fun drainAac(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val idx = c.dequeueOutputBuffer(info, 0)
            if (idx < 0) return
            val buf = c.getOutputBuffer(idx)
            if (buf != null && info.size > 0) {
                if (out.size < info.size) out = ByteArray(info.size)
                buf.position(info.offset)
                buf.order(ByteOrder.LITTLE_ENDIAN).get(out, 0, info.size)
                track.write(out, 0, info.size)
            }
            c.releaseOutputBuffer(idx, false)
        }
    }

    companion object {
        private const val TAG = "RavCastAudio"
        private const val RATE = 44100
        private const val MAX_QUEUE = 60 // packets: ~0.5 s of ALAC (352 frames) / ~0.65 s of AAC-ELD (480)
    }
}
