package com.example

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Foreground Service quản lý toàn bộ Camera2 + H.264 + AAC + Server HTTP/WebSocket
class IpCamService : Service() {

    interface Listener {
        fun onSnapshot(snapshot: ServiceSnapshot)
    }

    inner class LocalBinder : Binder() {
        fun getService(): IpCamService = this@IpCamService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()

    private lateinit var prefs: Prefs
    private lateinit var viewerHtmlBytes: ByteArray
    private lateinit var server: HttpWsServer
    private lateinit var videoPipeline: VideoPipeline
    private lateinit var audioPipeline: AudioPipeline

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var orientationListener: OrientationEventListener? = null
    private var screenReceiver: BroadcastReceiver? = null

    private var serverRunning = false
    private var serverPort = 8080
    private var serverError: String? = null

    private var live = false
    private var micEnabled = true
    private var facingFront = false
    private var hasFlash = false
    private var torchOn = false
    private var previewEnabled = true
    private var quality = QualityPreset.Q720
    private var fps = 30
    private var ratio = "auto"
    private var manualRot = 0
    private var deviceOrientation = 0 // 0, 90, 180, 270 (từ OrientationEventListener)
    private var sensorOrientation = 90
    private var videoWidth = 1280
    private var videoHeight = 720
    private var focusCaps = FocusCapabilities()
    private var focusMode = FocusModeChoice.CONTINUOUS
    private var focusDistance = 0f

    private var screenOff = false
    private var currentPreviewSurface: Surface? = null
    private var audioActive = false
    private var currentAvcConfig: Fmp4Muxer.AvcConfig? = null
    private var currentAudioConfig: ByteArray? = null
    private var streamEpochMs = 0L

    private var links: List<NetLink> = emptyList()
    private var viewers: List<ViewerInfo> = emptyList()
    private val logBuilder = StringBuilder()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale("vi", "VN"))

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        loadRememberedState()

        viewerHtmlBytes = try {
            assets.open("viewer.html").use { it.readBytes() }
        } catch (e: Exception) {
            "<h1>Không đọc được viewer.html</h1>".toByteArray(Charsets.UTF_8)
        }

        createNotificationChannel()
        initComponents()
        startServerInternal(prefs.port)
        refreshLinks()
        registerNetworkCallback()
        registerScreenReceiver()
        startOrientationWatcher()
    }

    private fun loadRememberedState() {
        serverPort = prefs.port
        quality = QualityPreset.fromHeight(prefs.qualityHeight)
        fps = prefs.fps
        ratio = prefs.ratio
        manualRot = prefs.manualRot
        facingFront = prefs.facingFront
        micEnabled = prefs.micEnabled
        previewEnabled = prefs.previewEnabled
    }

    private fun initComponents() {
        server = HttpWsServer(
            viewerHtmlProvider = { viewerHtmlBytes },
            configProvider = {
                HttpWsServer.ServerConfig(
                    port = serverPort,
                    pin = prefs.pin,
                    maxViewers = prefs.maxViewers,
                    title = prefs.viewerTitle
                )
            },
            stateProvider = { currentStreamState() },
            onViewersChanged = { list ->
                mainHandler.post {
                    viewers = list
                    updatePowerSuspendState()
                    updateNotificationIfLive()
                    emitSnapshot()
                }
            },
            onViewerNeedsKeyframe = {
                mainHandler.post {
                    if (live) {
                        videoPipeline.setSuspended(false)
                        if (audioActive) audioPipeline.setSuspended(false)
                        videoPipeline.requestSyncFrame()
                    }
                }
            },
            onLog = { msg -> appendLog(msg) }
        )

        videoPipeline = VideoPipeline(
            context = this,
            onCameraOpened = { w, h, sensorOri, flash, fCaps ->
                mainHandler.post {
                    videoWidth = w
                    videoHeight = h
                    sensorOrientation = sensorOri
                    hasFlash = flash
                    torchOn = false
                    focusCaps = fCaps
                    focusMode = when {
                        fCaps.hasContinuous -> FocusModeChoice.CONTINUOUS
                        fCaps.hasAuto -> FocusModeChoice.TAP
                        fCaps.hasManual -> FocusModeChoice.MANUAL
                        else -> FocusModeChoice.CONTINUOUS
                    }
                    focusDistance = 0f
                    server.broadcastState(currentStreamState())
                    emitSnapshot()
                }
            },
            onAvcConfig = { avc, w, h ->
                mainHandler.post {
                    videoWidth = w
                    videoHeight = h
                    currentAvcConfig = avc
                    publishInitSegment()
                    server.broadcastState(currentStreamState())
                    emitSnapshot()
                }
            },
            onVideoFragment = { frag, ptsUs, isKey ->
                server.broadcastVideo(frag, ptsUs, isKey)
            },
            onFatalError = { err ->
                mainHandler.post {
                    appendLog("Lỗi camera: $err")
                    stopCamera()
                }
            },
            onLog = { msg -> appendLog(msg) }
        )

        audioPipeline = AudioPipeline(
            onAudioConfig = { cfg ->
                mainHandler.post {
                    if (currentAudioConfig == null || !currentAudioConfig!!.contentEquals(cfg)) {
                        currentAudioConfig = cfg
                        if (currentAvcConfig != null) {
                            publishInitSegment()
                        }
                    }
                }
            },
            onAudioFragment = { frag, ptsUs ->
                server.broadcastAudio(frag, ptsUs)
            },
            onLog = { msg -> appendLog(msg) }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                appendLog("Người dùng bấm Dừng từ thông báo.")
                stopCamera()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopCamera()
        server.stop()
        unregisterNetworkCallback()
        unregisterScreenReceiver()
        orientationListener?.disable()
        releaseLocks()
        super.onDestroy()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onSnapshot(buildSnapshot())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun startCamera() {
        if (live) return
        if (!hasCameraPermission()) {
            appendLog("Chưa có quyền Camera, không thể bật phát.")
            emitSnapshot()
            return
        }
        if (!serverRunning) {
            startServerInternal(prefs.port)
        }

        // Bật Foreground Service (chỉ thêm kiểu microphone khi đã có quyền RECORD_AUDIO)
        val hasMicPerm = hasAudioPermission()
        promoteForeground(hasMicPerm)
        acquireLocks()

        val epochUs = SystemClock.elapsedRealtimeNanos() / 1000L
        streamEpochMs = System.currentTimeMillis()
        currentAvcConfig = null
        audioActive = false
        currentAudioConfig = if (hasMicPerm) AudioPipeline.DEFAULT_ASC_44100_MONO else null

        if (hasMicPerm) {
            audioActive = audioPipeline.start(epochUs, micEnabled)
            if (!audioActive) currentAudioConfig = null
        } else {
            appendLog("Chưa có quyền Micro — đang phát chế độ chỉ có hình.")
        }

        val pv = if (previewEnabled && !screenOff) currentPreviewSurface else null
        val ok = videoPipeline.start(epochUs, facingFront, quality, fps, pv)
        if (!ok) {
            audioPipeline.stop()
            audioActive = false
            demoteForeground()
            releaseLocks()
            emitSnapshot()
            return
        }

        live = true
        updatePowerSuspendState()
        updateNotificationIfLive()
        server.broadcastState(currentStreamState())
        appendLog(
            "Đã bật camera (${if (facingFront) "trước" else "sau"}, ${quality.height}p, ${fps}fps" +
                if (audioActive) ", có tiếng)." else ", chỉ hình)."
        )
        emitSnapshot()
    }

    fun stopCamera() {
        if (!live) return
        live = false
        videoPipeline.stop()
        audioPipeline.stop()
        audioActive = false
        torchOn = false
        currentAvcConfig = null
        currentAudioConfig = null
        server.broadcastState(currentStreamState())
        demoteForeground()
        releaseLocks()
        appendLog("Đã tắt camera.")
        emitSnapshot()
    }

    fun toggleCamera() {
        if (live) stopCamera() else startCamera()
    }

    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        prefs.micEnabled = enabled
        audioPipeline.setMicEnabled(enabled)
        server.broadcastState(currentStreamState())
        appendLog(if (enabled) "Đã bật mic." else "Đã tắt mic.")
        emitSnapshot()
    }

    fun toggleMic() = setMicEnabled(!micEnabled)

    fun switchCamera() {
        facingFront = !facingFront
        prefs.facingFront = facingFront
        appendLog("Đổi sang camera ${if (facingFront) "trước" else "sau"}.")
        if (live) {
            restartCameraPipeline()
        } else {
            emitSnapshot()
        }
    }

    fun toggleTorch() {
        if (!live || !hasFlash) return
        val next = !torchOn
        if (videoPipeline.setTorch(next)) {
            torchOn = next
            appendLog(if (next) "Đã bật đèn pin." else "Đã tắt đèn pin.")
            emitSnapshot()
        }
    }

    fun setQuality(preset: QualityPreset) {
        if (quality == preset) return
        quality = preset
        prefs.qualityHeight = preset.height
        appendLog("Độ phân giải: ${preset.label}.")
        if (live) restartCameraPipeline() else emitSnapshot()
    }

    fun setFps(newFps: Int) {
        if (fps == newFps) return
        fps = newFps
        prefs.fps = newFps
        appendLog("Số khung hình/giây: $newFps fps.")
        if (live) restartCameraPipeline() else emitSnapshot()
    }

    // Đổi tỉ lệ / xoay chỉ gửi metadata JSON, không xử lý pixel và không ngắt luồng
    fun setRatio(newRatio: String) {
        if (ratio == newRatio) return
        ratio = newRatio
        prefs.ratio = newRatio
        server.broadcastState(currentStreamState())
        appendLog("Tỉ lệ khung hình: ${if (newRatio == "auto") "Gốc" else newRatio}.")
        emitSnapshot()
    }

    fun rotateBy(delta: Int) {
        manualRot = ((manualRot + delta) % 360 + 360) % 360
        prefs.manualRot = manualRot
        server.broadcastState(currentStreamState())
        appendLog("Xoay khung hình thủ công: ${manualRot}°.")
        emitSnapshot()
    }

    fun setPreviewEnabled(enabled: Boolean) {
        if (previewEnabled == enabled) return
        previewEnabled = enabled
        prefs.previewEnabled = enabled
        val pv = if (previewEnabled && !screenOff) currentPreviewSurface else null
        videoPipeline.setPreviewSurface(pv)
        appendLog(if (enabled) "Đã bật xem trước." else "Đã tắt xem trước (tiết kiệm pin).")
        emitSnapshot()
    }

    fun attachPreviewSurface(surface: Surface?) {
        currentPreviewSurface = surface
        val pv = if (previewEnabled && !screenOff) surface else null
        videoPipeline.setPreviewSurface(pv)
    }

    fun setFocusMode(mode: FocusModeChoice) {
        if (!focusCaps.supported) return
        focusMode = mode
        videoPipeline.setFocusMode(mode, focusDistance)
        appendLog("Lấy nét: ${mode.label}.")
        emitSnapshot()
    }

    fun setManualFocusDistance(dist: Float) {
        if (!focusCaps.hasManual) return
        focusMode = FocusModeChoice.MANUAL
        focusDistance = dist.coerceIn(0f, focusCaps.minFocusDistance.coerceAtLeast(0f))
        videoPipeline.setManualFocusDistance(focusDistance)
        emitSnapshot()
    }

    fun focusAtNormalized(nx: Float, ny: Float) {
        if (!live || !focusCaps.supported) return
        if (focusCaps.hasAuto) focusMode = FocusModeChoice.TAP
        videoPipeline.focusAtPoint(nx, ny)
        appendLog("Đã lấy nét tại (${(nx * 100).toInt()}%, ${(ny * 100).toInt()}%).")
        emitSnapshot()
    }

    fun kickViewer(id: String) {
        val n = server.kick(id)
        if (n > 0) {
            appendLog(if (id == "all") "Đã mời tất cả ($n người) ra." else "Đã mời $id ra.")
        }
    }

    fun refreshLinks() {
        links = NetworkUtils.localIps(serverPort)
        updateNotificationIfLive()
        emitSnapshot()
    }

    fun applySettingsChanged() {
        val newPort = prefs.port
        if (newPort != serverPort || !serverRunning) {
            serverPort = newPort
            startServerInternal(newPort)
            refreshLinks()
        } else {
            emitSnapshot()
        }
        appendLog("Đã cập nhật cài đặt (cổng $serverPort, tối đa ${prefs.maxViewers} người xem).")
    }

    private fun restartCameraPipeline() {
        if (!live) return
        val epochUs = SystemClock.elapsedRealtimeNanos() / 1000L
        streamEpochMs = System.currentTimeMillis()
        videoPipeline.stop()
        audioPipeline.stop()
        currentAvcConfig = null

        val hasMicPerm = hasAudioPermission()
        audioActive = false
        currentAudioConfig = if (hasMicPerm) AudioPipeline.DEFAULT_ASC_44100_MONO else null
        if (hasMicPerm) {
            audioActive = audioPipeline.start(epochUs, micEnabled)
            if (!audioActive) currentAudioConfig = null
        }

        val pv = if (previewEnabled && !screenOff) currentPreviewSurface else null
        val ok = videoPipeline.start(epochUs, facingFront, quality, fps, pv)
        if (!ok) {
            stopCamera()
            return
        }
        updatePowerSuspendState()
        emitSnapshot()
    }

    private fun startServerInternal(port: Int) {
        serverPort = port
        val res = server.start(port)
        if (res.isSuccess) {
            serverRunning = true
            serverError = null
            appendLog("Server đang lắng nghe tại 0.0.0.0:$port")
        } else {
            serverRunning = false
            serverError = res.exceptionOrNull()?.message ?: "Không mở được cổng $port"
            appendLog("Lỗi mở cổng $port: $serverError")
        }
        emitSnapshot()
    }

    private fun publishInitSegment() {
        val avc = currentAvcConfig ?: return
        val aCfg = if (audioActive) currentAudioConfig else null
        val initSeg = Fmp4Muxer.buildInitSegment(
            width = videoWidth,
            height = videoHeight,
            fps = fps,
            avc = avc,
            audioSampleRate = Fmp4Muxer.AUDIO_SAMPLE_RATE,
            audioConfig = aCfg
        )
        val mime = Fmp4Muxer.buildMime(avc.codecString, aCfg != null)
        server.onInitSegment(mime, initSeg, streamEpochMs)
    }

    // Tính góc xoay tổng gửi tới trình duyệt người xem: bù hướng cảm biến/máy + góc xoay thủ công
    private fun computeTotalRotation(): Int {
        val autoRot = if (facingFront) {
            (sensorOrientation - deviceOrientation + 360) % 360
        } else {
            (sensorOrientation + deviceOrientation) % 360
        }
        return (autoRot + manualRot) % 360
    }

    private fun currentStreamState(): StreamState = StreamState(
        live = live,
        mic = micEnabled && audioActive,
        rot = computeTotalRotation(),
        ratio = ratio,
        mirror = false, // camera trước chỉ lật gương ở màn xem trước trên điện thoại
        w = videoWidth,
        h = videoHeight
    )

    // Không có người xem & màn hình tắt -> tạm dừng encoder để tiết kiệm pin
    private fun updatePowerSuspendState() {
        if (!live) return
        val shouldSuspend = screenOff && server.viewerCount == 0
        videoPipeline.setSuspended(shouldSuspend)
        if (audioActive) audioPipeline.setSuspended(shouldSuspend)
    }

    private fun promoteForeground(includeMic: Boolean) {
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (includeMic) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notif, type)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: SecurityException) {
            // Dự phòng an toàn trên Android 14+ nếu thiếu quyền microphone
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                } catch (_: Exception) {}
            }
        }
    }

    private fun demoteForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun updateNotificationIfLive() {
        if (!live) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 1, openIntent, piFlags)

        val stopIntent = Intent(this, IpCamService::class.java).apply { action = ACTION_STOP_ALL }
        val stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags)

        val urlHint = links.firstOrNull()?.url ?: "cổng $serverPort"
        val contentText = "${viewers.size} người xem · $urlHint"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val stopAction = Notification.Action.Builder(null, getString(R.string.notif_stop), stopPi).build()

        return builder
            .setSmallIcon(R.drawable.ic_notif_cam)
            .setContentTitle("ipCam đang phát trực tiếp")
            .setContentText(contentText)
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ipCam::StreamWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (_: Exception) {}

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "ipCam::WifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleLinkRefresh()
                override fun onLost(network: Network) = scheduleLinkRefresh()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleLinkRefresh()
            }
            networkCallback = cb
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
    }

    private fun scheduleLinkRefresh() {
        mainHandler.removeCallbacks(linkRefreshRunnable)
        mainHandler.postDelayed(linkRefreshRunnable, 600)
    }

    private val linkRefreshRunnable = Runnable { refreshLinks() }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOff = true
                        if (prefs.autoHidePreviewOnScreenOff) {
                            videoPipeline.setPreviewSurface(null)
                        }
                        updatePowerSuspendState()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOff = false
                        if (previewEnabled) {
                            videoPipeline.setPreviewSurface(currentPreviewSurface)
                        }
                        updatePowerSuspendState()
                    }
                }
            }
        }
        screenReceiver = rec
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(rec, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(rec, filter)
        }
    }

    private fun unregisterScreenReceiver() {
        try {
            screenReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        screenReceiver = null
    }

    private fun startOrientationWatcher() {
        val listener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = ((orientation + 45) / 90 * 90) % 360
                if (snapped != deviceOrientation) {
                    deviceOrientation = snapped
                    if (live) {
                        server.broadcastState(currentStreamState())
                    }
                    emitSnapshot()
                }
            }
        }
        if (listener.canDetectOrientation()) {
            listener.enable()
            orientationListener = listener
        }
    }

    fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg\n"
        mainHandler.post {
            logBuilder.insert(0, line)
            if (logBuilder.length > MAX_LOG_CHARS) {
                logBuilder.setLength(MAX_LOG_CHARS)
            }
            emitSnapshot()
        }
    }

    private fun buildSnapshot(): ServiceSnapshot = ServiceSnapshot(
        serverRunning = serverRunning,
        serverPort = serverPort,
        serverError = serverError,
        live = live,
        micEnabled = micEnabled,
        hasAudioPermission = hasAudioPermission(),
        facingFront = facingFront,
        hasFlash = hasFlash,
        torchOn = torchOn,
        previewEnabled = previewEnabled,
        quality = quality,
        fps = fps,
        ratio = ratio,
        manualRot = manualRot,
        totalRot = computeTotalRotation(),
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        sensorOrientation = sensorOrientation,
        focusCaps = focusCaps,
        focusMode = focusMode,
        focusDistance = focusDistance,
        pinEnabled = prefs.pin.isNotEmpty(),
        links = links,
        viewers = viewers,
        logText = logBuilder.toString()
    )

    private fun emitSnapshot() {
        val snap = buildSnapshot()
        for (l in listeners) {
            l.onSnapshot(snap)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ipcam_live"
        private const val NOTIF_ID = 1001
        private const val MAX_LOG_CHARS = 4000
        const val ACTION_STOP_ALL = "vn.ipcam.app.ACTION_STOP_ALL"
    }
}
