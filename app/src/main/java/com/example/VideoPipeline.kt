package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

// Luồng Camera2 trực tiếp -> Surface đầu vào của MediaCodec H.264 phần cứng + Surface xem trước tùy chọn
class VideoPipeline(
    private val context: Context,
    private val onCameraOpened: (
        width: Int,
        height: Int,
        sensorOrientation: Int,
        hasFlash: Boolean,
        focusCaps: FocusCapabilities
    ) -> Unit,
    private val onAvcConfig: (avc: Fmp4Muxer.AvcConfig, width: Int, height: Int) -> Unit,
    private val onVideoFragment: (fragment: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit,
    private val onFatalError: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var drainThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val suspended = AtomicBoolean(false)
    private val seqNum = AtomicInteger(1)

    @Volatile private var streamEpochUs = 0L
    @Volatile private var activeFacingFront = false
    @Volatile private var activeQuality = QualityPreset.Q720
    @Volatile private var activeFps = 30
    @Volatile private var activeWidth = 1280
    @Volatile private var activeHeight = 720
    @Volatile private var activeSensorOrientation = 90
    @Volatile private var activeHasFlash = false
    @Volatile private var activeTorch = false
    @Volatile private var activeFocusMode = FocusModeChoice.CONTINUOUS
    @Volatile private var activeFocusDistance = 0f
    @Volatile private var activeFocusCaps = FocusCapabilities()
    @Volatile private var activeFpsRange: Range<Int> = Range(15, 30)
    @Volatile private var activeSensorArray: Rect? = null

    private var cameraId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    @Volatile private var previewSurface: Surface? = null

    @Volatile private var avcConfigSent = false
    private var retryCount = 0

    fun start(
        epochUs: Long,
        facingFront: Boolean,
        quality: QualityPreset,
        fps: Int,
        previewSurf: Surface?
    ): Boolean {
        stop()
        streamEpochUs = epochUs
        activeFacingFront = facingFront
        activeQuality = quality
        activeFps = fps
        previewSurface = previewSurf
        activeTorch = false
        suspended.set(false)
        avcConfigSent = false
        retryCount = 0
        seqNum.set(1)

        val cid = findCameraId(facingFront)
        if (cid == null) {
            onFatalError("Không tìm thấy camera phù hợp trên thiết bị.")
            return false
        }
        cameraId = cid

        val chars = try {
            cameraManager.getCameraCharacteristics(cid)
        } catch (e: Exception) {
            onFatalError("Không đọc được thông số camera: ${e.message}")
            return false
        }

        activeSensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeHasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        activeSensorArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        activeFocusCaps = readFocusCaps(chars, activeSensorArray)
        activeFocusMode = when {
            activeFocusCaps.hasContinuous -> FocusModeChoice.CONTINUOUS
            activeFocusCaps.hasAuto -> FocusModeChoice.TAP
            activeFocusCaps.hasManual -> FocusModeChoice.MANUAL
            else -> FocusModeChoice.CONTINUOUS
        }
        activeFocusDistance = 0f

        val chosenSize = chooseBestSize(chars, quality)
        activeWidth = chosenSize.width
        activeHeight = chosenSize.height
        activeFpsRange = chooseBestFpsRange(chars, fps)

        if (!startEncoder(activeWidth, activeHeight, fps, quality.bitrate)) {
            onFatalError("Không khởi tạo được bộ mã hóa H.264 phần cứng.")
            return false
        }

        running.set(true)
        cameraThread = HandlerThread("ipcam-cam2").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)

        drainThread = Thread({ drainLoop() }, "ipcam-h264-out").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }

        onCameraOpened(activeWidth, activeHeight, activeSensorOrientation, activeHasFlash, activeFocusCaps)
        openCameraInternal(cid)
        return true
    }

    // Gắn hoặc tháo Surface xem trước mà KHÔNG khởi động lại MediaCodec hay ngắt người xem
    fun setPreviewSurface(surface: Surface?) {
        val prev = previewSurface
        previewSurface = surface
        if (!running.get() || prev === surface) return
        cameraHandler?.post {
            if (running.get() && cameraDevice != null) {
                createSessionInternal()
            }
        }
    }

    fun setTorch(on: Boolean): Boolean {
        if (!activeHasFlash) return false
        activeTorch = on
        cameraHandler?.post { applyRepeatingRequest() }
        return true
    }

    fun setFocusMode(mode: FocusModeChoice, manualDistance: Float = activeFocusDistance) {
        if (!activeFocusCaps.supported) return
        activeFocusMode = mode
        activeFocusDistance = manualDistance.coerceIn(0f, activeFocusCaps.minFocusDistance.coerceAtLeast(0f))
        cameraHandler?.post { applyRepeatingRequest() }
    }

    fun setManualFocusDistance(distance: Float) {
        if (!activeFocusCaps.hasManual) return
        activeFocusMode = FocusModeChoice.MANUAL
        activeFocusDistance = distance.coerceIn(0f, activeFocusCaps.minFocusDistance.coerceAtLeast(0f))
        cameraHandler?.post { applyRepeatingRequest() }
    }

    // Lấy nét tại toạ độ chuẩn hoá (0..1, 0..1) trên ảnh cảm biến gốc
    fun focusAtPoint(nx: Float, ny: Float) {
        if (!running.get() || !activeFocusCaps.supported) return
        val rect = activeSensorArray ?: return
        val x = (nx.coerceIn(0f, 1f) * rect.width()).roundToInt()
        val y = (ny.coerceIn(0f, 1f) * rect.height()).roundToInt()
        val half = (minOf(rect.width(), rect.height()) * 0.08f).roundToInt().coerceAtLeast(40)
        val left = (x - half).coerceIn(0, rect.width() - 1)
        val top = (y - half).coerceIn(0, rect.height() - 1)
        val right = (x + half).coerceIn(left + 1, rect.width())
        val bottom = (y + half).coerceIn(top + 1, rect.height())
        val region = MeteringRectangle(left, top, right - left, bottom - top, MeteringRectangle.METERING_WEIGHT_MAX - 1)

        if (activeFocusCaps.hasAuto) {
            activeFocusMode = FocusModeChoice.TAP
        }
        cameraHandler?.post { triggerFocusRegion(region) }
    }

    fun setSuspended(suspend: Boolean) {
        val prev = suspended.getAndSet(suspend)
        if (prev == suspend) return
        val enc = encoder ?: return
        try {
            val b = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (suspend) 1 else 0)
            }
            enc.setParameters(b)
            if (!suspend) {
                requestSyncFrame()
            }
        } catch (_: Exception) {
        }
    }

    fun requestSyncFrame() {
        val enc = encoder ?: return
        try {
            val b = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            enc.setParameters(b)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running.set(false)
        cameraHandler?.removeCallbacksAndMessages(null)
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null

        try { encoder?.signalEndOfInputStream() } catch (_: Exception) {}
        try { drainThread?.join(600) } catch (_: Exception) {}
        drainThread = null

        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null

        try { encoderSurface?.release() } catch (_: Exception) {}
        encoderSurface = null

        try { cameraThread?.quitSafely() } catch (_: Exception) {}
        cameraThread = null
        cameraHandler = null
        activeTorch = false
    }

    private fun startEncoder(width: Int, height: Int, fps: Int, bitrate: Int): Boolean {
        val attempts = listOf(
            // Thử 1: CBR + Main/Baseline + không B-frame + độ trễ thấp realtime
            { createVideoFormat(width, height, fps, bitrate, cbr = true, lowLatency = true, profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) },
            // Thử 2: CBR + không chỉ định profile/low-latency (tránh lỗi trên một số SoC)
            { createVideoFormat(width, height, fps, bitrate, cbr = true, lowLatency = false, profile = null) },
            // Thử 3: Cấu hình tối thiểu tương thích mọi thiết bị
            { createVideoFormat(width, height, fps, bitrate, cbr = false, lowLatency = false, profile = null) }
        )
        for (makeFmt in attempts) {
            var mc: MediaCodec? = null
            try {
                mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mc.configure(makeFmt(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surf = mc.createInputSurface()
                mc.start()
                encoder = mc
                encoderSurface = surf
                return true
            } catch (_: Exception) {
                try { mc?.release() } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun createVideoFormat(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        cbr: Boolean,
        lowLatency: Boolean,
        profile: Int?
    ): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // keyframe mỗi 1 giây
        if (cbr) {
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }
        if (profile != null) {
            setInteger(MediaFormat.KEY_PROFILE, profile)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        }
        if (lowLatency) {
            setInteger(MediaFormat.KEY_PRIORITY, 0) // ưu tiên realtime
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(cid: String) {
        val h = cameraHandler ?: return
        try {
            cameraManager.openCamera(cid, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running.get()) {
                        camera.close()
                        return
                    }
                    retryCount = 0
                    cameraDevice = camera
                    createSessionInternal()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    scheduleReconnect("Camera bị ngắt kết nối")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    scheduleReconnect("Camera gặp lỗi (mã $error)")
                }
            }, h)
        } catch (e: Exception) {
            scheduleReconnect("Không mở được camera: ${e.message}")
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (!running.get()) return
        val cid = cameraId ?: return
        if (retryCount >= MAX_RETRIES) {
            onLog("$reason — đã thử mở lại $MAX_RETRIES lần nhưng thất bại.")
            onFatalError("$reason. Hãy bấm Bật camera để thử lại.")
            return
        }
        retryCount++
        val delayMs = (retryCount * 1500L).coerceAtMost(5000L)
        onLog("$reason — tự mở lại lần $retryCount/$MAX_RETRIES sau ${delayMs / 1000.0}s…")
        cameraHandler?.postDelayed({
            if (running.get() && cameraDevice == null) {
                openCameraInternal(cid)
            }
        }, delayMs)
    }

    private fun createSessionInternal() {
        val dev = cameraDevice ?: return
        val encSurf = encoderSurface ?: return
        val h = cameraHandler ?: return

        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        val surfaces = ArrayList<Surface>(2)
        surfaces.add(encSurf)
        val pv = previewSurface
        if (pv != null && pv.isValid) {
            surfaces.add(pv)
        }

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!running.get() || cameraDevice == null) {
                    try { session.close() } catch (_: Exception) {}
                    return
                }
                captureSession = session
                applyRepeatingRequest()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                // Nếu gắn preview thất bại -> thử lại chỉ với encoderSurface
                if (surfaces.size > 1 && running.get()) {
                    onLog("Không tạo được phiên kèm xem trước, chuyển sang chỉ mã hóa.")
                    previewSurface = null
                    createSessionInternal()
                } else {
                    scheduleReconnect("Cấu hình phiên camera thất bại")
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = surfaces.map { OutputConfiguration(it) }
                val cfg = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    { cmd -> h.post(cmd) },
                    callback
                )
                dev.createCaptureSession(cfg)
            } else {
                @Suppress("DEPRECATION")
                dev.createCaptureSession(surfaces, callback, h)
            }
        } catch (e: Exception) {
            scheduleReconnect("Lỗi tạo phiên camera: ${e.message}")
        }
    }

    private fun buildBaseRequest(dev: CameraDevice): CaptureRequest.Builder? {
        val encSurf = encoderSurface ?: return null
        val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(encSurf)
        val pv = previewSurface
        if (pv != null && pv.isValid) {
            builder.addTarget(pv)
        }
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeFpsRange)
        if (activeHasFlash) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (activeTorch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        }
        if (activeFocusCaps.supported) {
            when (activeFocusMode) {
                FocusModeChoice.CONTINUOUS -> {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }
                FocusModeChoice.TAP -> {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                }
                FocusModeChoice.MANUAL -> {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, activeFocusDistance)
                }
            }
        }
        return builder
    }

    private fun applyRepeatingRequest() {
        val dev = cameraDevice ?: return
        val sess = captureSession ?: return
        val h = cameraHandler ?: return
        try {
            val builder = buildBaseRequest(dev) ?: return
            sess.setRepeatingRequest(builder.build(), null, h)
        } catch (_: Exception) {
        }
    }

    private fun triggerFocusRegion(region: MeteringRectangle) {
        val dev = cameraDevice ?: return
        val sess = captureSession ?: return
        val h = cameraHandler ?: return
        try {
            val trigger = buildBaseRequest(dev) ?: return
            trigger.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            trigger.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            sess.capture(trigger.build(), null, h)

            val repeat = buildBaseRequest(dev) ?: return
            repeat.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            repeat.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            repeat.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            sess.setRepeatingRequest(repeat.build(), null, h)
        } catch (_: Exception) {
        }
    }

    private fun drainLoop() {
        val enc = encoder ?: return
        val info = MediaCodec.BufferInfo()
        val defaultDur90k = (Fmp4Muxer.VIDEO_TIMESCALE / activeFps.coerceAtLeast(1)).toInt()
        var lastPtsUs = -1L

        while (running.get()) {
            val outIdx = try {
                enc.dequeueOutputBuffer(info, 25_000)
            } catch (_: Exception) {
                break
            }
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = enc.outputFormat
                    val csd0 = fmt.getByteBuffer("csd-0")?.let { copyByteBuffer(it) }
                    val csd1 = fmt.getByteBuffer("csd-1")?.let { copyByteBuffer(it) }
                    val cfg = Fmp4Muxer.extractAvcConfig(csd0, csd1)
                    if (cfg != null) {
                        avcConfigSent = true
                        onAvcConfig(cfg, activeWidth, activeHeight)
                    }
                }
                outIdx >= 0 -> {
                    try {
                        val buf = enc.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val raw = ByteArray(info.size)
                            buf.get(raw)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                val cfg = Fmp4Muxer.extractAvcConfig(raw, null)
                                if (cfg != null && !avcConfigSent) {
                                    avcConfigSent = true
                                    onAvcConfig(cfg, activeWidth, activeHeight)
                                }
                            } else if (!suspended.get()) {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                // Dự phòng nếu encoder chèn SPS/PPS ngay trong khung IDR đầu tiên
                                if (!avcConfigSent && isKey) {
                                    val cfg = Fmp4Muxer.extractAvcConfig(raw, null)
                                    if (cfg != null) {
                                        avcConfigSent = true
                                        onAvcConfig(cfg, activeWidth, activeHeight)
                                    }
                                }
                                if (avcConfigSent) {
                                    val avcc = Fmp4Muxer.annexBToAvcc(raw)
                                    if (avcc.isNotEmpty()) {
                                        // Dùng chung đồng hồ elapsedRealtime với audio để không lệch tiếng
                                        var ptsUs = (SystemClock.elapsedRealtimeNanos() / 1000L - streamEpochUs)
                                            .coerceAtLeast(0L)
                                        if (lastPtsUs >= 0 && ptsUs <= lastPtsUs) {
                                            ptsUs = lastPtsUs + 1000L
                                        }
                                        val dur90k = if (lastPtsUs >= 0) {
                                            val deltaUs = (ptsUs - lastPtsUs).coerceIn(10_000L, 250_000L)
                                            ((deltaUs * Fmp4Muxer.VIDEO_TIMESCALE) / 1_000_000L).toInt()
                                        } else {
                                            defaultDur90k
                                        }
                                        lastPtsUs = ptsUs

                                        val baseDecode90k = (ptsUs * Fmp4Muxer.VIDEO_TIMESCALE) / 1_000_000L
                                        val frag = Fmp4Muxer.buildVideoFragment(
                                            seqNumber = seqNum.getAndIncrement(),
                                            baseDecodeTime90k = baseDecode90k,
                                            duration90k = dur90k,
                                            avccSample = avcc,
                                            isKeyFrame = isKey
                                        )
                                        onVideoFragment(frag, ptsUs, isKey)
                                    }
                                }
                            }
                        }
                    } finally {
                        try { enc.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun copyByteBuffer(bb: java.nio.ByteBuffer): ByteArray {
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun findCameraId(front: Boolean): String? {
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        var fallback: String? = null
        try {
            for (id in cameraManager.cameraIdList) {
                val c = cameraManager.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                if (fallback == null) fallback = id
                if (facing == want) return id
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    private fun readFocusCaps(chars: CameraCharacteristics, array: Rect?): FocusCapabilities {
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val minDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val hasContinuous = modes.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        val hasAuto = modes.contains(CameraCharacteristics.CONTROL_AF_MODE_AUTO)
        val hasManual = modes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF) && minDist > 0f
        val supported = hasContinuous || hasAuto || hasManual
        return FocusCapabilities(
            supported = supported,
            hasContinuous = hasContinuous,
            hasAuto = hasAuto,
            hasManual = hasManual,
            minFocusDistance = minDist,
            activeArrayWidth = array?.width() ?: 0,
            activeArrayHeight = array?.height() ?: 0
        )
    }

    // Chọn kích thước gần nhất với 16:9 theo độ phân giải người dùng chọn
    private fun chooseBestSize(chars: CameraCharacteristics, preset: QualityPreset): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(preset.targetWidth, preset.targetHeight)
        val codecSizes = map.getOutputSizes(MediaCodec::class.java) ?: emptyArray()
        val pvSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toSet() ?: emptySet()
        val candidates = codecSizes.filter { it.width % 2 == 0 && it.height % 2 == 0 }
            .let { list ->
                val common = list.filter { it in pvSizes }
                if (common.isNotEmpty()) common else list
            }
        if (candidates.isEmpty()) return Size(preset.targetWidth, preset.targetHeight)

        val targetAr = 16.0 / 9.0
        val targetPixels = preset.targetWidth.toDouble() * preset.targetHeight.toDouble()
        return candidates.minBy { sz ->
            val w = maxOf(sz.width, sz.height).toDouble()
            val h = minOf(sz.width, sz.height).toDouble()
            val arDiff = abs(w / h - targetAr)
            val heightDiff = abs(h - preset.targetHeight) / preset.targetHeight.toDouble()
            val pixDiff = abs(w * h - targetPixels) / targetPixels
            // Ưu tiên sát chiều cao mong muốn và tỉ lệ 16:9
            heightDiff * 3.0 + arDiff * 4.0 + pixDiff * 0.5
        }
    }

    private fun chooseBestFpsRange(chars: CameraCharacteristics, targetFps: Int): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return Range(targetFps, targetFps)
        if (ranges.isEmpty()) return Range(targetFps, targetFps)
        return ranges.minBy { r ->
            val upperDiff = abs(r.upper - targetFps)
            val lowerPenalty = abs(r.lower - targetFps)
            val overPenalty = if (r.upper > targetFps) 50 else 0
            upperDiff * 10 + lowerPenalty + overPenalty
        }
    }

    companion object {
        private const val MAX_RETRIES = 5
    }
}
