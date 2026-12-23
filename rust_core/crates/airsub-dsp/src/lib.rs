use std::f32::consts::PI;

/// 16kHz Silero VAD 固定帧长（32ms = 512 samples）
pub const VAD_FRAME_SAMPLES: usize = 512;
pub const VAD_FRAME_BYTES: usize = VAD_FRAME_SAMPLES * 2;

/// 一阶高通滤波器（默认 80Hz，切掉电影低频爆炸/隆隆声与直流偏置，保留人声频段）
#[derive(Debug, Clone)]
pub struct HighPassFilter {
    enabled: bool,
    alpha: f32,
    prev_x: f32,
    prev_y: f32,
}

impl HighPassFilter {
    pub fn new(sample_rate: u32, cutoff_hz: f32, enabled: bool) -> Self {
        let sr = sample_rate.max(8000) as f32;
        let fc = cutoff_hz.max(1.0);
        let rc = 1.0 / (2.0 * PI * fc);
        let dt = 1.0 / sr;
        let alpha = rc / (rc + dt);
        Self {
            enabled,
            alpha,
            prev_x: 0.0,
            prev_y: 0.0,
        }
    }

    pub fn reset(&mut self) {
        self.prev_x = 0.0;
        self.prev_y = 0.0;
    }

    pub fn process_in_place(&mut self, samples: &mut [f32]) {
        if !self.enabled || samples.is_empty() {
            return;
        }
        let alpha = self.alpha;
        let mut prev_x = self.prev_x;
        let mut prev_y = self.prev_y;
        for s in samples.iter_mut() {
            let xi = *s;
            let yi = alpha * (prev_y + xi - prev_x);
            *s = yi;
            prev_x = xi;
            prev_y = yi;
        }
        self.prev_x = prev_x;
        self.prev_y = prev_y;
    }
}

/// 将 16-bit Signed LE PCM 转为 [-1.0, 1.0] 浮点切片
pub fn pcm16le_to_f32(pcm_bytes: &[u8], out: &mut Vec<f32>) {
    out.clear();
    out.reserve(pcm_bytes.len() / 2);
    for chunk in pcm_bytes.chunks_exact(2) {
        let sample = i16::from_le_bytes([chunk[0], chunk[1]]);
        out.push(sample as f32 / 32768.0);
    }
}

/// 计算一段语音的 RMS 均方根
pub fn compute_rms(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = samples.iter().map(|&v| (v as f64) * (v as f64)).sum();
    ((sum_sq / samples.len() as f64) + 1e-12).sqrt() as f32
}

/// 整句 RMS 自动增益控制（AGC，对齐服务端 [0.35, 6.0] 增益范围与 [-1.0, 1.0] 限幅）
pub fn normalize_utterance_agc(samples: &mut [f32], target_rms: f32, enabled: bool) {
    if !enabled || samples.is_empty() {
        return;
    }
    let rms = compute_rms(samples);
    if rms < 1e-4 {
        return;
    }
    let gain = (target_rms / rms).clamp(0.35, 6.0);
    for s in samples.iter_mut() {
        *s = (*s * gain).clamp(-1.0, 1.0);
    }
}

/// DRM / 隐私禁内录全零帧探测器：
/// Android 上当目标 App 声明 ALLOW_CAPTURE_BY_NONE 时，AudioPlaybackCapture 会持续吐出纯 0 字节。
/// 当连续全零达到阈值（默认 5 秒）时发出一次提示，一旦收到非零音频立即重置。
#[derive(Debug, Clone)]
pub struct DrmZeroDetector {
    consecutive_zero_ms: u32,
    threshold_ms: u32,
    warned: bool,
}

impl DrmZeroDetector {
    pub fn new(threshold_ms: u32) -> Self {
        Self {
            consecutive_zero_ms: 0,
            threshold_ms: threshold_ms.max(1000),
            warned: false,
        }
    }

    pub fn reset(&mut self) {
        self.consecutive_zero_ms = 0;
        self.warned = false;
    }

    /// 喂入原始 PCM16 字节与是否系统处于媒体播放状态；若触发 DRM 静音告警返回 Some(silent_seconds)
    pub fn observe(&mut self, pcm_bytes: &[u8], sample_rate: u32, media_active: bool) -> Option<u32> {
        if pcm_bytes.is_empty() || sample_rate == 0 {
            return None;
        }
        let all_zero = pcm_bytes.iter().all(|&b| b == 0);
        if !all_zero {
            self.consecutive_zero_ms = 0;
            self.warned = false;
            return None;
        }
        if !media_active {
            return None;
        }
        let samples = (pcm_bytes.len() / 2) as u64;
        let frame_ms = ((samples * 1000) / sample_rate as u64) as u32;
        self.consecutive_zero_ms = self.consecutive_zero_ms.saturating_add(frame_ms);
        if !self.warned && self.consecutive_zero_ms >= self.threshold_ms {
            self.warned = true;
            return Some(self.consecutive_zero_ms / 1000);
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn highpass_attenuates_dc_and_low_freq() {
        let mut hpf = HighPassFilter::new(16_000, 80.0, true);
        let mut dc = vec![0.5f32; 4000];
        hpf.process_in_place(&mut dc);
        // 经过 250ms 后直流分量应基本归零
        assert!(dc.last().unwrap().abs() < 0.01);
    }

    #[test]
    fn agc_boosts_quiet_voice_safely() {
        let mut quiet = vec![0.01f32; 512];
        normalize_utterance_agc(&mut quiet, 0.08, true);
        // 最大增益被限制在 6.0x
        assert!((quiet[0] - 0.06).abs() < 1e-4);
    }

    #[test]
    fn drm_zero_detector_triggers_once_when_media_active() {
        let mut det = DrmZeroDetector::new(5000);
        let zero_chunk = vec![0u8; 1280]; // 40ms @ 16kHz
        let mut triggered = 0;
        for _ in 0..150 {
            if det.observe(&zero_chunk, 16_000, true).is_some() {
                triggered += 1;
            }
        }
        assert_eq!(triggered, 1);
        // 收到有效音频后复位
        let mut active = vec![0u8; 1280];
        active[10] = 42;
        assert!(det.observe(&active, 16_000, true).is_none());
        assert_eq!(det.consecutive_zero_ms, 0);
    }
}
