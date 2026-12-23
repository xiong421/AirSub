package com.localasr.subtitle

import android.content.Context
import android.content.SharedPreferences

enum class SubtitleMode(val wireValue: String, val label: String) {
    BILINGUAL("bilingual", "日中双语"),
    ZH_ONLY("zh_only", "仅中文"),
    JA_ONLY("ja_only", "仅日文");

    fun next(): SubtitleMode = when (this) {
        BILINGUAL -> ZH_ONLY
        ZH_ONLY -> JA_ONLY
        JA_ONLY -> BILINGUAL
    }

    companion object {
        fun fromWire(value: String?): SubtitleMode =
            entries.firstOrNull { it.wireValue == value } ?: BILINGUAL
    }
}

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("local_ja_subtitle_prefs", Context.MODE_PRIVATE)

    var serverHost: String
        get() = prefs.getString("server_host", "192.168.1.100") ?: "192.168.1.100"
        set(value) = prefs.edit().putString("server_host", value.trim()).apply()

    var serverPort: Int
        get() = prefs.getInt("server_port", 8765)
        set(value) = prefs.edit().putInt("server_port", value).apply()

    var subtitleMode: SubtitleMode
        get() = SubtitleMode.fromWire(prefs.getString("subtitle_mode", SubtitleMode.BILINGUAL.wireValue))
        set(value) = prefs.edit().putString("subtitle_mode", value.wireValue).apply()

    var zhSizeSp: Float
        get() = prefs.getFloat("zh_size_sp", 22f)
        set(value) = prefs.edit().putFloat("zh_size_sp", value).apply()

    var jaSizeSp: Float
        get() = prefs.getFloat("ja_size_sp", 16f)
        set(value) = prefs.edit().putFloat("ja_size_sp", value).apply()

    var strokeWidthDp: Float
        get() = prefs.getFloat("stroke_width_dp", 4.5f)
        set(value) = prefs.edit().putFloat("stroke_width_dp", value).apply()

    var bottomOffsetPx: Int
        get() = prefs.getInt("bottom_offset_px", 120)
        set(value) = prefs.edit().putInt("bottom_offset_px", value).apply()

    var enablePartial: Boolean
        get() = prefs.getBoolean("enable_partial", false)
        set(value) = prefs.edit().putBoolean("enable_partial", value).apply()

    var useMicFallback: Boolean
        get() = prefs.getBoolean("use_mic_fallback", false)
        set(value) = prefs.edit().putBoolean("use_mic_fallback", value).apply()

    fun wsUrl(): String = "ws://$serverHost:$serverPort/ws/stream"
    fun healthUrl(): String = "http://$serverHost:$serverPort/health"
}
