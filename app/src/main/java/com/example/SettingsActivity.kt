package com.example

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast

// Màn hình Cài đặt: cổng, PIN, số người xem tối đa, tiêu đề và tùy chọn tiết kiệm pin
class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs

    private lateinit var etPort: EditText
    private lateinit var etPin: EditText
    private lateinit var etMaxViewers: EditText
    private lateinit var etTitle: EditText
    private lateinit var swAutoStart: Switch
    private lateinit var swKeepScreen: Switch
    private lateinit var swAutoHidePreview: Switch

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_settings)

        val scroll = findViewById<ScrollView>(R.id.settingsScroll)
        val root = findViewById<LinearLayout>(R.id.settingsRoot)
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            root.setPadding(
                baseL + insets.systemWindowInsetLeft,
                baseT + insets.systemWindowInsetTop,
                baseR + insets.systemWindowInsetRight,
                baseB + insets.systemWindowInsetBottom
            )
            insets
        }

        etPort = findViewById(R.id.etPort)
        etPin = findViewById(R.id.etPin)
        etMaxViewers = findViewById(R.id.etMaxViewers)
        etTitle = findViewById(R.id.etTitle)
        swAutoStart = findViewById(R.id.swAutoStart)
        swKeepScreen = findViewById(R.id.swKeepScreen)
        swAutoHidePreview = findViewById(R.id.swAutoHidePreview)

        etPort.setText(prefs.port.toString())
        etPin.setText(prefs.pin)
        etMaxViewers.setText(prefs.maxViewers.toString())
        etTitle.setText(prefs.viewerTitle)
        swAutoStart.isChecked = prefs.autoStartCamera
        swKeepScreen.isChecked = prefs.keepScreenOn
        swAutoHidePreview.isChecked = prefs.autoHidePreviewOnScreenOff

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnBatteryOpt).setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "ipCam đã được bỏ qua tối ưu hóa pin.", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Exception) {
                    Toast.makeText(this, "Không mở được mục tối ưu pin trên máy này.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            val portVal = etPort.text.toString().trim().toIntOrNull()
            if (portVal == null || portVal !in 1024..65535) {
                Toast.makeText(this, "Cổng phải nằm trong khoảng 1024 - 65535.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val maxV = etMaxViewers.text.toString().trim().toIntOrNull()
            if (maxV == null || maxV !in 1..30) {
                Toast.makeText(this, "Số người xem tối đa phải từ 1 đến 30.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            prefs.port = portVal
            prefs.pin = etPin.text.toString().trim()
            prefs.maxViewers = maxV
            prefs.viewerTitle = etTitle.text.toString().trim().ifBlank { "Xem trực tiếp" }
            prefs.autoStartCamera = swAutoStart.isChecked
            prefs.keepScreenOn = swKeepScreen.isChecked
            prefs.autoHidePreviewOnScreenOff = swAutoHidePreview.isChecked

            Toast.makeText(this, "Đã lưu cài đặt.", Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }
}
