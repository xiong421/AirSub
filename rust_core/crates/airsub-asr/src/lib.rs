pub mod hallucination;

use anyhow::Result;
pub use hallucination::clean_and_filter_ja;

#[derive(Debug, Clone)]
pub struct AsrResult {
    pub text: String,
    pub raw_text: String,
    pub elapsed_ms: u32,
}

/// 端侧语音识别抽象接口
pub trait AsrEngine: Send {
    fn transcribe(&mut self, audio_f32: &[f32], sample_rate: u32) -> Result<AsrResult>;
    fn warmup(&mut self) -> Result<()> {
        let silence = vec![0.0f32; 8000];
        let _ = self.transcribe(&silence, 16_000)?;
        Ok(())
    }
}

/// 测试用确定性 ASR 模拟器
pub struct MockAsrEngine {
    responses: std::collections::VecDeque<String>,
}

impl MockAsrEngine {
    pub fn new(lines: impl IntoIterator<Item = impl Into<String>>) -> Self {
        Self {
            responses: lines.into_iter().map(Into::into).collect(),
        }
    }
}

impl AsrEngine for MockAsrEngine {
    fn transcribe(&mut self, _audio_f32: &[f32], _sample_rate: u32) -> Result<AsrResult> {
        let raw = self.responses.pop_front().unwrap_or_default();
        let cleaned = clean_and_filter_ja(&raw);
        Ok(AsrResult {
            text: cleaned,
            raw_text: raw,
            elapsed_ms: 5,
        })
    }

    fn warmup(&mut self) -> Result<()> {
        Ok(())
    }
}

#[cfg(feature = "native-sherpa")]
pub mod sensevoice {
    use super::*;
    use anyhow::bail;
    use std::ffi::{c_char, c_void, CStr, CString};
    use std::time::Instant;

    extern "C" {
        fn airsub_sensevoice_create(
            model_path: *const c_char,
            tokens_path: *const c_char,
            language: *const c_char,
            num_threads: i32,
            use_itn: i32,
        ) -> *const c_void;
        fn airsub_sensevoice_transcribe(
            rec: *const c_void,
            samples: *const f32,
            n_samples: i32,
            sample_rate: i32,
        ) -> *mut c_char;
        fn airsub_sensevoice_free_str(s: *mut c_char);
        fn airsub_sensevoice_destroy(rec: *const c_void);
    }

    /// SenseVoiceSmall int8 ONNX 极速端侧 ASR 引擎（CPU 零显存，一加 13 单句 ~35-70ms）
    pub struct SenseVoiceNativeEngine {
        handle: *const c_void,
    }

    unsafe impl Send for SenseVoiceNativeEngine {}

    impl SenseVoiceNativeEngine {
        pub fn load(
            model_path: &str,
            tokens_path: &str,
            language: &str,
            num_threads: i32,
        ) -> Result<Self> {
            let c_model = CString::new(model_path)?;
            let c_tokens = CString::new(tokens_path)?;
            let c_lang = CString::new(language)?;
            let handle = unsafe {
                airsub_sensevoice_create(
                    c_model.as_ptr(),
                    c_tokens.as_ptr(),
                    c_lang.as_ptr(),
                    num_threads.clamp(1, 6),
                    1,
                )
            };
            if handle.is_null() {
                bail!(
                    "SenseVoiceSmall 初始化失败，请检查模型路径: model={}, tokens={}",
                    model_path,
                    tokens_path
                );
            }
            Ok(Self { handle })
        }
    }

    impl Drop for SenseVoiceNativeEngine {
        fn drop(&mut self) {
            if !self.handle.is_null() {
                unsafe { airsub_sensevoice_destroy(self.handle) };
                self.handle = std::ptr::null();
            }
        }
    }

    impl AsrEngine for SenseVoiceNativeEngine {
        fn transcribe(&mut self, audio_f32: &[f32], sample_rate: u32) -> Result<AsrResult> {
            let t0 = Instant::now();
            let raw_ptr = unsafe {
                airsub_sensevoice_transcribe(
                    self.handle,
                    audio_f32.as_ptr(),
                    audio_f32.len() as i32,
                    sample_rate as i32,
                )
            };
            let raw_text = if raw_ptr.is_null() {
                String::new()
            } else {
                let s = unsafe { CStr::from_ptr(raw_ptr) }
                    .to_string_lossy()
                    .trim()
                    .to_string();
                unsafe { airsub_sensevoice_free_str(raw_ptr) };
                s
            };
            let text = clean_and_filter_ja(&raw_text);
            let elapsed_ms = t0.elapsed().as_millis() as u32;
            Ok(AsrResult {
                text,
                raw_text,
                elapsed_ms,
            })
        }
    }
}
