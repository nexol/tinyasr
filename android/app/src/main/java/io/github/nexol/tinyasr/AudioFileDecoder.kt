package io.github.nexol.tinyasr

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder

object AudioFileDecoder {
    private const val TARGET_SR = 16000

    /**
     * Decodes any Android-supported audio/video Uri to 16 kHz mono float32 PCM chunks.
     * Returns total decoded duration in seconds.
     */
    fun decodeTo16kMono(
        context: Context,
        uri: Uri,
        onChunk: (samples: FloatArray, count: Int) -> Unit
    ): Float {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var trackIndex = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                inputFormat = fmt
                break
            }
        }
        if (trackIndex < 0 || inputFormat == null) {
            extractor.release()
            throw IllegalArgumentException("오디오 트랙을 찾을 수 없는 파일입니다.")
        }

        extractor.selectTrack(trackIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
        var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var totalOutSamples = 0L

        // Streaming linear resampler state
        var srcPos = 0.0
        var prevSample = 0f
        var hasPrev = false
        val outBuf = FloatArray(16000)
        var outCount = 0

        fun emitMonoSample(s: Float) {
            outBuf[outCount++] = s
            totalOutSamples++
            if (outCount == outBuf.size) {
                onChunk(outBuf, outCount)
                outCount = 0
            }
        }

        fun pushMonoFrame(mono: FloatArray, len: Int) {
            if (len <= 0) return
            if (sampleRate == TARGET_SR) {
                var i = 0
                while (i < len) {
                    emitMonoSample(mono[i])
                    i++
                }
                return
            }
            val ratio = sampleRate.toDouble() / TARGET_SR.toDouble()
            while (srcPos < len) {
                val idx = srcPos.toInt()
                val frac = (srcPos - idx).toFloat()
                val s0 = if (idx < 0) {
                    if (hasPrev) prevSample else mono[0]
                } else {
                    mono[idx]
                }
                val s1 = if (idx + 1 < len) mono[idx + 1] else mono[len - 1]
                emitMonoSample(s0 + (s1 - s0) * frac)
                srcPos += ratio
            }
            srcPos -= len
            prevSample = mono[len - 1]
            hasPrev = true
        }

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outByteBuf = codec.getOutputBuffer(outIdx)
                        if (outByteBuf != null && info.size > 0) {
                            outByteBuf.position(info.offset)
                            outByteBuf.limit(info.offset + info.size)
                            val bb = outByteBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val ch = channels.coerceAtLeast(1)
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = bb.asFloatBuffer()
                                val frames = fb.remaining() / ch
                                val mono = FloatArray(frames)
                                for (f in 0 until frames) {
                                    var sum = 0f
                                    for (c in 0 until ch) sum += fb.get()
                                    mono[f] = (sum / ch).coerceIn(-1f, 1f)
                                }
                                pushMonoFrame(mono, frames)
                            } else {
                                val sb = bb.asShortBuffer()
                                val frames = sb.remaining() / ch
                                val mono = FloatArray(frames)
                                val inv = 1f / (32768f * ch)
                                for (f in 0 until frames) {
                                    var sum = 0
                                    for (c in 0 until ch) sum += sb.get().toInt()
                                    mono[f] = (sum * inv).coerceIn(-1f, 1f)
                                }
                                pushMonoFrame(mono, frames)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                }
            }
            if (outCount > 0) {
                onChunk(outBuf, outCount)
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
        }
        return totalOutSamples.toFloat() / TARGET_SR.toFloat()
    }
}
