use serde::{Deserialize, Serialize};

/// 字幕显示模式
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SubtitleMode {
    Bilingual,
    ZhOnly,
    JaOnly,
}

impl SubtitleMode {
    pub fn from_str_lossy(s: &str) -> Self {
        match s.trim().to_ascii_lowercase().as_str() {
            "zh_only" | "zh" => Self::ZhOnly,
            "ja_only" | "ja" => Self::JaOnly,
            _ => Self::Bilingual,
        }
    }

    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Bilingual => "bilingual",
            Self::ZhOnly => "zh_only",
            Self::JaOnly => "ja_only",
        }
    }

    pub fn needs_translation(&self) -> bool {
        !matches!(self, Self::JaOnly)
    }
}

/// 机身温度等级（对齐 Android PowerManager.THERMAL_STATUS_*）
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[repr(i32)]
pub enum ThermalLevel {
    None = 0,
    Light = 1,
    Moderate = 2,
    Severe = 3,
    Critical = 4,
}

impl ThermalLevel {
    pub fn from_android_status(status: i32) -> Self {
        match status {
            0 => Self::None,
            1 => Self::Light,
            2 => Self::Moderate,
            3 => Self::Severe,
            s if s >= 4 => Self::Critical,
            _ => Self::None,
        }
    }

    /// 按温控等级推荐 Sakura-7B 推理线程数（默认保留 2 核给 4K 视频硬解与 UI）
    pub fn recommended_threads(&self, base_threads: i32) -> i32 {
        let base = base_threads.clamp(2, 8);
        match self {
            Self::None | Self::Light => base,
            Self::Moderate => base.min(4),
            Self::Severe | Self::Critical => base.min(3).max(2),
        }
    }
}

/// 音频预处理与断句配置（1:1 对齐已验证的电影/动漫参数）
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioConfig {
    pub sample_rate: u32,
    pub enable_highpass: bool,
    pub highpass_cutoff_hz: f32,
    pub enable_agc: bool,
    pub target_rms: f32,
    pub vad_threshold: f32,
    pub speech_pad_ms: u32,
    pub min_speech_duration_ms: u32,
    pub min_silence_duration_ms: u32,
    pub max_speech_duration_s: f32,
    pub scene_reset_silence_s: f32,
}

impl Default for AudioConfig {
    fn default() -> Self {
        Self {
            sample_rate: 16_000,
            enable_highpass: true,
            highpass_cutoff_hz: 80.0,
            enable_agc: true,
            target_rms: 0.08,
            vad_threshold: 0.58,
            speech_pad_ms: 180,
            min_speech_duration_ms: 450,
            min_silence_duration_ms: 260,
            max_speech_duration_s: 4.5,
            scene_reset_silence_s: 30.0,
        }
    }
}

/// Sakura-7B-Qwen2.5-v1.0 端侧推理配置
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SakuraConfig {
    /// GGUF 绝对路径（默认 sakura-7b-qwen2.5-v1.0-iq4xs.gguf，亦支持更低量化如 IQ3_M/IQ3_XS/Q3_K_M/Q4_0）
    pub model_path: String,
    /// 上下文窗口大小（默认 1024，兼顾 2 轮电影对白上下文与 LPDDR5X 带宽）
    pub n_ctx: u32,
    /// 推理线程数（一加 13 骁龙 8 Elite 默认 6，留 2 核给视频解码）
    pub n_threads: i32,
    /// 单句最大输出 Token 数
    pub max_tokens: u32,
    /// 采样温度（推荐 0.1 保持稳态精准）
    pub temperature: f32,
    /// 多轮对话历史轮数（默认 2，密集快语速背压时自动动态缩减）
    pub context_turns: usize,
    /// 启用 KV Cache Q8_0 量化与 Flash Attention
    pub enable_kv_q8: bool,
    pub enable_flash_attn: bool,
    /// 是否尝试 GPU Offload（仅在支持 OpenCL 的骁龙设备上开启实验加速，0=纯 CPU KleidiAI 最稳）
    pub n_gpu_layers: i32,
    /// 定稿后是否逐 Token 流式追加中文字幕（零推翻、首字约 0.4s）
    pub enable_stream_tokens: bool,
}

impl Default for SakuraConfig {
    fn default() -> Self {
        Self {
            model_path: String::new(),
            n_ctx: 1024,
            n_threads: 6,
            max_tokens: 128,
            temperature: 0.1,
            context_turns: 2,
            enable_kv_q8: true,
            enable_flash_attn: true,
            n_gpu_layers: 99,
            enable_stream_tokens: true,
        }
    }
}

/// 离线引擎初始化总配置
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EngineConfig {
    pub sensevoice_model_path: String,
    pub sensevoice_tokens_path: String,
    pub silero_vad_model_path: String,
    pub asr_language: String,
    pub asr_threads: i32,
    pub mode: SubtitleMode,
    pub audio: AudioConfig,
    pub sakura: SakuraConfig,
}

impl Default for EngineConfig {
    fn default() -> Self {
        Self {
            sensevoice_model_path: String::new(),
            sensevoice_tokens_path: String::new(),
            silero_vad_model_path: String::new(),
            asr_language: "ja".to_string(),
            asr_threads: 4,
            mode: SubtitleMode::Bilingual,
            audio: AudioConfig::default(),
            sakura: SakuraConfig::default(),
        }
    }
}

/// 引擎向 UI/悬浮窗推送的字幕与状态事件
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum SubtitleEvent {
    /// 引擎初始化或运行状态变化
    EngineStatus {
        ready: bool,
        stage: String,
        detail: String,
    },
    /// 日语整句定稿
    FinalJa {
        seq_id: u64,
        ja: String,
        asr_ms: u32,
    },
    /// Sakura-7B 逐 Token 流式追加中文（同一句只追加不推翻）
    StreamZh {
        seq_id: u64,
        ja: String,
        zh: String,
        ttft_ms: u32,
    },
    /// 中日双语整句最终定稿
    FinalZh {
        seq_id: u64,
        ja: String,
        zh: String,
        asr_ms: u32,
        translate_ms: u32,
        tokens_per_sec: f32,
    },
    /// 检测到目标 App 可能禁止系统内录（连续全零帧），提示切麦克风兜底
    DrmSilentWarning {
        silent_seconds: u32,
        message: String,
    },
    /// 实时性能遥测
    Metrics {
        asr_ms: u32,
        translate_ms: u32,
        tokens_per_sec: f32,
        kv_prefix_reused: bool,
        active_threads: i32,
        thermal_level: i32,
        queue_depth: usize,
        backend: String,
    },
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn subtitle_mode_roundtrip() {
        assert_eq!(SubtitleMode::from_str_lossy("bilingual"), SubtitleMode::Bilingual);
        assert_eq!(SubtitleMode::from_str_lossy("zh_only"), SubtitleMode::ZhOnly);
        assert_eq!(SubtitleMode::from_str_lossy("ja_only"), SubtitleMode::JaOnly);
        assert!(!SubtitleMode::JaOnly.needs_translation());
        assert!(SubtitleMode::Bilingual.needs_translation());
    }

    #[test]
    fn thermal_thread_scaling() {
        assert_eq!(ThermalLevel::None.recommended_threads(6), 6);
        assert_eq!(ThermalLevel::Moderate.recommended_threads(6), 4);
        assert_eq!(ThermalLevel::Severe.recommended_threads(6), 3);
        assert_eq!(ThermalLevel::Critical.recommended_threads(2), 2);
    }
}
