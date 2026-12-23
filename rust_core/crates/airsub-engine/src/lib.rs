use std::collections::VecDeque;
use std::sync::atomic::{AtomicI32, AtomicU64, AtomicU8, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};

use airsub_asr::AsrEngine;
use airsub_dsp::DrmZeroDetector;
use airsub_protocol::{EngineConfig, SubtitleEvent, SubtitleMode, ThermalLevel};
use airsub_sakura::SakuraTranslator;
use airsub_vad::{PipelineEvent, StreamingAudioPipeline, VoiceActivityDetector};
use anyhow::Result;
use crossbeam_channel::{bounded, Receiver, Sender, TrySendError};
use log::{info, warn};

/// 事件回调闭包（由 Android JNI 或测试夹具注入）
pub type EventCallback = Arc<dyn Fn(SubtitleEvent) + Send + Sync>;

enum AudioCmd {
    Pcm { bytes: Vec<u8>, media_active: bool },
    Flush,
    Reset,
    Shutdown,
}

enum TranslateCmd {
    Utterance {
        seq_id: u64,
        ja: String,
        asr_ms: u32,
    },
    SceneReset,
    SetThermal(ThermalLevel),
    ClearKv,
    Shutdown,
}

fn mode_to_u8(m: SubtitleMode) -> u8 {
    match m {
        SubtitleMode::Bilingual => 0,
        SubtitleMode::ZhOnly => 1,
        SubtitleMode::JaOnly => 2,
    }
}

fn u8_to_mode(v: u8) -> SubtitleMode {
    match v {
        1 => SubtitleMode::ZhOnly,
        2 => SubtitleMode::JaOnly,
        _ => SubtitleMode::Bilingual,
    }
}

/// 纯端侧实时字幕双流水线引擎：
/// - 线程 1 (ASR Worker): 80Hz 高通 + AGC + Silero VAD 换气谷点切句 + SenseVoiceSmall (~45ms)
/// - 线程 2 (Sakura Worker): Sakura-7B-Qwen2.5-v1.0 专精翻译 + LCP KV 复用 + 逐 Token 流式输出 + 2 槽背压防滞后
pub struct OfflineSubtitleEngine {
    audio_tx: Sender<AudioCmd>,
    translate_tx: Sender<TranslateCmd>,
    mode_atomic: Arc<AtomicU8>,
    thermal_atomic: Arc<AtomicI32>,
    asr_thread: Option<JoinHandle<()>>,
    tr_thread: Option<JoinHandle<()>>,
}

impl OfflineSubtitleEngine {
    /// 启动引擎（接受已构建好的 VAD / ASR / Sakura 后端，便于生产与单测完全统一）
    pub fn start_with_backends(
        cfg: EngineConfig,
        vad: Box<dyn VoiceActivityDetector>,
        mut asr: Box<dyn AsrEngine>,
        mut sakura: Box<dyn SakuraTranslator>,
        on_event: EventCallback,
    ) -> Result<Self> {
        let mode_atomic = Arc::new(AtomicU8::new(mode_to_u8(cfg.mode)));
        let thermal_atomic = Arc::new(AtomicI32::new(ThermalLevel::None as i32));
        let seq_counter = Arc::new(AtomicU64::new(0));

        // 128 帧 * 40ms ≈ 5.1s 音频弹性缓冲，防止采集线程被阻塞
        let (audio_tx, audio_rx) = bounded::<AudioCmd>(128);
        // 翻译队列上限设为 2，避免 7B 遇到密集急口令时无限排队导致字幕越看越滞后
        let (translate_tx, translate_rx) = bounded::<TranslateCmd>(2);

        let base_threads = cfg.sakura.n_threads;
        let max_context_turns = cfg.sakura.context_turns;
        let sample_rate = cfg.audio.sample_rate;
        let audio_cfg = cfg.audio.clone();

        // 线程 2：Sakura-7B 专精翻译工作线程
        let tr_cb = Arc::clone(&on_event);
        let tr_thermal = Arc::clone(&thermal_atomic);
        let tr_rx_for_depth = translate_rx.clone();
        let tr_thread = thread::Builder::new()
            .name("airsub-sakura-7b".to_string())
            .spawn(move || {
                let backend_label = sakura.backend_info();
                tr_cb(SubtitleEvent::EngineStatus {
                    ready: false,
                    stage: "warmup_sakura".to_string(),
                    detail: format!("正在预热 Sakura-7B [{}]...", backend_label),
                });
                if let Err(e) = sakura.warmup() {
                    warn!("Sakura-7B 预热异常: {e}");
                }
                tr_cb(SubtitleEvent::EngineStatus {
                    ready: true,
                    stage: "ready".to_string(),
                    detail: format!("离线引擎就绪 [{}]", backend_label),
                });

                let mut history: VecDeque<(String, String)> = VecDeque::with_capacity(max_context_turns + 1);
                let mut active_threads = base_threads;

                while let Ok(cmd) = translate_rx.recv() {
                    match cmd {
                        TranslateCmd::Shutdown => break,
                        TranslateCmd::SceneReset => {
                            history.clear();
                            sakura.clear_kv_cache();
                            info!("长时间静音触发场景重置：已清空 Sakura-7B 对话上下文与 KV 缓存");
                        }
                        TranslateCmd::ClearKv => {
                            history.clear();
                            sakura.clear_kv_cache();
                        }
                        TranslateCmd::SetThermal(level) => {
                            let target = level.recommended_threads(base_threads);
                            if target != active_threads {
                                active_threads = target;
                                sakura.set_threads(active_threads);
                                info!("温控等级 {:?} -> 动态调整 Sakura-7B 线程数为 {}", level, active_threads);
                            }
                        }
                        TranslateCmd::Utterance { seq_id, ja, asr_ms } => {
                            let queue_depth = tr_rx_for_depth.len();
                            // 背压加速：若已有下一句在排队，本句临时将上下文轮数降为 0 迅速追平进度
                            let effective_turns = if queue_depth > 0 { 0 } else { max_context_turns };

                            let ja_for_cb = ja.clone();
                            let stream_cb = Arc::clone(&tr_cb);
                            let mut on_delta = |partial_zh: &str, ttft_ms: u32| {
                                stream_cb(SubtitleEvent::StreamZh {
                                    seq_id,
                                    ja: ja_for_cb.clone(),
                                    zh: partial_zh.to_string(),
                                    ttft_ms,
                                });
                            };

                            match sakura.translate_streaming(&ja, &history, effective_turns, &mut on_delta) {
                                Ok(res) if !res.zh.is_empty() => {
                                    if max_context_turns > 0 {
                                        if history.len() >= max_context_turns {
                                            history.pop_front();
                                        }
                                        history.push_back((ja.clone(), res.zh.clone()));
                                    }
                                    tr_cb(SubtitleEvent::FinalZh {
                                        seq_id,
                                        ja,
                                        zh: res.zh,
                                        asr_ms,
                                        translate_ms: res.elapsed_ms,
                                        tokens_per_sec: res.tokens_per_sec,
                                    });
                                    tr_cb(SubtitleEvent::Metrics {
                                        asr_ms,
                                        translate_ms: res.elapsed_ms,
                                        tokens_per_sec: res.tokens_per_sec,
                                        kv_prefix_reused: res.reused_tokens > 0,
                                        active_threads,
                                        thermal_level: tr_thermal.load(Ordering::Relaxed),
                                        queue_depth,
                                        backend: backend_label.clone(),
                                    });
                                }
                                Ok(_) => {}
                                Err(e) => {
                                    warn!("Sakura-7B 翻译失败 (seq={seq_id}): {e}");
                                    // 失败时仍把日文原句推送上屏，避免观众漏看
                                    tr_cb(SubtitleEvent::FinalJa { seq_id, ja, asr_ms });
                                }
                            }
                        }
                    }
                }
            })?;

        // 线程 1：DSP + Silero VAD + SenseVoiceSmall ASR 工作线程
        let asr_cb = Arc::clone(&on_event);
        let asr_mode = Arc::clone(&mode_atomic);
        let asr_tr_tx = translate_tx.clone();
        let asr_seq = Arc::clone(&seq_counter);
        let asr_thread = thread::Builder::new()
            .name("airsub-vad-asr".to_string())
            .spawn(move || {
                let mut pipeline = StreamingAudioPipeline::new(audio_cfg, vad);
                let mut drm_det = DrmZeroDetector::new(5000);
                if let Err(e) = asr.warmup() {
                    warn!("SenseVoiceSmall 预热异常: {e}");
                }

                let handle_pipe_event = |ev: PipelineEvent,
                                         asr_engine: &mut Box<dyn AsrEngine>,
                                         tr_tx: &Sender<TranslateCmd>,
                                         cb: &EventCallback,
                                         mode_atom: &Arc<AtomicU8>,
                                         seq_atom: &Arc<AtomicU64>| {
                    match ev {
                        PipelineEvent::SceneReset => {
                            let _ = tr_tx.try_send(TranslateCmd::SceneReset);
                        }
                        PipelineEvent::Final { audio, .. } => {
                            match asr_engine.transcribe(&audio, sample_rate) {
                                Ok(res) if !res.text.is_empty() => {
                                    let seq_id = seq_atom.fetch_add(1, Ordering::Relaxed) + 1;
                                    let cur_mode = u8_to_mode(mode_atom.load(Ordering::Relaxed));
                                    cb(SubtitleEvent::FinalJa {
                                        seq_id,
                                        ja: res.text.clone(),
                                        asr_ms: res.elapsed_ms,
                                    });
                                    if cur_mode.needs_translation() {
                                        let cmd = TranslateCmd::Utterance {
                                            seq_id,
                                            ja: res.text,
                                            asr_ms: res.elapsed_ms,
                                        };
                                        if let Err(TrySendError::Full(_)) = tr_tx.try_send(cmd) {
                                            warn!("Sakura-7B 翻译队列已满，触发防滞后丢弃旧句 (seq={seq_id})");
                                        }
                                    }
                                }
                                Ok(_) => {}
                                Err(e) => warn!("ASR 识别失败: {e}"),
                            }
                        }
                    }
                };

                while let Ok(cmd) = audio_rx.recv() {
                    match cmd {
                        AudioCmd::Shutdown => break,
                        AudioCmd::Reset => {
                            pipeline.reset();
                            drm_det.reset();
                            let _ = asr_tr_tx.try_send(TranslateCmd::ClearKv);
                        }
                        AudioCmd::Flush => {
                            if let Some(ev) = pipeline.flush() {
                                handle_pipe_event(ev, &mut asr, &asr_tr_tx, &asr_cb, &asr_mode, &asr_seq);
                            }
                        }
                        AudioCmd::Pcm { bytes, media_active } => {
                            if let Some(sec) = drm_det.observe(&bytes, sample_rate, media_active) {
                                asr_cb(SubtitleEvent::DrmSilentWarning {
                                    silent_seconds: sec,
                                    message: "检测到当前应用可能禁止系统内录（连续全零静音），可点击通知栏「切麦克风」外放收音，或改用本地播放器/浏览器播放。".to_string(),
                                });
                            }
                            let events = pipeline.feed_pcm16(&bytes);
                            for ev in events {
                                handle_pipe_event(ev, &mut asr, &asr_tr_tx, &asr_cb, &asr_mode, &asr_seq);
                            }
                        }
                    }
                }
            })?;

        Ok(Self {
            audio_tx,
            translate_tx,
            mode_atomic,
            thermal_atomic,
            asr_thread: Some(asr_thread),
            tr_thread: Some(tr_thread),
        })
    }

    /// 生产环境一键初始化（启用 native-full 特性时加载真实 Silero VAD + SenseVoiceSmall + Sakura-7B）
    #[cfg(feature = "native-full")]
    pub fn start_native(cfg: EngineConfig, on_event: EventCallback) -> Result<Self> {
        use airsub_asr::sensevoice::SenseVoiceNativeEngine;
        use airsub_sakura::native::LlamaSakuraEngine;
        use airsub_vad::sherpa_vad::SherpaSileroVad;
        use airsub_vad::EnergyVadFallback;
        use std::path::Path;

        on_event(SubtitleEvent::EngineStatus {
            ready: false,
            stage: "loading_asr".to_string(),
            detail: "正在加载 Silero VAD 与 SenseVoiceSmall 日语识别模型...".to_string(),
        });

        let vad: Box<dyn VoiceActivityDetector> = if !cfg.silero_vad_model_path.is_empty()
            && Path::new(&cfg.silero_vad_model_path).is_file()
        {
            match SherpaSileroVad::new(
                &cfg.silero_vad_model_path,
                cfg.audio.vad_threshold,
                cfg.audio.sample_rate,
            ) {
                Ok(v) => Box::new(v),
                Err(e) => {
                    warn!("Silero VAD 加载失败 ({e})，回退至轻量能量 VAD");
                    Box::new(EnergyVadFallback::default())
                }
            }
        } else {
            Box::new(EnergyVadFallback::default())
        };

        let asr = Box::new(SenseVoiceNativeEngine::load(
            &cfg.sensevoice_model_path,
            &cfg.sensevoice_tokens_path,
            &cfg.asr_language,
            cfg.asr_threads,
        )?);

        on_event(SubtitleEvent::EngineStatus {
            ready: false,
            stage: "loading_sakura".to_string(),
            detail: "正在加载 Sakura-7B-Qwen2.5-v1.0 模型（mmap 映射中）...".to_string(),
        });
        let sakura = Box::new(LlamaSakuraEngine::load(cfg.sakura.clone())?);

        Self::start_with_backends(cfg, vad, asr, sakura, on_event)
    }

    pub fn feed_pcm16(&self, pcm_bytes: Vec<u8>, media_active: bool) {
        if pcm_bytes.is_empty() {
            return;
        }
        // 音频缓冲满时宁丢最旧帧绝不阻塞 AudioRecord 线程
        let _ = self.audio_tx.try_send(AudioCmd::Pcm {
            bytes: pcm_bytes,
            media_active,
        });
    }

    pub fn flush(&self) {
        let _ = self.audio_tx.try_send(AudioCmd::Flush);
    }

    pub fn reset(&self) {
        let _ = self.audio_tx.try_send(AudioCmd::Reset);
    }

    pub fn set_mode(&self, mode: SubtitleMode) {
        self.mode_atomic.store(mode_to_u8(mode), Ordering::Relaxed);
    }

    pub fn set_thermal_level(&self, level: ThermalLevel) {
        self.thermal_atomic.store(level as i32, Ordering::Relaxed);
        let _ = self.translate_tx.try_send(TranslateCmd::SetThermal(level));
    }

    pub fn on_trim_memory(&self, level: i32) {
        // Android TRIM_MEMORY_RUNNING_LOW (10) / BACKGROUND (40) 以上清理 KV Cache 释放内存
        if level >= 10 {
            let _ = self.translate_tx.try_send(TranslateCmd::ClearKv);
        }
    }

    pub fn shutdown(&mut self) {
        let _ = self.audio_tx.send(AudioCmd::Shutdown);
        if let Some(h) = self.asr_thread.take() {
            let _ = h.join();
        }
        let _ = self.translate_tx.send(TranslateCmd::Shutdown);
        if let Some(h) = self.tr_thread.take() {
            let _ = h.join();
        }
    }
}

impl Drop for OfflineSubtitleEngine {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// 仅供单测与基准使用的轻量收集器辅助函数
pub fn collect_events_channel() -> (EventCallback, Receiver<SubtitleEvent>) {
    let (tx, rx) = crossbeam_channel::unbounded();
    let cb: EventCallback = Arc::new(move |ev| {
        let _ = tx.send(ev);
    });
    (cb, rx)
}

#[cfg(test)]
mod tests {
    use super::*;
    use airsub_asr::MockAsrEngine;
    use airsub_dsp::{VAD_FRAME_BYTES, VAD_FRAME_SAMPLES};
    use airsub_sakura::MockSakuraTranslator;
    use airsub_vad::EnergyVadFallback;
    use std::time::Duration;

    #[test]
    fn end_to_end_mock_pipeline_emits_stream_and_final_zh() {
        let (cb, rx) = collect_events_channel();
        let cfg = EngineConfig::default();
        let mut engine = OfflineSubtitleEngine::start_with_backends(
            cfg,
            Box::new(EnergyVadFallback::new(0.02)),
            Box::new(MockAsrEngine::new(["ちょっと待って、それ本当なの？"])),
            Box::new(MockSakuraTranslator::new("【译】")),
            cb,
        )
        .unwrap();

        // 喂入 800ms 有声正弦波 + 400ms 静音触发自然断句
        let mut speech = Vec::with_capacity(26 * VAD_FRAME_BYTES);
        for i in 0..(26 * VAD_FRAME_SAMPLES) {
            let s = ((i as f32 * 0.15).sin() * 14000.0) as i16;
            speech.extend_from_slice(&s.to_le_bytes());
        }
        let silence = vec![0u8; 15 * VAD_FRAME_BYTES];
        engine.feed_pcm16(speech, true);
        engine.feed_pcm16(silence, true);

        let mut got_stream = false;
        let mut got_final_zh = false;
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        while std::time::Instant::now() < deadline {
            if let Ok(ev) = rx.recv_timeout(Duration::from_millis(100)) {
                match ev {
                    SubtitleEvent::StreamZh { zh, .. } if zh.contains("【译】") => {
                        got_stream = true;
                    }
                    SubtitleEvent::FinalZh { ja, zh, .. } => {
                        assert_eq!(ja, "ちょっと待って、それ本当なの？");
                        assert_eq!(zh, "【译】ちょっと待って、それ本当なの？");
                        got_final_zh = true;
                        break;
                    }
                    _ => {}
                }
            }
        }
        engine.shutdown();
        assert!(got_stream, "应触发逐 Token 流式输出");
        assert!(got_final_zh, "应触发最终中文定稿");
    }
}
