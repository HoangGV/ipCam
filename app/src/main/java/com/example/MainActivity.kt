package com.example

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class MainActivity : Activity(), IpCamService.Listener {

    private lateinit var prefs: Prefs
    private var service: IpCamService? = null
    private var bound = false
    private var autoStartHandled = false

    private var previewSurface: Surface? = null
    private var lastSnapshot = ServiceSnapshot()
    private var lastLinksRendered: List<NetLink>? = null
    private var lastViewersRendered: List<ViewerInfo>? = null
    private var lastFocusModes: List<FocusModeChoice> = emptyList()
    private var suppressSpinner = false

    private var pulseAnim: ObjectAnimator? = null
    private var ringAnim: AnimatorSet? = null

    // Thành phần giao diện
    private lateinit var rootScroll: ScrollView
    private lateinit var rootContent: LinearLayout
    private lateinit var btnSettings: Button
    private lateinit var chipLive: LinearLayout
    private lateinit var dotLive: View
    private lateinit var tvChipLive: TextView
    private lateinit var tvChipViewers: TextView
    private lateinit var tvChipServer: TextView

    private lateinit var previewBox: FrameLayout
    private lateinit var texturePreview: TextureView
    private lateinit var focusRing: View
    private lateinit var tvPreviewMsg: TextView
    private lateinit var btnTogglePreview: Button

    private lateinit var btnCam: Button
    private lateinit var btnMic: Button
    private lateinit var btnSwitchCam: Button
    private lateinit var btnTorch: Button
    private lateinit var spQuality: Spinner
    private lateinit var spFps: Spinner
    private lateinit var spRatio: Spinner
    private lateinit var tvRotLabel: TextView
    private lateinit var btnRotL: Button
    private lateinit var btnRotR: Button

    private lateinit var focusBox: LinearLayout
    private lateinit var spFocusMode: Spinner
    private lateinit var btnFocusCenter: Button
    private lateinit var focusSlideRow: LinearLayout
    private lateinit var seekFocusDist: SeekBar
    private lateinit var tvFocusHint: TextView

    private lateinit var linksContainer: LinearLayout
    private lateinit var btnRefreshLinks: Button
    private lateinit var tvPinInfo: TextView

    private lateinit var viewersContainer: LinearLayout
    private lateinit var tvViewersEmpty: TextView
    private lateinit var btnKickAll: Button
    private lateinit var tvLog: TextView

    private val qualityOptions = QualityPreset.entries
    private val fpsOptions = listOf(15, 24, 30)
    private val ratioKeys = listOf("auto", "16:9", "9:16", "4:3", "3:4", "1:1")
    private val ratioLabels = listOf(
        "Gốc (theo camera)",
        "16:9 (ngang)",
        "9:16 (dọc)",
        "4:3 (ngang)",
        "3:4 (dọc)",
        "1:1 (vuông)"
    )

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? IpCamService.LocalBinder)?.getService() ?: return
            service = svc
            bound = true
            svc.addListener(this@MainActivity)
            attachPreviewIfReady()
            maybeAutoStart()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_main)
        bindViews()
        setupEdgeToEdge()
        setupSpinners()
        setupClickListeners()
        setupPreviewTexture()

        // Khởi chạy và gắn kết Foreground Service
        val svcIntent = Intent(this, IpCamService::class.java)
        startService(svcIntent)
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        requestInitialPermissionsIfNeeded()
        maybePromptBatteryOptimization()
    }

    override fun onStart() {
        super.onStart()
        if (bound) {
            attachPreviewIfReady()
            service?.refreshLinks()
        }
    }

    override fun onStop() {
        super.onStop()
        // Activity xuống nền -> tháo preview surface để tiết kiệm GPU, camera vẫn phát nền
        service?.attachPreviewSurface(null)
    }

    override fun onDestroy() {
        pulseAnim?.cancel()
        ringAnim?.cancel()
        if (bound) {
            service?.attachPreviewSurface(null)
            service?.removeListener(this)
            try { unbindService(conn) } catch (_: Exception) {}
            bound = false
        }
        previewSurface?.release()
        previewSurface = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        previewBox.post { updatePreviewLayout(lastSnapshot) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SETTINGS && resultCode == RESULT_OK) {
            service?.applySettingsChanged()
            updateKeepScreenOn(lastSnapshot)
        }
    }

    private fun bindViews() {
        rootScroll = findViewById(R.id.rootScroll)
        rootContent = findViewById(R.id.rootContent)
        btnSettings = findViewById(R.id.btnSettings)
        chipLive = findViewById(R.id.chipLive)
        dotLive = findViewById(R.id.dotLive)
        tvChipLive = findViewById(R.id.tvChipLive)
        tvChipViewers = findViewById(R.id.tvChipViewers)
        tvChipServer = findViewById(R.id.tvChipServer)

        previewBox = findViewById(R.id.previewBox)
        texturePreview = findViewById(R.id.texturePreview)
        focusRing = findViewById(R.id.focusRing)
        tvPreviewMsg = findViewById(R.id.tvPreviewMsg)
        btnTogglePreview = findViewById(R.id.btnTogglePreview)

        btnCam = findViewById(R.id.btnCam)
        btnMic = findViewById(R.id.btnMic)
        btnSwitchCam = findViewById(R.id.btnSwitchCam)
        btnTorch = findViewById(R.id.btnTorch)
        spQuality = findViewById(R.id.spQuality)
        spFps = findViewById(R.id.spFps)
        spRatio = findViewById(R.id.spRatio)
        tvRotLabel = findViewById(R.id.tvRotLabel)
        btnRotL = findViewById(R.id.btnRotL)
        btnRotR = findViewById(R.id.btnRotR)

        focusBox = findViewById(R.id.focusBox)
        spFocusMode = findViewById(R.id.spFocusMode)
        btnFocusCenter = findViewById(R.id.btnFocusCenter)
        focusSlideRow = findViewById(R.id.focusSlideRow)
        seekFocusDist = findViewById(R.id.seekFocusDist)
        tvFocusHint = findViewById(R.id.tvFocusHint)

        linksContainer = findViewById(R.id.linksContainer)
        btnRefreshLinks = findViewById(R.id.btnRefreshLinks)
        tvPinInfo = findViewById(R.id.tvPinInfo)

        viewersContainer = findViewById(R.id.viewersContainer)
        tvViewersEmpty = findViewById(R.id.tvViewersEmpty)
        btnKickAll = findViewById(R.id.btnKickAll)
        tvLog = findViewById(R.id.tvLog)
    }

    private fun setupEdgeToEdge() {
        val baseL = rootContent.paddingLeft
        val baseT = rootContent.paddingTop
        val baseR = rootContent.paddingRight
        val baseB = rootContent.paddingBottom
        rootScroll.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            @Suppress("DEPRECATION")
            val left = insets.systemWindowInsetLeft
            @Suppress("DEPRECATION")
            val right = insets.systemWindowInsetRight
            rootContent.setPadding(baseL + left, baseT + top, baseR + right, baseB + bottom)
            insets
        }
    }

    private fun makeSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, R.layout.item_spinner, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }

    private fun setupSpinners() {
        spQuality.adapter = makeSpinnerAdapter(qualityOptions.map { it.label })
        spFps.adapter = makeSpinnerAdapter(fpsOptions.map { it.toString() })
        spRatio.adapter = makeSpinnerAdapter(ratioLabels)

        spQuality.onItemSelectedListener = simpleSelect { pos ->
            service?.setQuality(qualityOptions[pos])
        }
        spFps.onItemSelectedListener = simpleSelect { pos ->
            service?.setFps(fpsOptions[pos])
        }
        spRatio.onItemSelectedListener = simpleSelect { pos ->
            service?.setRatio(ratioKeys[pos])
        }
        spFocusMode.onItemSelectedListener = simpleSelect { pos ->
            val mode = lastFocusModes.getOrNull(pos) ?: return@simpleSelect
            service?.setFocusMode(mode)
        }
    }

    private fun simpleSelect(onPick: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            if (!suppressSpinner) onPick(position)
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupClickListeners() {
        btnSettings.setOnClickListener {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)
        }

        btnCam.setOnClickListener {
            if (lastSnapshot.live) {
                service?.stopCamera()
            } else {
                if (hasCameraPermission()) {
                    service?.startCamera()
                } else {
                    showCameraPermissionDialog()
                }
            }
        }

        btnMic.setOnClickListener {
            if (!hasAudioPermission()) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERM_AUDIO)
                return@setOnClickListener
            }
            service?.toggleMic()
        }

        btnSwitchCam.setOnClickListener { service?.switchCamera() }
        btnTorch.setOnClickListener { service?.toggleTorch() }
        btnRotL.setOnClickListener { service?.rotateBy(-90) }
        btnRotR.setOnClickListener { service?.rotateBy(90) }
        btnTogglePreview.setOnClickListener { service?.setPreviewEnabled(!lastSnapshot.previewEnabled) }
        btnRefreshLinks.setOnClickListener {
            service?.refreshLinks()
            Toast.makeText(this, "Đã làm mới địa chỉ IP", Toast.LENGTH_SHORT).show()
        }
        btnKickAll.setOnClickListener { service?.kickViewer("all") }

        btnFocusCenter.setOnClickListener {
            if (lastSnapshot.live && lastSnapshot.focusCaps.supported) {
                showFocusRing(previewBox.width / 2f, previewBox.height / 2f)
                service?.focusAtNormalized(0.5f, 0.5f)
            }
        }

        seekFocusDist.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val maxD = lastSnapshot.focusCaps.minFocusDistance
                if (maxD <= 0f) return
                // Trái = gần (minFocusDistance), Phải = xa (0f = vô cực)
                val dist = maxD * (1f - progress / 100f)
                service?.setManualFocusDistance(dist)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        previewBox.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP &&
                lastSnapshot.live &&
                lastSnapshot.previewEnabled &&
                lastSnapshot.focusCaps.supported
            ) {
                showFocusRing(ev.x, ev.y)
                val pt = mapTapToSensor(ev.x, ev.y, previewBox.width, previewBox.height)
                service?.focusAtNormalized(pt.first, pt.second)
                return@setOnTouchListener true
            }
            ev.action == MotionEvent.ACTION_DOWN
        }
    }

    private fun setupPreviewTexture() {
        texturePreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                previewSurface?.release()
                st.setDefaultBufferSize(lastSnapshot.videoWidth, lastSnapshot.videoHeight)
                previewSurface = Surface(st)
                attachPreviewIfReady()
                updatePreviewLayout(lastSnapshot)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                updatePreviewLayout(lastSnapshot)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                service?.attachPreviewSurface(null)
                previewSurface?.release()
                previewSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun attachPreviewIfReady() {
        val surf = previewSurface
        if (surf != null && surf.isValid) {
            service?.attachPreviewSurface(surf)
        }
    }

    override fun onSnapshot(snapshot: ServiceSnapshot) {
        val prev = lastSnapshot
        lastSnapshot = snapshot

        // Chip trạng thái phát
        chipLive.setBackgroundResource(if (snapshot.live) R.drawable.bg_chip_live else R.drawable.bg_chip)
        dotLive.setBackgroundResource(if (snapshot.live) R.drawable.bg_dot_live else R.drawable.bg_dot_off)
        tvChipLive.text = getString(if (snapshot.live) R.string.status_live else R.string.status_off)
        tvChipLive.setTextColor(getColor(if (snapshot.live) R.color.red_soft else R.color.txt))
        updateLivePulse(snapshot.live)

        // Chip người xem & server
        tvChipViewers.text = getString(R.string.viewers_count, snapshot.viewers.size)
        tvChipServer.text = if (snapshot.serverRunning) {
            getString(R.string.status_server_ok, snapshot.serverPort)
        } else {
            getString(R.string.status_server_err)
        }

        // Xem trước
        val showTex = snapshot.live && snapshot.previewEnabled
        texturePreview.visibility = if (showTex) View.VISIBLE else View.INVISIBLE
        btnTogglePreview.visibility = if (snapshot.live) View.VISIBLE else View.GONE
        btnTogglePreview.text = getString(if (snapshot.previewEnabled) R.string.preview_hide else R.string.preview_show)
        tvPreviewMsg.visibility = if (showTex) View.GONE else View.VISIBLE
        tvPreviewMsg.text = getString(
            if (!snapshot.live) R.string.preview_off_msg else R.string.preview_hidden_msg
        )

        if (prev.videoWidth != snapshot.videoWidth ||
            prev.videoHeight != snapshot.videoHeight ||
            prev.ratio != snapshot.ratio ||
            prev.manualRot != snapshot.manualRot ||
            prev.facingFront != snapshot.facingFront ||
            prev.sensorOrientation != snapshot.sensorOrientation ||
            prev.live != snapshot.live
        ) {
            previewBox.post { updatePreviewLayout(snapshot) }
        }

        // Nút điều khiển
        btnCam.text = getString(if (snapshot.live) R.string.btn_cam_off else R.string.btn_cam_on)
        btnCam.setBackgroundResource(if (snapshot.live) R.drawable.bg_btn_danger else R.drawable.bg_btn_primary)

        if (!snapshot.hasAudioPermission) {
            btnMic.text = getString(R.string.btn_mic_no_perm)
            btnMic.setBackgroundResource(R.drawable.bg_btn_off)
        } else {
            btnMic.text = getString(if (snapshot.micEnabled) R.string.btn_mic_on else R.string.btn_mic_off)
            btnMic.setBackgroundResource(if (snapshot.micEnabled) R.drawable.bg_btn else R.drawable.bg_btn_off)
        }

        btnSwitchCam.isEnabled = snapshot.live
        btnSwitchCam.alpha = if (snapshot.live) 1f else 0.45f

        btnTorch.visibility = if (snapshot.live && snapshot.hasFlash) View.VISIBLE else View.GONE
        btnTorch.text = getString(if (snapshot.torchOn) R.string.btn_torch_off else R.string.btn_torch_on)
        btnTorch.setBackgroundResource(if (snapshot.torchOn) R.drawable.bg_btn_primary else R.drawable.bg_btn)

        // Đồng bộ các Spinner không kích hoạt lại callback
        suppressSpinner = true
        val qIdx = qualityOptions.indexOf(snapshot.quality).coerceAtLeast(0)
        if (spQuality.selectedItemPosition != qIdx) spQuality.setSelection(qIdx)
        val fIdx = fpsOptions.indexOf(snapshot.fps).coerceAtLeast(0)
        if (spFps.selectedItemPosition != fIdx) spFps.setSelection(fIdx)
        val rIdx = ratioKeys.indexOf(snapshot.ratio).coerceAtLeast(0)
        if (spRatio.selectedItemPosition != rIdx) spRatio.setSelection(rIdx)
        tvRotLabel.text = getString(R.string.lbl_rot, snapshot.manualRot)

        // Lấy nét
        renderFocusUi(snapshot)
        suppressSpinner = false

        // Link, người xem, nhật ký
        tvPinInfo.text = getString(if (snapshot.pinEnabled) R.string.pin_on_info else R.string.pin_off_info)
        if (lastLinksRendered != snapshot.links) {
            lastLinksRendered = snapshot.links
            renderLinks(snapshot.links)
        }
        if (lastViewersRendered != snapshot.viewers) {
            lastViewersRendered = snapshot.viewers
            renderViewers(snapshot.viewers)
        }
        if (tvLog.text.toString() != snapshot.logText) {
            tvLog.text = snapshot.logText
        }

        updateKeepScreenOn(snapshot)
    }

    private fun renderFocusUi(snapshot: ServiceSnapshot) {
        val caps = snapshot.focusCaps
        if (!snapshot.live || !caps.supported) {
            focusBox.visibility = View.GONE
            return
        }
        focusBox.visibility = View.VISIBLE
        val modes = ArrayList<FocusModeChoice>()
        if (caps.hasContinuous) modes.add(FocusModeChoice.CONTINUOUS)
        if (caps.hasAuto) modes.add(FocusModeChoice.TAP)
        if (caps.hasManual) modes.add(FocusModeChoice.MANUAL)

        if (modes != lastFocusModes) {
            lastFocusModes = modes
            spFocusMode.adapter = makeSpinnerAdapter(modes.map { it.label })
        }
        val mIdx = modes.indexOf(snapshot.focusMode).coerceAtLeast(0)
        if (spFocusMode.selectedItemPosition != mIdx) spFocusMode.setSelection(mIdx)

        val isManual = snapshot.focusMode == FocusModeChoice.MANUAL && caps.hasManual
        focusSlideRow.visibility = if (isManual) View.VISIBLE else View.GONE
        tvFocusHint.text = getString(if (isManual) R.string.hint_focus_manual else R.string.hint_focus_tap)
        if (isManual && caps.minFocusDistance > 0f) {
            val pct = ((1f - snapshot.focusDistance / caps.minFocusDistance) * 100f).toInt().coerceIn(0, 100)
            if (seekFocusDist.progress != pct) seekFocusDist.progress = pct
        }
    }

    private fun renderLinks(links: List<NetLink>) {
        linksContainer.removeAllViews()
        if (links.isEmpty()) {
            val tv = TextView(this).apply {
                text = getString(R.string.no_ip_msg)
                setTextColor(getColor(R.color.mut))
                textSize = 13f
            }
            linksContainer.addView(tv)
            return
        }
        val dp = resources.displayMetrics.density
        for (item in links) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, (8 * dp).toInt())
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvUrl = TextView(this).apply {
                text = item.url
                setTextColor(getColor(R.color.link))
                textSize = 15f
                setTextIsSelectable(true)
            }
            val tvIface = TextView(this).apply {
                text = item.iface
                setTextColor(getColor(R.color.mut))
                textSize = 12f
            }
            infoCol.addView(tvUrl)
            infoCol.addView(tvIface)

            val btnCopy = Button(this).apply {
                text = getString(R.string.btn_copy)
                isAllCaps = false
                setTextColor(getColor(R.color.txt))
                textSize = 13f
                setBackgroundResource(R.drawable.bg_btn)
                minimumHeight = (44 * dp).toInt()
                setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), 0)
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ipCam URL", item.url))
                    text = getString(R.string.btn_copied)
                    postDelayed({ text = getString(R.string.btn_copy) }, 1500)
                }
            }
            row.addView(infoCol)
            row.addView(btnCopy)
            linksContainer.addView(row)
        }
    }

    private fun renderViewers(viewers: List<ViewerInfo>) {
        viewersContainer.removeAllViews()
        tvViewersEmpty.visibility = if (viewers.isEmpty()) View.VISIBLE else View.GONE
        btnKickAll.visibility = if (viewers.isNotEmpty()) View.VISIBLE else View.GONE
        val dp = resources.displayMetrics.density

        for ((idx, v) in viewers.withIndex()) {
            if (idx > 0) {
                val div = View(this).apply {
                    setBackgroundColor(getColor(R.color.line))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt())
                }
                viewersContainer.addView(div)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            }
            val tv = TextView(this).apply {
                text = "${v.id} · ${v.ip} · ${v.state}"
                setTextColor(getColor(R.color.txt))
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnKick = Button(this).apply {
                text = getString(R.string.btn_kick)
                isAllCaps = false
                setTextColor(getColor(R.color.txt))
                textSize = 13f
                setBackgroundResource(R.drawable.bg_btn)
                minimumHeight = (40 * dp).toInt()
                setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
                setOnClickListener { service?.kickViewer(v.id) }
            }
            row.addView(tv)
            row.addView(btnKick)
            viewersContainer.addView(row)
        }
    }

    // Cập nhật chiều cao khung xem trước theo tỉ lệ + ma trận xoay/lật gương (chỉ lật camera trước ở xem trước)
    private fun updatePreviewLayout(snap: ServiceSnapshot) {
        val boxW = previewBox.width
        if (boxW <= 0) return

        val displayRotDeg = currentDisplayRotationDegrees()
        val baseAuto = if (snap.facingFront) {
            (snap.sensorOrientation + displayRotDeg) % 360
        } else {
            (snap.sensorOrientation - displayRotDeg + 360) % 360
        }
        val viewRot = (baseAuto + snap.manualRot) % 360

        val rawW = snap.videoWidth.coerceAtLeast(2).toFloat()
        val rawH = snap.videoHeight.coerceAtLeast(2).toFloat()
        val effW = if (viewRot % 180 != 0) rawH else rawW
        val effH = if (viewRot % 180 != 0) rawW else rawH

        val targetAr = when (snap.ratio) {
            "16:9" -> 16f / 9f
            "9:16" -> 9f / 16f
            "4:3" -> 4f / 3f
            "3:4" -> 3f / 4f
            "1:1" -> 1f
            else -> effW / effH
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.58f).toInt().coerceAtLeast(360)
        val desiredH = (boxW / targetAr).toInt().coerceIn(240, maxH)
        val lp = previewBox.layoutParams
        if (lp.height != desiredH) {
            lp.height = desiredH
            previewBox.layoutParams = lp
        }

        val vw = boxW.toFloat()
        val vh = desiredH.toFloat()
        if (texturePreview.isAvailable) {
            texturePreview.surfaceTexture?.setDefaultBufferSize(snap.videoWidth, snap.videoHeight)
            val m = Matrix()
            val viewRect = RectF(0f, 0f, vw, vh)
            val bufRect = RectF(0f, 0f, rawH, rawW) // TextureView mặc định vẽ ngang
            val cx = viewRect.centerX()
            val cy = viewRect.centerY()

            val rotForTexture = (viewRot - 90 + 360) % 360
            // Tính tỉ lệ phủ gọn theo chiều xoay thực tế
            val dispW = if (viewRot % 180 != 0) rawH else rawW
            val dispH = if (viewRot % 180 != 0) rawW else rawH
            val fitScale = if (snap.ratio == "auto") min(vw / dispW, vh / dispH) else max(vw / dispW, vh / dispH)
            val sx = (rawW * fitScale) / vw
            val sy = (rawH * fitScale) / vh

            m.setScale(sx, sy, cx, cy)
            if (viewRot != 0) {
                // Bù biến dạng kích thước TextureView khi xoay
                val corr = if (viewRot % 180 != 0) {
                    val s = if (snap.ratio == "auto") min(vw / rawH, vh / rawW) else max(vw / rawH, vh / rawW)
                    m.reset()
                    m.setRectToRect(RectF(0f, 0f, vw, vh), RectF(0f, 0f, rawW * s, rawH * s), Matrix.ScaleToFit.CENTER)
                    m.postTranslate(cx - (rawW * s) / 2f, cy - (rawH * s) / 2f)
                    true
                } else false
                if (!corr) {
                    m.postRotate(viewRot.toFloat(), cx, cy)
                } else {
                    m.postRotate(viewRot.toFloat(), cx, cy)
                }
            }
            if (snap.facingFront) {
                m.postScale(-1f, 1f, cx, cy)
            }
            // Giữ biến bufRect và rotForTexture không thừa
            if (bufRect.width() > 0 && rotForTexture >= 0) {
                texturePreview.setTransform(m)
            }
        }
    }

    private fun currentDisplayRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }
        return when (r) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    // Quy đổi điểm chạm trên khung xem trước sang toạ độ cảm biến [0..1, 0..1]
    private fun mapTapToSensor(x: Float, y: Float, w: Int, h: Int): Pair<Float, Float> {
        if (w <= 0 || h <= 0) return 0.5f to 0.5f
        var nx = (x / w).coerceIn(0f, 1f)
        val ny = (y / h).coerceIn(0f, 1f)
        if (lastSnapshot.facingFront) nx = 1f - nx

        val displayRot = currentDisplayRotationDegrees()
        val baseAuto = if (lastSnapshot.facingFront) {
            (lastSnapshot.sensorOrientation + displayRot) % 360
        } else {
            (lastSnapshot.sensorOrientation - displayRot + 360) % 360
        }
        val rotRad = Math.toRadians(-((baseAuto + lastSnapshot.manualRot) % 360).toDouble())
        val dx = nx - 0.5f
        val dy = ny - 0.5f
        val rx = (dx * cos(rotRad) - dy * sin(rotRad) + 0.5).toFloat().coerceIn(0f, 1f)
        val ry = (dx * sin(rotRad) + dy * cos(rotRad) + 0.5).toFloat().coerceIn(0f, 1f)
        return rx to ry
    }

    private fun showFocusRing(cx: Float, cy: Float) {
        val size = focusRing.width.takeIf { it > 0 } ?: (68 * resources.displayMetrics.density).toInt()
        focusRing.x = cx - size / 2f
        focusRing.y = cy - size / 2f
        focusRing.visibility = View.VISIBLE
        focusRing.alpha = 1f
        focusRing.scaleX = 1.5f
        focusRing.scaleY = 1.5f

        ringAnim?.cancel()
        val sx = ObjectAnimator.ofFloat(focusRing, View.SCALE_X, 1.5f, 1f).setDuration(260)
        val sy = ObjectAnimator.ofFloat(focusRing, View.SCALE_Y, 1.5f, 1f).setDuration(260)
        val fade = ObjectAnimator.ofFloat(focusRing, View.ALPHA, 1f, 0f).apply {
            startDelay = 900
            duration = 350
        }
        ringAnim = AnimatorSet().apply {
            playTogether(sx, sy, fade)
            start()
        }
    }

    private fun updateLivePulse(isLive: Boolean) {
        if (isLive) {
            if (pulseAnim == null) {
                pulseAnim = ObjectAnimator.ofFloat(dotLive, View.ALPHA, 1f, 0.25f).apply {
                    duration = 800
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            } else if (!pulseAnim!!.isStarted) {
                pulseAnim?.start()
            }
        } else {
            pulseAnim?.cancel()
            dotLive.alpha = 1f
        }
    }

    private fun updateKeepScreenOn(snap: ServiceSnapshot) {
        val keep = prefs.keepScreenOn && snap.live && snap.previewEnabled
        if (keep) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestInitialPermissionsIfNeeded() {
        val needed = ArrayList<String>()
        if (!hasCameraPermission()) needed.add(Manifest.permission.CAMERA)
        if (!hasAudioPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) return

        AlertDialog.Builder(this)
            .setTitle(R.string.perm_title)
            .setMessage(R.string.perm_msg)
            .setCancelable(false)
            .setPositiveButton("Tiếp tục") { _, _ ->
                requestPermissions(needed.toTypedArray(), REQ_PERM_ALL)
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun showCameraPermissionDialog() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERM_ALL)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_denied_cam_title)
            .setMessage(R.string.perm_denied_cam_msg)
            .setPositiveButton(R.string.perm_open_settings) { _, _ ->
                val i = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(i)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_PERM_ALL -> {
                if (hasCameraPermission()) {
                    if (!hasAudioPermission()) {
                        Toast.makeText(
                            this,
                            "Không có quyền Micro — ipCam sẽ phát chỉ có hình.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    maybeAutoStart()
                } else {
                    showCameraPermissionDialog()
                }
            }
            REQ_PERM_AUDIO -> {
                if (hasAudioPermission()) {
                    service?.appendLog("Đã cấp quyền Micro. Tắt và bật lại camera để thu tiếng.")
                    Toast.makeText(this, "Đã cấp quyền Micro", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Từ chối quyền Micro — tiếp tục phát chỉ có hình.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun maybeAutoStart() {
        if (autoStartHandled) return
        val svc = service ?: return
        if (!hasCameraPermission()) return
        autoStartHandled = true
        if (prefs.autoStartCamera && !lastSnapshot.live) {
            svc.startCamera()
        }
    }

    @SuppressLint("BatteryLife")
    private fun maybePromptBatteryOptimization() {
        if (prefs.batteryPrompted) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            prefs.batteryPrompted = true
            return
        }
        prefs.batteryPrompted = true
        AlertDialog.Builder(this)
            .setTitle(R.string.battery_title)
            .setMessage(R.string.battery_msg)
            .setPositiveButton(R.string.battery_allow) { _, _ ->
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
            .setNegativeButton(R.string.battery_later, null)
            .show()
    }

    companion object {
        private const val REQ_PERM_ALL = 101
        private const val REQ_PERM_AUDIO = 102
        private const val REQ_SETTINGS = 201
    }
}
