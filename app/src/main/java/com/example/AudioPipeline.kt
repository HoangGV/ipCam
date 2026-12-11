package com.example

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Luồng thu âm AudioRecord -> MediaCodec AAC-LC mono 48 kbps
class AudioPipeline(
    private val onAudioConfig: (ByteArray) -> Unit,
    private val onAudioFragment: (fragment: ByteArray, ptsUs: Long) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val suspended = AtomicBoolean(false)
    @Volatile private var micEnabled = true
    @Volatile private var streamEpochUs = 0L

    private var recordThread: Thread? = null
    private var drainThread: Thread? = null

    private var audioRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var aec: AcousticEchoCanceler? = null

    private val seqNum = AtomicInteger(1)

    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
    }

    fun setSuspended(suspend: Boolean) {
        suspended.set(suspend)
    }

    @SuppressLint("MissingPermission")
    fun start(epochUs: Long, initialMicEnabled: Boolean): Boolean {
        stop()
        streamEpochUs = epochUs
        micEnabled = initialMicEnabled
        suspended.set(false)
        seqNum.set(1)

        val sampleRate = Fmp4Muxer.AUDIO_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onLog("Không khởi tạo được bộ đệm thu âm.")
            return false
        }
        val bufSize = (minBuf * 2).coerceAtLeast(PCM_FRAME_BYTES * 4)

        val rec = createAudioRecord(sampleRate, bufSize) ?: run {
            onLog("Không mở được micro, chuyển sang phát chỉ có hình.")
            return false
        }

        val enc = try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_FRAME_BYTES * 2)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            onLog("Lỗi khởi tạo mã hóa AAC: ${e.message}")
            try { rec.release() } catch (_: Exception) {}
            return false
        }

        // Bật xử lý lọc ồn / tự động khuếch đại / triệt vọng nếu máy hỗ trợ
        val sessionId = rec.audioSessionId
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}

        audioRecord = rec
        codec = enc
        running.set(true)

        try {
            rec.startRecording()
        } catch (e: Exception) {
            onLog("Không bắt đầu ghi âm được: ${e.message}")
            stop()
            return false
        }

        recordThread = Thread({ feedLoop(rec, enc) }, "ipcam-audio-in").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        drainThread = Thread({ drainLoop(enc) }, "ipcam-audio-out").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRate: Int, bufSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            try {
                val r = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (r.state == AudioRecord.STATE_INITIALIZED) return r
                r.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun feedLoop(rec: AudioRecord, enc: MediaCodec) {
        val pcm = ByteArray(PCM_FRAME_BYTES)
        var anchorPtsUs = -1L
        var samplesSinceAnchor = 0L

        while (running.get()) {
            val read = try {
                rec.read(pcm, 0, pcm.size)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) continue

            if (suspended.get()) {
                anchorPtsUs = -1L
                samplesSinceAnchor = 0L
                continue
            }

            // Khi tắt mic vẫn đẩy PCM im lặng để mạch thời gian không bị đứt
            if (!micEnabled) {
                Arrays.fill(pcm, 0, read, 0.toByte())
            }

            val nowPtsUs = (SystemClock.elapsedRealtimeNanos() / 1000L - streamEpochUs).coerceAtLeast(0L)
            if (anchorPtsUs < 0L) {
                anchorPtsUs = nowPtsUs
                samplesSinceAnchor = 0L
            }
            val expectedPtsUs = anchorPtsUs + (samplesSinceAnchor * 1_000_000L) / Fmp4Muxer.AUDIO_SAMPLE_RATE
            val driftUs = kotlin.math.abs(nowPtsUs - expectedPtsUs)
            val ptsUs = if (driftUs > 150_000L) {
                anchorPtsUs = nowPtsUs
                samplesSinceAnchor = 0L
                nowPtsUs
            } else {
                expectedPtsUs
            }
            samplesSinceAnchor += (read / 2).toLong()

            try {
                val inIdx = enc.dequeueInputBuffer(15_000)
                if (inIdx >= 0) {
                    val buf = enc.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        buf.put(pcm, 0, read)
                        enc.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                    }
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun drainLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var lastSampleTime = -1L

        while (running.get()) {
            val outIdx = try {
                enc.dequeueOutputBuffer(info, 25_000)
            } catch (_: Exception) {
                break
            }
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = enc.outputFormat
                    val csd0 = fmt.getByteBuffer("csd-0")
                    if (csd0 != null && csd0.remaining() > 0) {
                        val cfg = ByteArray(csd0.remaining())
                        csd0.duplicate().get(cfg)
                        onAudioConfig(cfg)
                    }
                }
                outIdx >= 0 -> {
                    try {
                        val buf = enc.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buf.get(data)

                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                onAudioConfig(data)
                            } else if (!suspended.get()) {
                                val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                var sampleTime = (ptsUs * Fmp4Muxer.AUDIO_SAMPLE_RATE) / 1_000_000L
                                if (lastSampleTime >= 0 && sampleTime < lastSampleTime + Fmp4Muxer.AAC_FRAME_SAMPLES) {
                                    sampleTime = lastSampleTime + Fmp4Muxer.AAC_FRAME_SAMPLES
                                }
                                lastSampleTime = sampleTime
                                val frag = Fmp4Muxer.buildAudioFragment(
                                    seqNumber = seqNum.getAndIncrement(),
                                    baseDecodeTimeSample = sampleTime,
                                    durationSamples = Fmp4Muxer.AAC_FRAME_SAMPLES.toInt(),
                                    aacSample = data
                                )
                                onAudioFragment(frag, ptsUs)
                            }
                        }
                    } finally {
                        try { enc.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { recordThread?.join(500) } catch (_: Exception) {}
        try { drainThread?.join(500) } catch (_: Exception) {}
        recordThread = null
        drainThread = null

        try { ns?.release() } catch (_: Exception) {}
        try { agc?.release() } catch (_: Exception) {}
        try { aec?.release() } catch (_: Exception) {}
        ns = null; agc = null; aec = null

        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }

    companion object {
        private const val PCM_FRAME_BYTES = 2048 // 1024 mẫu 16-bit mono
        // AudioSpecificConfig chuẩn cho AAC-LC 44100 Hz mono
        val DEFAULT_ASC_44100_MONO = byteArrayOf(0x12, 0x08)
    }
}
