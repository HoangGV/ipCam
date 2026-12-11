package com.example

import android.content.Context
import android.content.SharedPreferences

// Quản lý cài đặt và nhớ lựa chọn lần trước bằng SharedPreferences
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("ipcam_prefs", Context.MODE_PRIVATE)

    var port: Int
        get() = sp.getInt("port", 8080).coerceIn(1024, 65535)
        set(value) = sp.edit().putInt("port", value.coerceIn(1024, 65535)).apply()

    var pin: String
        get() = sp.getString("pin", "") ?: ""
        set(value) = sp.edit().putString("pin", value.trim()).apply()

    var maxViewers: Int
        get() = sp.getInt("max_viewers", 6).coerceIn(1, 30)
        set(value) = sp.edit().putInt("max_viewers", value.coerceIn(1, 30)).apply()

    var viewerTitle: String
        get() = (sp.getString("viewer_title", "Xem trực tiếp") ?: "Xem trực tiếp")
            .ifBlank { "Xem trực tiếp" }
        set(value) = sp.edit().putString("viewer_title", value.trim().ifBlank { "Xem trực tiếp" }).apply()

    var autoStartCamera: Boolean
        get() = sp.getBoolean("auto_start_cam", true)
        set(value) = sp.edit().putBoolean("auto_start_cam", value).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", true)
        set(value) = sp.edit().putBoolean("keep_screen_on", value).apply()

    var autoHidePreviewOnScreenOff: Boolean
        get() = sp.getBoolean("auto_hide_preview_off", true)
        set(value) = sp.edit().putBoolean("auto_hide_preview_off", value).apply()

    var qualityHeight: Int
        get() = sp.getInt("quality_h", 720)
        set(value) = sp.edit().putInt("quality_h", value).apply()

    var fps: Int
        get() = sp.getInt("fps", 30).let { if (it == 15 || it == 24 || it == 30) it else 30 }
        set(value) = sp.edit().putInt("fps", value).apply()

    var ratio: String
        get() = sp.getString("ratio", "auto") ?: "auto"
        set(value) = sp.edit().putString("ratio", value).apply()

    var manualRot: Int
        get() = (sp.getInt("manual_rot", 0) % 360 + 360) % 360
        set(value) = sp.edit().putInt("manual_rot", (value % 360 + 360) % 360).apply()

    var facingFront: Boolean
        get() = sp.getBoolean("facing_front", false)
        set(value) = sp.edit().putBoolean("facing_front", value).apply()

    var micEnabled: Boolean
        get() = sp.getBoolean("mic_enabled", true)
        set(value) = sp.edit().putBoolean("mic_enabled", value).apply()

    var previewEnabled: Boolean
        get() = sp.getBoolean("preview_enabled", true)
        set(value) = sp.edit().putBoolean("preview_enabled", value).apply()

    var batteryPrompted: Boolean
        get() = sp.getBoolean("battery_prompted", false)
        set(value) = sp.edit().putBoolean("battery_prompted", value).apply()
}
