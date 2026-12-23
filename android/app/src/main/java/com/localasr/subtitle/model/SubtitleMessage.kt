package com.localasr.subtitle.model

import org.json.JSONObject

data class SubtitleMessage(
    val type: String,
    val seqId: Int = 0,
    val ja: String = "",
    val zh: String = "",
    val latencyMs: Int = 0,
    val asrProfile: String = ""
) {
    companion object {
        fun parse(rawJson: String): SubtitleMessage? {
            return try {
                val obj = JSONObject(rawJson)
                SubtitleMessage(
                    type = obj.optString("type", ""),
                    seqId = obj.optInt("seq_id", 0),
                    ja = obj.optString("ja", ""),
                    zh = obj.optString("zh", ""),
                    latencyMs = obj.optInt("latency_ms", 0),
                    asrProfile = obj.optString("asr_profile", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
