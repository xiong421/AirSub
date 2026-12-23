use std::collections::VecDeque;

use airsub_dsp::{
    compute_rms, normalize_utterance_agc, pcm16le_to_f32, HighPassFilter, VAD_FRAME_BYTES,
    VAD_FRAME_SAMPLES,
};
use airsub_protocol::AudioConfig;

/// 语音活动检测抽象接口（便于生产使用 Silero ONNX，测试注入确定性模拟实现）
pub trait VoiceActivityDetector: Send {
    fn speech_prob(&mut self, frame_f32: &[f32]) -> f32;
    fn reset(&mut self);
}

/// 轻量 RMS 能量 VAD 兜底（用于单元测试或未提供 silero_vad.onnx 时的降级保护）
#[derive(Debug, Clone)]
pub struct EnergyVadFallback {
    rms_scale: f32,
}

impl EnergyVadFallback {
    pub fn new(rms_scale: f32) -> Self {
        Self {
            rms_scale: rms_scale.max(1e-4),
        }
    }
}

impl Default for EnergyVadFallback {
    fn default() -> Self {
        Self::new(0.03)
    }
}

impl VoiceActivityDetector for EnergyVadFallback {
    fn speech_prob(&mut self, frame_f32: &[f32]) -> f32 {
        (compute_rms(frame_f32) / self.rms_scale).clamp(0.0, 1.0)
    }

    fn reset(&mut self) {}
}

#[cfg(feature = "native-sherpa")]
pub mod sherpa_vad {
    use super::*;
    use anyhow::{bail, Result};
    use std::ffi::{c_char, c_void, CString};

    extern "C" {
        fn airsub_silero_vad_create(
            model_path: *const c_char,
            threshold: f32,
            min_silence_duration: f32,
            min_speech_duration: f32,
            max_speech_duration: f32,
            sample_rate: i32,
            num_threads: i32,
        ) -> *const c_void;
        fn airsub_silero_vad_feed_and_is_speech(
            vad: *const c_void,
            samples: *const f32,
            n_samples: i32,
        ) -> i32;
        fn airsub_silero_vad_reset(vad: *const c_void);
        fn airsub_silero_vad_destroy(vad: *const c_void);
    }

    /// 基于 sherpa-onnx C-API 的 Silero VAD v5 推理器：
    /// 结合 Silero 抗电影 BGM 语音门控与帧 RMS 能量平滑，既能精准过滤配乐，又能保留换气谷点定位精度。
    pub struct SherpaSileroVad {
        handle: *const c_void,
        threshold: f32,
        smoothed_rms: f32,
    }

    unsafe impl Send for SherpaSileroVad {}

    impl SherpaSileroVad {
        pub fn new(model_path: &str, threshold: f32, sample_rate: u32) -> Result<Self> {
            let c_path = CString::new(model_path)?;
            // 内部最小静音/最短语音设为极小值，使 Detected() 实时反映当前 32ms 帧的人声状态，
            // 完整断句与换气谷点切分交由 Rust StreamingAudioPipeline 精确控制。
            let handle = unsafe {
                airsub_silero_vad_create(
                    c_path.as_ptr(),
                    threshold,
                    0.06,
                    0.06,
                    30.0,
                    sample_rate as i32,
                    1,
                )
            };
            if handle.is_null() {
                bail!("Silero VAD 初始化失败，请检查模型文件: {}", model_path);
            }
            Ok(Self {
                handle,
                threshold,
                smoothed_rms: 0.02,
            })
        }
    }

    impl Drop for SherpaSileroVad {
        fn drop(&mut self) {
            if !self.handle.is_null() {
                unsafe { airsub_silero_vad_destroy(self.handle) };
                self.handle = std::ptr::null();
            }
        }
    }

    impl VoiceActivityDetector for SherpaSileroVad {
        fn speech_prob(&mut self, frame_f32: &[f32]) -> f32 {
            let detected = unsafe {
                airsub_silero_vad_feed_and_is_speech(
                    self.handle,
                    frame_f32.as_ptr(),
                    frame_f32.len() as i32,
                )
            };
            let rms = compute_rms(frame_f32);
            self.smoothed_rms = self.smoothed_rms * 0.92 + rms * 0.08;
            let rel_energy = (rms / (self.smoothed_rms * 2.0 + 1e-4)).clamp(0.0, 1.0);
            if detected != 0 {
                // 超过阈值并保留微弱换气谷点的能量区分度，供 4.5s 长句谷点搜索使用
                (self.threshold + 0.04 + 0.36 * rel_energy).clamp(0.0, 1.0)
            } else {
                (self.threshold * 0.6 * rel_energy).clamp(0.0, self.threshold - 0.05)
            }
        }

        fn reset(&mut self) {
            self.smoothed_rms = 0.02;
            unsafe { airsub_silero_vad_reset(self.handle) };
        }
    }
}

/// 切句状态机产出的事件
#[derive(Debug, Clone)]
pub enum PipelineEvent {
    /// 完整可识别语音段（已完成 AGC 归一化）
    Final { audio: Vec<f32>, duration_ms: u32 },
    /// 长时间静音（默认 30s），通知翻译器清空上下文防止跨场景串台
    SceneReset,
}

/// 电影音频流前置滤波 + Silero VAD 动态断句与「换气谷点」切分状态机
/// 1:1 迁移自服务端已验证的 audio_pipeline.py，专为日语 SOV 稳态零闪烁体验调优。
pub struct StreamingAudioPipeline {
    cfg: AudioConfig,
    vad: Box<dyn VoiceActivityDetector>,
    frame_ms: f32,
    hpf: HighPassFilter,

    pcm_remainder: Vec<u8>,
    frame_scratch: Vec<f32>,

    preroll_frames: usize,
    preroll: VecDeque<Vec<f32>>,

    in_speech: bool,
    speech_frames: Vec<Vec<f32>>,
    speech_probs: Vec<f32>,
    silence_ms: f32,
    total_silence_ms: f32,
    scene_reset_emitted: bool,
    overlap_frames: usize,
}

impl StreamingAudioPipeline {
    pub fn new(cfg: AudioConfig, vad: Box<dyn VoiceActivityDetector>) -> Self {
        let sr = cfg.sample_rate.max(8000);
        let frame_ms = (VAD_FRAME_SAMPLES as f32 * 1000.0) / sr as f32;
        let preroll_frames = ((cfg.speech_pad_ms as f32 / frame_ms).round() as usize).max(1);
        let overlap_frames = ((160.0 / frame_ms).round() as usize).max(1);
        let hpf = HighPassFilter::new(sr, cfg.highpass_cutoff_hz, cfg.enable_highpass);

        Self {
            cfg,
            vad,
            frame_ms,
            hpf,
            pcm_remainder: Vec::with_capacity(VAD_FRAME_BYTES * 4),
            frame_scratch: Vec::with_capacity(VAD_FRAME_SAMPLES),
            preroll_frames,
            preroll: VecDeque::with_capacity(preroll_frames + 1),
            in_speech: false,
            speech_frames: Vec::with_capacity(160),
            speech_probs: Vec::with_capacity(160),
            silence_ms: 0.0,
            total_silence_ms: 0.0,
            scene_reset_emitted: false,
            overlap_frames,
        }
    }

    pub fn reset(&mut self) {
        self.pcm_remainder.clear();
        self.preroll.clear();
        self.speech_frames.clear();
        self.speech_probs.clear();
        self.in_speech = false;
        self.silence_ms = 0.0;
        self.total_silence_ms = 0.0;
        self.scene_reset_emitted = false;
        self.hpf.reset();
        self.vad.reset();
    }

    fn concat_and_normalize(&self, frames: &[Vec<f32>]) -> Vec<f32> {
        let total_len: usize = frames.iter().map(|f| f.len()).sum();
        let mut out = Vec::with_capacity(total_len);
        for f in frames {
            out.extend_from_slice(f);
        }
        normalize_utterance_agc(&mut out, self.cfg.target_rms, self.cfg.enable_agc);
        out
    }

    /// 喂入 16kHz 16-bit signed LE Mono PCM 字节流，返回零个或多个切句事件
    pub fn feed_pcm16(&mut self, pcm_bytes: &[u8]) -> Vec<PipelineEvent> {
        if pcm_bytes.is_empty() {
            return Vec::new();
        }
        self.pcm_remainder.extend_from_slice(pcm_bytes);
        let mut events = Vec::new();
        let mut offset = 0usize;

        while self.pcm_remainder.len() - offset >= VAD_FRAME_BYTES {
            let chunk = &self.pcm_remainder[offset..offset + VAD_FRAME_BYTES];
            offset += VAD_FRAME_BYTES;

            pcm16le_to_f32(chunk, &mut self.frame_scratch);
            self.hpf.process_in_place(&mut self.frame_scratch);
            let frame = self.frame_scratch.clone();
            let prob = self.vad.speech_prob(&frame);
            let is_speech = prob >= self.cfg.vad_threshold;

            if is_speech {
                self.total_silence_ms = 0.0;
                self.scene_reset_emitted = false;
                if !self.in_speech {
                    self.in_speech = true;
                    self.speech_frames.clear();
                    self.speech_probs.clear();
                    for pre in &self.preroll {
                        self.speech_frames.push(pre.clone());
                        self.speech_probs.push(0.0);
                    }
                    self.silence_ms = 0.0;
                }
                self.speech_frames.push(frame);
                self.speech_probs.push(prob);
                self.silence_ms = 0.0;
            } else {
                if self.preroll.len() >= self.preroll_frames {
                    self.preroll.pop_front();
                }
                self.preroll.push_back(frame.clone());
                if self.in_speech {
                    self.speech_frames.push(frame);
                    self.speech_probs.push(prob);
                    self.silence_ms += self.frame_ms;
                } else {
                    self.total_silence_ms += self.frame_ms;
                    if !self.scene_reset_emitted
                        && self.total_silence_ms >= self.cfg.scene_reset_silence_s * 1000.0
                    {
                        self.scene_reset_emitted = true;
                        events.push(PipelineEvent::SceneReset);
                    }
                }
            }

            if !self.in_speech {
                continue;
            }

            let utterance_ms = self.speech_frames.len() as f32 * self.frame_ms;
            let max_ms = self.cfg.max_speech_duration_s * 1000.0;

            // 情况 1：停顿达到阈值 -> 正常断句定稿
            if self.silence_ms >= self.cfg.min_silence_duration_ms as f32 {
                let active_ms = utterance_ms - self.silence_ms;
                if active_ms >= self.cfg.min_speech_duration_ms as f32 {
                    let audio = self.concat_and_normalize(&self.speech_frames);
                    events.push(PipelineEvent::Final {
                        audio,
                        duration_ms: utterance_ms as u32,
                    });
                }
                self.speech_frames.clear();
                self.speech_probs.clear();
                self.in_speech = false;
                self.silence_ms = 0.0;
                continue;
            }

            // 情况 2：连续长句达到上限 -> 在后半段 3 帧滑动窗口搜索 VAD 概率最低的「换气谷点」切分，避免腰斩词汇
            if utterance_ms >= max_ms {
                let total_n = self.speech_frames.len();
                let search_start = (self.preroll_frames + 10).max((total_n as f32 * 0.45) as usize);
                let search_end = (total_n.saturating_sub(3)).max(search_start + 1);
                let mut split_idx = total_n;

                if search_end > search_start + 3 && search_end < total_n {
                    let mut best_score = 999.0f32;
                    let mut best_i = total_n;
                    for idx in search_start..search_end {
                        let score = (self.speech_probs[idx - 1]
                            + self.speech_probs[idx]
                            + self.speech_probs[idx + 1])
                            / 3.0;
                        if score < best_score {
                            best_score = score;
                            best_i = idx;
                        }
                    }
                    if best_score < 0.72 {
                        split_idx = best_i;
                    }
                }

                let audio = self.concat_and_normalize(&self.speech_frames[..split_idx]);
                events.push(PipelineEvent::Final {
                    audio,
                    duration_ms: (split_idx as f32 * self.frame_ms) as u32,
                });

                if split_idx < total_n {
                    // 谷点之后的音频完整留给下一句开头
                    self.speech_frames = self.speech_frames.split_off(split_idx);
                    self.speech_probs = self.speech_probs.split_off(split_idx);
                } else {
                    let keep_from = total_n.saturating_sub(self.overlap_frames);
                    self.speech_frames = self.speech_frames.split_off(keep_from);
                    self.speech_probs = self.speech_probs.split_off(keep_from);
                }
            }
        }

        if offset > 0 {
            self.pcm_remainder.drain(..offset);
        }
        events
    }

    /// 流结束或暂停看门狗触发时吐出残留语音段
    pub fn flush(&mut self) -> Option<PipelineEvent> {
        if !self.in_speech || self.speech_frames.is_empty() {
            return None;
        }
        let utterance_ms = self.speech_frames.len() as f32 * self.frame_ms;
        if utterance_ms < self.cfg.min_speech_duration_ms as f32 {
            self.speech_frames.clear();
            self.speech_probs.clear();
            self.in_speech = false;
            return None;
        }
        let audio = self.concat_and_normalize(&self.speech_frames);
        self.speech_frames.clear();
        self.speech_probs.clear();
        self.in_speech = false;
        self.silence_ms = 0.0;
        Some(PipelineEvent::Final {
            audio,
            duration_ms: utterance_ms as u32,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct ScriptedVad {
        probs: Vec<f32>,
        idx: usize,
    }

    impl VoiceActivityDetector for ScriptedVad {
        fn speech_prob(&mut self, _frame_f32: &[f32]) -> f32 {
            let p = *self.probs.get(self.idx).unwrap_or(&0.0);
            self.idx += 1;
            p
        }

        fn reset(&mut self) {
            self.idx = 0;
        }
    }

    fn make_pcm_frames(n_frames: usize) -> Vec<u8> {
        let mut out = Vec::with_capacity(n_frames * VAD_FRAME_BYTES);
        for i in 0..(n_frames * VAD_FRAME_SAMPLES) {
            let s = ((i as f32 * 0.1).sin() * 12000.0) as i16;
            out.extend_from_slice(&s.to_le_bytes());
        }
        out
    }

    #[test]
    fn normal_pause_emits_final_utterance() {
        let mut probs = vec![0.1; 5]; // 静音 preroll
        probs.extend(vec![0.9; 25]); // 800ms 语音
        probs.extend(vec![0.1; 12]); // 384ms 停顿 (>260ms)
        let mut pipe = StreamingAudioPipeline::new(
            AudioConfig::default(),
            Box::new(ScriptedVad { probs, idx: 0 }),
        );
        let evs = pipe.feed_pcm16(&make_pcm_frames(42));
        let finals: Vec<_> = evs
            .into_iter()
            .filter(|e| matches!(e, PipelineEvent::Final { .. }))
            .collect();
        assert_eq!(finals.len(), 1);
    }

    #[test]
    fn long_speech_splits_at_breath_valley() {
        // 4.5s 约 141 帧，在第 100 帧附近制造明显换气低谷 (prob=0.60, 仍在阈值之上但 <0.72)
        let mut probs = vec![0.92; 150];
        probs[98] = 0.62;
        probs[99] = 0.59;
        probs[100] = 0.61;
        let mut pipe = StreamingAudioPipeline::new(
            AudioConfig::default(),
            Box::new(ScriptedVad { probs, idx: 0 }),
        );
        let evs = pipe.feed_pcm16(&make_pcm_frames(150));
        let first_final = evs.iter().find_map(|e| match e {
            PipelineEvent::Final { duration_ms, .. } => Some(*duration_ms),
            _ => None,
        });
        let dur = first_final.expect("应在达到上限时触发谷点切分");
        // 约 99 帧 * 32ms ≈ 3168ms（远小于 4500ms 硬切），证明成功在换气谷点切开
        assert!(dur > 2800 && dur < 3600, "unexpected split dur={dur}ms");
    }

    #[test]
    fn silence_for_30s_emits_scene_reset() {
        let mut cfg = AudioConfig::default();
        cfg.scene_reset_silence_s = 1.0; // 1s 便于快速测试
        let probs = vec![0.05; 40]; // 1280ms 静音
        let mut pipe = StreamingAudioPipeline::new(cfg, Box::new(ScriptedVad { probs, idx: 0 }));
        let evs = pipe.feed_pcm16(&make_pcm_frames(40));
        assert!(evs.iter().any(|e| matches!(e, PipelineEvent::SceneReset)));
    }
}
