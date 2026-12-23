package com.airsub.offline

import android.content.Context

enum class SubtitleMode(val wireValue: String, val label: String) {
    BILINGUAL("bilingual", "中+日双语"),
    ZH_ONLY("zh_only", "仅中文"),
    JA_ONLY("ja_only", "仅日文");

    fun next(): SubtitleMode = when (this) {
        BILINGUAL -> ZH_ONLY
        ZH_ONLY -> JA_ONLY
        JA_ONLY -> BILINGUAL
    }

    companion object {
        fun fromWire(v: String?): SubtitleMode = entries.firstOrNull { it.wireValue == v } ?: BILINGUAL
    }
}

class PrefsManager(context: Context) {
    private val sp = context.getSharedPreferences("airsub_offline_prefs", Context.MODE_PRIVATE)

    var subtitleMode: SubtitleMode
        get() = SubtitleMode.fromWire(sp.getString("subtitle_mode", SubtitleMode.BILINGUAL.wireValue))
        set(value) = sp.edit().putString("subtitle_mode", value.wireValue).apply()

    var zhSizeSp: Float
        get() = sp.getFloat("zh_size_sp", 22f)
        set(value) = sp.edit().putFloat("zh_size_sp", value).apply()

    var jaSizeSp: Float
        get() = sp.getFloat("ja_size_sp", 16f)
        set(value) = sp.edit().putFloat("ja_size_sp", value).apply()

    var strokeWidthDp: Float
        get() = sp.getFloat("stroke_width_dp", 4.5f)
        set(value) = sp.edit().putFloat("stroke_width_dp", value).apply()

    var bottomOffsetPx: Int
        get() = sp.getInt("bottom_offset_px", 120)
        set(value) = sp.edit().putInt("bottom_offset_px", value).apply()

    var useMicFallback: Boolean
        get() = sp.getBoolean("use_mic_fallback", false)
        set(value) = sp.edit().putBoolean("use_mic_fallback", value).apply()

    var sakuraModelPath: String
        get() = sp.getString("sakura_model_path", "") ?: ""
        set(value) = sp.edit().putString("sakura_model_path", value).apply()

    var sakuraThreads: Int
        get() = sp.getInt("sakura_threads", 6)
        set(value) = sp.edit().putInt("sakura_threads", value.coerceIn(2, 8)).apply()

    var contextTurns: Int
        get() = sp.getInt("context_turns", 2)
        set(value) = sp.edit().putInt("context_turns", value.coerceIn(0, 3)).apply()

    var enableStreamTokens: Boolean
        get() = sp.getBoolean("enable_stream_tokens", true)
        set(value) = sp.edit().putBoolean("enable_stream_tokens", value).apply()

    var enableVulkanGpu: Boolean
        get() = sp.getBoolean("enable_vulkan_gpu", true)
        set(value) = sp.edit().putBoolean("enable_vulkan_gpu", value).apply()

    var useHfMirror: Boolean
        get() = sp.getBoolean("use_hf_mirror", true)
        set(value) = sp.edit().putBoolean("use_hf_mirror", value).apply()
}
