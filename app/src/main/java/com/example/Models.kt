package com.example

// Cấu hình độ phân giải và bitrate giống bản Python gốc
enum class QualityPreset(
    val height: Int,
    val targetWidth: Int,
    val targetHeight: Int,
    val bitrate: Int,
    val label: String
) {
    Q360(360, 640, 360, 600_000, "360p (nhẹ nhất)"),
    Q480(480, 854, 480, 1_000_000, "480p"),
    Q720(720, 1280, 720, 2_000_000, "720p"),
    Q1080(1080, 1920, 1080, 4_000_000, "1080p (nặng)");

    companion object {
        fun fromHeight(h: Int): QualityPreset = entries.firstOrNull { it.height == h } ?: Q720
    }
}

enum class FocusModeChoice(val key: String, val label: String) {
    CONTINUOUS("continuous", "Tự động (liên tục)"),
    TAP("single-shot", "Chạm để lấy nét"),
    MANUAL("manual", "Thủ công");

    companion object {
        fun fromKey(k: String): FocusModeChoice = entries.firstOrNull { it.key == k } ?: CONTINUOUS
    }
}

data class NetLink(
    val iface: String,
    val ip: String,
    val url: String
)

data class ViewerInfo(
    val id: String,
    val ip: String,
    val state: String
)

// Trạng thái luồng gửi tới người xem (giữ nguyên tên trường JSON)
data class StreamState(
    val live: Boolean = false,
    val mic: Boolean = true,
    val rot: Int = 0,
    val ratio: String = "auto",
    val mirror: Boolean = false,
    val w: Int = 1280,
    val h: Int = 720
)

data class FocusCapabilities(
    val supported: Boolean = false,
    val hasContinuous: Boolean = false,
    val hasAuto: Boolean = false,
    val hasManual: Boolean = false,
    val minFocusDistance: Float = 0f,
    val activeArrayWidth: Int = 0,
    val activeArrayHeight: Int = 0
)

// Ảnh chụp toàn bộ trạng thái để cập nhật giao diện MainActivity
data class ServiceSnapshot(
    val serverRunning: Boolean = false,
    val serverPort: Int = 8080,
    val serverError: String? = null,
    val live: Boolean = false,
    val micEnabled: Boolean = true,
    val hasAudioPermission: Boolean = false,
    val facingFront: Boolean = false,
    val hasFlash: Boolean = false,
    val torchOn: Boolean = false,
    val previewEnabled: Boolean = true,
    val quality: QualityPreset = QualityPreset.Q720,
    val fps: Int = 30,
    val ratio: String = "auto",
    val manualRot: Int = 0,
    val totalRot: Int = 0,
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val sensorOrientation: Int = 90,
    val focusCaps: FocusCapabilities = FocusCapabilities(),
    val focusMode: FocusModeChoice = FocusModeChoice.CONTINUOUS,
    val focusDistance: Float = 0f,
    val pinEnabled: Boolean = false,
    val links: List<NetLink> = emptyList(),
    val viewers: List<ViewerInfo> = emptyList(),
    val logText: String = ""
)
