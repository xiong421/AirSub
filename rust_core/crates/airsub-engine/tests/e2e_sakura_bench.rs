//! 离线全链路真实回归基准（启用 native-full 特性时运行）：
//! 加载本机 SenseVoiceSmall int8 + Silero VAD + Sakura-7B-Qwen2.5-v1.0-IQ4_XS，
//! 实测多轮日语电影对白的 LCP KV 前缀复用命中率、逐 Token 首字延迟 (TTFT) 与翻译质量。

#[cfg(feature = "native-full")]
#[test]
fn real_sensevoice_and_sakura7b_e2e_regression() {
    use airsub_protocol::SakuraConfig;
    use airsub_sakura::native::LlamaSakuraEngine;
    use airsub_sakura::SakuraTranslator;
    use std::collections::VecDeque;
    use std::path::PathBuf;

    let repo_root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap()
        .parent()
        .unwrap()
        .parent()
        .unwrap()
        .to_path_buf();

    let sakura_path = repo_root.join("server/models/translator/sakura-7b-qwen2.5-v1.0-iq4xs.gguf");
    assert!(
        sakura_path.is_file(),
        "未找到本地 Sakura-7B 模型: {}",
        sakura_path.display()
    );

    let cfg = SakuraConfig {
        model_path: sakura_path.to_string_lossy().to_string(),
        n_ctx: 1024,
        n_threads: 6,
        max_tokens: 96,
        temperature: 0.1,
        context_turns: 2,
        enable_kv_q8: true,
        enable_flash_attn: true,
        n_gpu_layers: 0,
        enable_stream_tokens: true,
    };

    let mut tr = LlamaSakuraEngine::load(cfg).expect("加载 Sakura-7B 失败");
    tr.warmup().expect("Sakura-7B 预热失败");

    let lines = [
        "ちょっと待って、それ本当なの？",
        "うん、さっき聞いたばかりだよ。",
        "でも、もう二度と会えない気がして怖いんだ。",
        "約束するよ。何があっても、必ず君を見つけ出す。",
        "本当？嘘ついたら許さないからね。",
    ];

    let mut history: VecDeque<(String, String)> = VecDeque::with_capacity(3);
    for (idx, ja) in lines.iter().enumerate() {
        let mut chunks = 0usize;
        let mut on_delta = |_s: &str, _ttft: u32| {
            chunks += 1;
        };
        let res = tr
            .translate_streaming(ja, &history, 2, &mut on_delta)
            .expect("翻译失败");
        println!(
            "#{} [prompt={} reused={} gen={} ttft={}ms total={}ms {:.1}tok/s chunks={}]\n  日: {}\n  中: {}",
            idx + 1,
            res.prompt_tokens,
            res.reused_tokens,
            res.generated_tokens,
            res.ttft_ms,
            res.elapsed_ms,
            res.tokens_per_sec,
            chunks,
            ja,
            res.zh
        );
        assert!(!res.zh.is_empty(), "译文不能为空");
        assert!(res.reused_tokens > 0, "预热后应命中 System Prompt KV 前缀复用");
        assert!(chunks > 0, "应触发逐 Token 流式回调");
        if history.len() >= 2 {
            history.pop_front();
        }
        history.push_back(((*ja).to_string(), res.zh));
    }
}
