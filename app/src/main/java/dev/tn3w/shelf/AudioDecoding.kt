// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaPlayer
import androidx.core.net.toUri
import dev.tn3w.shelf.data.LISTENING_RATE
import dev.tn3w.shelf.data.Level
import dev.tn3w.shelf.data.MP3
import dev.tn3w.shelf.data.MP4
import dev.tn3w.shelf.data.OPUS
import dev.tn3w.shelf.data.OfflineException
import dev.tn3w.shelf.data.Resampler
import dev.tn3w.shelf.data.Sound
import dev.tn3w.shelf.data.StreamCache
import dev.tn3w.shelf.data.loudness
import dev.tn3w.shelf.data.networkAllowed
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CODEC_TIMEOUT_MICROS = 10_000L
private const val CONTAINER_HEAD = 12
private const val AAC_BITS = 64_000

class AudioSource(
    val uri: String,
    val headers: Map<String, String>,
    val cache: StreamCache? = null,
) {
    val isStreamed get() = uri.startsWith("http://") || uri.startsWith("https://")

    fun checkNetwork() {
        if (isStreamed && !networkAllowed) throw OfflineException()
    }
}

fun MediaPlayer.setDataSource(context: Context, source: AudioSource) {
    val cache = source.cache
    if (cache != null) return setDataSource(cache.asMediaSource())
    source.checkNetwork()
    setDataSource(context, source.uri.toUri(), source.headers)
}

private fun MediaExtractor.setDataSource(context: Context, source: AudioSource) {
    val cache = source.cache
    if (cache != null) return setDataSource(cache.asMediaSource())
    source.checkNetwork()
    setDataSource(context, source.uri.toUri(), source.headers)
}

private fun StreamCache.asMediaSource() = object : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
        this@asMediaSource.readAt(position, buffer, offset, size)

    override fun getSize() = this@asMediaSource.size

    override fun close() = Unit
}

private class Decoded(val millis: Long, val pcm: ByteBuffer, val format: MediaFormat)

private class Decoding(context: Context, source: AudioSource, fromMillis: Long) :
    AutoCloseable {
    private val extractor = MediaExtractor()
    private val decoder: MediaCodec

    init {
        var opened: MediaCodec? = null
        try {
            extractor.setDataSource(context, source)
            val format = extractor.selectAudio()
            extractor.seekTo(fromMillis * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            decoder = MediaCodec.createDecoderByType(format.mime).also { opened = it }
            decoder.configure(format, null, null, 0)
            decoder.start()
        } catch (error: Exception) {
            opened?.release()
            extractor.release()
            throw error
        }
    }

    fun parts(active: () -> Boolean) = sequence {
        val info = MediaCodec.BufferInfo()
        while (active()) {
            feed(extractor, decoder)
            val index = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_MICROS)
            if (index < 0) continue
            val pcm = decoder.getOutputBuffer(index)!!
            yield(Decoded(info.presentationTimeUs / 1000, pcm, decoder.outputFormat))
            decoder.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
    }

    override fun close() {
        decoder.release()
        extractor.release()
    }
}

fun Context.decodedLevels(source: AudioSource, fromMillis: Long, active: () -> Boolean) =
    sequence {
        Decoding(this@decodedLevels, source, fromMillis).use { decoding ->
            for (part in decoding.parts(active)) {
                yield(Level(part.millis, loudness(part.pcm)))
            }
        }
    }

class SoundReader(private val context: Context, private val sources: List<AudioSource>) :
    AutoCloseable {
    private var decoding: Decoding? = null

    fun read(track: Int, fromMillis: Long, active: () -> Boolean): Sequence<Sound> {
        close()
        val opened = Decoding(context, sources[track], fromMillis).also { decoding = it }
        var resampler = Resampler(LISTENING_RATE, 1)
        return opened.parts(active).map { part ->
            val rate = part.format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = part.format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (rate != resampler.rate || channels != resampler.channels) {
                resampler = Resampler(rate, channels)
            }
            val pcm = part.pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
            Sound(part.millis, resampler.resample(pcm))
        }
    }

    override fun close() {
        decoding?.close()
        decoding = null
    }
}

private val CORE_CODECS = mapOf(
    MediaFormat.MIMETYPE_AUDIO_MPEG to MP3,
    MediaFormat.MIMETYPE_AUDIO_AAC to MP4,
    MediaFormat.MIMETYPE_AUDIO_OPUS to OPUS,
)

private fun containerOf(head: ByteArray): String? {
    val text = String(head, Charsets.ISO_8859_1)
    return when {
        text.startsWith("ID3") || text.startsWith("\u00FF") -> MP3
        text.startsWith("ftyp", 4) -> MP4
        text.startsWith("OggS") -> OPUS
        else -> null
    }
}

fun Context.epubAudioType(source: AudioSource): String? {
    val extractor = MediaExtractor()
    val codec = try {
        extractor.setDataSource(this, source)
        extractor.selectAudio().mime
    } finally {
        extractor.release()
    }
    val head = contentResolver.openInputStream(source.uri.toUri())!!.use { input ->
        ByteArray(CONTAINER_HEAD).also { input.read(it) }
    }
    return CORE_CODECS[codec].takeIf { it == containerOf(head) }
}

fun Context.transcode(source: AudioSource, target: File, active: () -> Boolean) {
    val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var encoder: AacEncoder? = null
    try {
        Decoding(this, source, 0).use { decoding ->
            for (part in decoding.parts(active)) {
                val opened =
                    encoder ?: AacEncoder(part.format, muxer).also { encoder = it }
                opened.write(part.pcm)
            }
        }
        checkNotNull(encoder).finish()
    } finally {
        encoder?.close()
        muxer.release()
    }
}

private class AacEncoder(format: MediaFormat, private val muxer: MediaMuxer) {
    private val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    private val codec =
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            val aac = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels,
            )
            aac.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITS * channels)
            aac.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    private val info = MediaCodec.BufferInfo()
    private var frames = 0L
    private var track = -1

    fun write(pcm: ByteBuffer) {
        while (pcm.hasRemaining()) {
            val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_MICROS)
            if (index >= 0) queue(index, pcm)
            drain()
        }
    }

    private fun queue(index: Int, pcm: ByteBuffer) {
        val input = codec.getInputBuffer(index)!!
        val size = minOf(input.capacity(), pcm.remaining())
        val part = pcm.duplicate().apply { limit(position() + size) }
        input.clear()
        input.put(part)
        pcm.position(pcm.position() + size)
        codec.queueInputBuffer(index, 0, size, frames * 1_000_000 / rate, 0)
        frames += size / (2 * channels)
    }

    fun finish() {
        var index = -1
        while (index < 0) {
            index = codec.dequeueInputBuffer(CODEC_TIMEOUT_MICROS)
            if (index < 0) drain()
        }
        val end = MediaCodec.BUFFER_FLAG_END_OF_STREAM
        codec.queueInputBuffer(index, 0, 0, frames * 1_000_000 / rate, end)
        while (info.flags and end == 0) drain()
        muxer.stop()
    }

    private fun drain() {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
                continue
            }
            if (index < 0) return
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (info.size > 0 && !isConfig) {
                muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    fun close() = codec.release()
}

private fun MediaExtractor.selectAudio(): MediaFormat {
    val track = (0 until trackCount).first {
        getTrackFormat(it).mime.startsWith("audio/")
    }
    selectTrack(track)
    return getTrackFormat(track)
}

private val MediaFormat.mime get() = getString(MediaFormat.KEY_MIME).orEmpty()

private fun feed(extractor: MediaExtractor, codec: MediaCodec) {
    val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_MICROS)
    if (index < 0) return
    val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
    if (size < 0) {
        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return
    }
    codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
    extractor.advance()
}
