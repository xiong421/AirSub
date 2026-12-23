pub mod prompt;

use std::collections::VecDeque;

use anyhow::Result;
pub use prompt::{build_sakura_chatml_prompt, clean_translation, SAKURA_SYSTEM_PROMPT};

#[derive(Debug, Clone)]
pub struct SakuraTranslation {
    pub zh: String,
    pub elapsed_ms: u32,
    pub ttft_ms: u32,
    pub generated_tokens: u32,
    pub prompt_tokens: u32,
    pub reused_tokens: u32,
    pub tokens_per_sec: f32,
}

/// Sakura-7B-Qwen2.5-v1.0 端侧翻译抽象接口（支持逐 Token 流式追加与温控动态调核）
pub trait SakuraTranslator: Send {
    fn translate_streaming(
        &mut self,
        ja_text: &str,
        history: &VecDeque<(String, String)>,
        max_turns: usize,
        on_delta: &mut dyn FnMut(&str, u32),
    ) -> Result<SakuraTranslation>;

    fn set_threads(&mut self, n_threads: i32);
    fn clear_kv_cache(&mut self);
    fn backend_info(&self) -> String {
        "CPU".to_string()
    }

    fn warmup(&mut self) -> Result<()> {
        let empty = VecDeque::new();
        let mut noop = |_: &str, _: u32| {};
        let _ = self.translate_streaming("はい。", &empty, 0, &mut noop)?;
        Ok(())
    }
}

/// 单元测试用确定性模拟翻译器
pub struct MockSakuraTranslator {
    pub prefix: String,
    pub threads: i32,
    pub kv_clears: usize,
}

impl MockSakuraTranslator {
    pub fn new(prefix: impl Into<String>) -> Self {
        Self {
            prefix: prefix.into(),
            threads: 6,
            kv_clears: 0,
        }
    }
}

impl SakuraTranslator for MockSakuraTranslator {
    fn translate_streaming(
        &mut self,
        ja_text: &str,
        _history: &VecDeque<(String, String)>,
        _max_turns: usize,
        on_delta: &mut dyn FnMut(&str, u32),
    ) -> Result<SakuraTranslation> {
        let zh = format!("{}{}", self.prefix, ja_text);
        on_delta(&zh, 12);
        Ok(SakuraTranslation {
            zh,
            elapsed_ms: 25,
            ttft_ms: 12,
            generated_tokens: 12,
            prompt_tokens: 60,
            reused_tokens: 45,
            tokens_per_sec: 48.0,
        })
    }

    fn set_threads(&mut self, n_threads: i32) {
        self.threads = n_threads;
    }

    fn clear_kv_cache(&mut self) {
        self.kv_clears += 1;
    }
}

#[cfg(feature = "native-llama")]
pub mod native {
    use super::*;
    use airsub_protocol::SakuraConfig;
    use anyhow::bail;
    use std::ffi::{c_char, c_void, CStr, CString};
    use std::time::Instant;

    #[repr(C)]
    struct AirsubSakuraParams {
        model_path: *const c_char,
        n_ctx: i32,
        n_threads: i32,
        n_gpu_layers: i32,
        enable_kv_q8: i32,
        enable_flash_attn: i32,
    }

    #[repr(C)]
    #[derive(Default)]
    struct AirsubSakuraStats {
        prompt_tokens: i32,
        reused_tokens: i32,
        generated_tokens: i32,
        prefill_ms: i32,
        decode_ms: i32,
        ttft_ms: i32,
    }

    type AirsubTokenCallback =
        extern "C" fn(piece_utf8: *const c_char, piece_len: i32, user_data: *mut c_void) -> i32;

    extern "C" {
        fn airsub_sakura_create(
            params: *const AirsubSakuraParams,
            err_buf: *mut c_char,
            err_buf_len: i32,
        ) -> *mut c_void;
        fn airsub_sakura_destroy(handle: *mut c_void);
        fn airsub_sakura_set_threads(handle: *mut c_void, n_threads: i32);
        fn airsub_sakura_clear_kv(handle: *mut c_void);
        fn airsub_sakura_backend_info(handle: *const c_void) -> *const c_char;
        fn airsub_sakura_generate(
            handle: *mut c_void,
            prompt_utf8: *const c_char,
            max_tokens: i32,
            temperature: f32,
            on_token: Option<AirsubTokenCallback>,
            user_data: *mut c_void,
            out_stats: *mut AirsubSakuraStats,
            err_buf: *mut c_char,
            err_buf_len: i32,
        ) -> i32;
    }

    struct CallbackCtx<'a> {
        raw_acc: String,
        last_emitted: String,
        enable_stream: bool,
        start_time: Instant,
        on_delta: &'a mut dyn FnMut(&str, u32),
    }

    extern "C" fn token_trampoline(
        piece_utf8: *const c_char,
        piece_len: i32,
        user_data: *mut c_void,
    ) -> i32 {
        if piece_utf8.is_null() || piece_len <= 0 || user_data.is_null() {
            return 0;
        }
        let ctx = unsafe { &mut *(user_data as *mut CallbackCtx<'_>) };
        let slice = unsafe { std::slice::from_raw_parts(piece_utf8 as *const u8, piece_len as usize) };
        let piece = String::from_utf8_lossy(slice);
        ctx.raw_acc.push_str(&piece);

        // 一旦模型换行，说明首行字幕已结束，直接提前终止生成省掉冗余解释与电耗
        if ctx.raw_acc.trim_start().contains('\n') {
            return 1;
        }

        if ctx.enable_stream {
            let cleaned = clean_translation(&ctx.raw_acc);
            if !cleaned.is_empty() && cleaned != ctx.last_emitted {
                ctx.last_emitted = cleaned.clone();
                let elapsed = ctx.start_time.elapsed().as_millis() as u32;
                (ctx.on_delta)(&cleaned, elapsed);
            }
        }
        0
    }

    /// 基于 llama.cpp C-API 的端侧 Sakura-7B-Qwen2.5-v1.0 推理引擎
    /// 支持 IQ4_XS 及更低量化（IQ3_M / IQ3_XS / Q3_K_M / Q4_0）、LCP KV 前缀复用、Q8_0 KV 与 Flash Attention。
    pub struct LlamaSakuraEngine {
        handle: *mut c_void,
        cfg: SakuraConfig,
    }

    unsafe impl Send for LlamaSakuraEngine {}

    impl LlamaSakuraEngine {
        pub fn load(cfg: SakuraConfig) -> Result<Self> {
            let c_model = CString::new(cfg.model_path.as_str())?;
            let params = AirsubSakuraParams {
                model_path: c_model.as_ptr(),
                n_ctx: cfg.n_ctx.clamp(512, 4096) as i32,
                n_threads: cfg.n_threads.clamp(1, 8),
                n_gpu_layers: cfg.n_gpu_layers.max(0),
                enable_kv_q8: if cfg.enable_kv_q8 { 1 } else { 0 },
                enable_flash_attn: if cfg.enable_flash_attn { 1 } else { 0 },
            };
            let mut err_buf = [0u8; 512];
            let handle = unsafe {
                airsub_sakura_create(&params, err_buf.as_mut_ptr() as *mut c_char, err_buf.len() as i32)
            };
            if handle.is_null() {
                let msg = unsafe { CStr::from_ptr(err_buf.as_ptr() as *const c_char) }
                    .to_string_lossy()
                    .to_string();
                bail!("Sakura-7B 模型加载失败: {}", msg);
            }
            Ok(Self { handle, cfg })
        }
    }

    impl Drop for LlamaSakuraEngine {
        fn drop(&mut self) {
            if !self.handle.is_null() {
                unsafe { airsub_sakura_destroy(self.handle) };
                self.handle = std::ptr::null_mut();
            }
        }
    }

    impl SakuraTranslator for LlamaSakuraEngine {
        fn translate_streaming(
            &mut self,
            ja_text: &str,
            history: &VecDeque<(String, String)>,
            max_turns: usize,
            on_delta: &mut dyn FnMut(&str, u32),
        ) -> Result<SakuraTranslation> {
            let prompt = build_sakura_chatml_prompt(ja_text, history, max_turns);
            let c_prompt = CString::new(prompt)?;
            let t0 = Instant::now();

            let mut cb_ctx = CallbackCtx {
                raw_acc: String::with_capacity(256),
                last_emitted: String::new(),
                enable_stream: self.cfg.enable_stream_tokens,
                start_time: t0,
                on_delta,
            };
            let mut stats = AirsubSakuraStats::default();
            let mut err_buf = [0u8; 512];

            let rc = unsafe {
                airsub_sakura_generate(
                    self.handle,
                    c_prompt.as_ptr(),
                    self.cfg.max_tokens.clamp(16, 256) as i32,
                    self.cfg.temperature,
                    Some(token_trampoline),
                    &mut cb_ctx as *mut CallbackCtx<'_> as *mut c_void,
                    &mut stats,
                    err_buf.as_mut_ptr() as *mut c_char,
                    err_buf.len() as i32,
                )
            };

            if rc != 0 {
                let msg = unsafe { CStr::from_ptr(err_buf.as_ptr() as *const c_char) }
                    .to_string_lossy()
                    .to_string();
                bail!("Sakura-7B 推理失败 (rc={}): {}", rc, msg);
            }

            let zh = clean_translation(&cb_ctx.raw_acc);
            let elapsed_ms = t0.elapsed().as_millis() as u32;
            let gen_tokens = stats.generated_tokens.max(0) as u32;
            let decode_s = (stats.decode_ms.max(1) as f32) / 1000.0;
            let tps = if gen_tokens > 0 {
                gen_tokens as f32 / decode_s
            } else {
                0.0
            };

            Ok(SakuraTranslation {
                zh,
                elapsed_ms,
                ttft_ms: stats.ttft_ms.max(0) as u32,
                generated_tokens: gen_tokens,
                prompt_tokens: stats.prompt_tokens.max(0) as u32,
                reused_tokens: stats.reused_tokens.max(0) as u32,
                tokens_per_sec: tps,
            })
        }

        fn set_threads(&mut self, n_threads: i32) {
            unsafe { airsub_sakura_set_threads(self.handle, n_threads.clamp(1, 8)) };
        }

        fn clear_kv_cache(&mut self) {
            unsafe { airsub_sakura_clear_kv(self.handle) };
        }

        fn backend_info(&self) -> String {
            let ptr = unsafe { airsub_sakura_backend_info(self.handle) };
            if ptr.is_null() {
                return "unknown".to_string();
            }
            unsafe { CStr::from_ptr(ptr) }.to_string_lossy().to_string()
        }
    }
}
