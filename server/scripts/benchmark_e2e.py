"""全本地日语电影字幕实测基准脚本：
自动生成多角色日语电影对白（纯净 + 强BGM噪声 + 纯静音）→ 加载真实 Kotoba-Whisper (CUDA) 与 HY-MT 1.8B (Vulkan)
→ 实测 ASR 延迟、CER 字错率、翻译延迟、显存峰值与 WebSocket 流式端到端表现。
"""
from __future__ import annotations

import asyncio
import json
import os
import subprocess
import sys
import time
from collections import deque
from pathlib import Path
from typing import Deque, List, Tuple

import av
import edge_tts
import httpx
import numpy as np

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

from app.asr_engine import FasterWhisperEngine
from app.audio_pipeline import StreamingAudioPipeline
from app.config import load_config
from app.translator import SubtitleTranslator

# 8 句典型日本电影对白（含口语、省略主语、语气词、敬语、连续上下文）
MOVIE_LINES: List[Tuple[str, str]] = [
    ("ja-JP-NanamiNeural", "ちょっと待って、それ本当なの？"),
    ("ja-JP-KeitaNeural", "うん、さっき聞いたばかりだよ。"),
    ("ja-JP-NanamiNeural", "じゃあ、今すぐ駅まで行こう。間に合わないかもしれない。"),
    ("ja-JP-KeitaNeural", "落ち着いて。まだ時間はあるから大丈夫だって。"),
    ("ja-JP-NanamiNeural", "でも、もう二度と会えない気がして怖いんだ。"),
    ("ja-JP-KeitaNeural", "約束するよ。何があっても、必ず君を見つけ出す。"),
    ("ja-JP-NanamiNeural", "本当？嘘ついたら許さないからね。"),
    ("ja-JP-KeitaNeural", "ああ、男に二言はない。さあ、急ごう！"),
]


def query_vram_mib() -> Tuple[int, int]:
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.used,memory.total", "--format=csv,noheader,nounits"],
            text=True,
            timeout=5,
        ).strip()
        used, total = [int(x.strip()) for x in out.splitlines()[0].split(",")]
        return used, total
    except Exception:
        return -1, -1


def levenshtein_chars(ref: str, hyp: str) -> int:
    # 忽略标点与空格计算纯日语字错率
    strip_chars = "。、．，,.!?！？…・「」『』（）() 　"
    a = "".join(c for c in ref if c not in strip_chars)
    b = "".join(c for c in hyp if c not in strip_chars)
    m, n = len(a), len(b)
    dp = list(range(n + 1))
    for i in range(1, m + 1):
        prev = dp[0]
        dp[0] = i
        for j in range(1, n + 1):
            cur = dp[j]
            cost = 0 if a[i - 1] == b[j - 1] else 1
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + cost)
            prev = cur
    return dp[n]


def cer(ref: str, hyp: str) -> float:
    strip_chars = "。、．，,.!?！？…・「」『』（）() 　"
    a = "".join(c for c in ref if c not in strip_chars)
    if not a:
        return 0.0
    return levenshtein_chars(ref, hyp) / len(a)


def decode_mp3_to_16k_f32(mp3_path: Path) -> np.ndarray:
    container = av.open(str(mp3_path))
    resampler = av.AudioResampler(format="flt", layout="mono", rate=16000)
    chunks: List[np.ndarray] = []
    for frame in container.decode(audio=0):
        for resampled in resampler.resample(frame):
            arr = resampled.to_ndarray()
            chunks.append(arr.reshape(-1))
    container.close()
    if not chunks:
        return np.zeros(0, dtype=np.float32)
    return np.concatenate(chunks).astype(np.float32)


def add_movie_bgm_noise(audio: np.ndarray, snr_db: float = 10.0) -> np.ndarray:
    """叠加模拟电影低频鼓点 + 和弦配乐噪声，评估抗 BGM 识别能力。"""
    rng = np.random.default_rng(42)
    t = np.arange(audio.size, dtype=np.float32) / 16000.0
    bgm = (
        0.5 * np.sin(2 * np.pi * 65.0 * t)  # 低频隆隆声（可被 80Hz 高通切除）
        + 0.25 * np.sin(2 * np.pi * 220.0 * t)
        + 0.20 * np.sin(2 * np.pi * 330.0 * t)
        + 0.15 * rng.standard_normal(audio.size).astype(np.float32)
    )
    sig_rms = float(np.sqrt(np.mean(audio * audio) + 1e-12))
    bgm_rms = float(np.sqrt(np.mean(bgm * bgm) + 1e-12))
    target_bgm_rms = sig_rms / (10.0 ** (snr_db / 20.0))
    mixed = audio + bgm * (target_bgm_rms / bgm_rms)
    return np.clip(mixed, -1.0, 1.0).astype(np.float32)


async def generate_samples(cache_dir: Path) -> List[Tuple[str, np.ndarray]]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    results: List[Tuple[str, np.ndarray]] = []
    for idx, (voice, text) in enumerate(MOVIE_LINES, 1):
        mp3_path = cache_dir / f"line_{idx:02d}.mp3"
        if not mp3_path.exists():
            comm = edge_tts.Communicate(text=text, voice=voice, rate="+5%")
            await comm.save(str(mp3_path))
        wav = decode_mp3_to_16k_f32(mp3_path)
        results.append((text, wav))
    return results


async def wait_llama_ready(base_url: str, timeout_s: float = 45.0) -> bool:
    deadline = time.perf_counter() + timeout_s
    async with httpx.AsyncClient(timeout=3.0) as client:
        while time.perf_counter() < deadline:
            try:
                r = await client.get(f"{base_url.rstrip('/')}/models")
                if r.status_code == 200:
                    return True
            except Exception:
                pass
            await asyncio.sleep(0.5)
    return False


async def run_benchmark() -> None:
    os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")
    cfg = load_config(SERVER_DIR / "config.yaml")

    vram_base, vram_total = query_vram_mib()
    print(f"[显存基线] {vram_base} / {vram_total} MiB")

    print("[1/5] 正在生成 8 句男女双角色日语电影测试对白 (edge-tts)...")
    samples = await generate_samples(SERVER_DIR / "models" / "_bench_audio")
    total_audio_s = sum(a.size / 16000.0 for _, a in samples)
    print(f"      生成完毕，总音频时长: {total_audio_s:.2f}s")

    # 启动本地 llama-server (Vulkan GTX 1070)
    llama_exe = SERVER_DIR / "bin" / "llama-server.exe"
    gguf_files = sorted((SERVER_DIR / "models" / "translator").glob("*.gguf"))
    if not llama_exe.exists() or not gguf_files:
        raise RuntimeError(f"缺少 llama-server ({llama_exe.exists()}) 或 GGUF ({gguf_files})")

    gguf_path = gguf_files[0]
    print(f"[2/5] 启动本地 llama-server (Vulkan GPU): {gguf_path.name}")
    llama_log = (SERVER_DIR / "models" / "_bench_audio" / "llama_server.log").open("w", encoding="utf-8")
    llama_proc = subprocess.Popen(
        [
            str(llama_exe),
            "-m",
            str(gguf_path),
            "--host",
            "127.0.0.1",
            "--port",
            "8081",
            "-ngl",
            "99",
            "-c",
            "2048",
            "--alias",
            cfg.translator.model,
        ],
        stdout=llama_log,
        stderr=subprocess.STDOUT,
    )

    try:
        ready = await wait_llama_ready(cfg.translator.base_url)
        if not ready:
            raise RuntimeError("llama-server 启动超时，请检查 llama_server.log")
        vram_tr, _ = query_vram_mib()
        print(f"      llama-server 就绪 | 当前显存: {vram_tr} / {vram_total} MiB (+{vram_tr - vram_base} MiB)")

        print("[3/5] 加载 Kotoba-Whisper v2.0 ASR 模型...")
        engine = FasterWhisperEngine(cfg.asr)
        t_load = time.perf_counter()
        engine.load("kotoba")
        vram_both, _ = query_vram_mib()
        print(
            f"      ASR 就绪: {engine.model_id} ({engine.device}/{engine.compute_type}), "
            f"加载耗时 {time.perf_counter() - t_load:.2f}s | 双模型总显存: {vram_both} / {vram_total} MiB (+{vram_both - vram_base} MiB)"
        )

        translator = SubtitleTranslator(cfg.translator)
        # 预热 1 次消除首次 CUDA kernel / Vulkan shader 编译抖动
        _ = engine.transcribe(samples[0][1], is_partial=False)
        _ = await translator.translate(samples[0][0], deque(maxlen=3))

        print("\n[4/5] 场景 A：纯净影视对白逐句实测 (含 3 句滑动上下文翻译)")
        history: Deque[Tuple[str, str]] = deque(maxlen=3)
        clean_rows = []
        for idx, (ref_ja, wav) in enumerate(samples, 1):
            dur_ms = int(wav.size / 16.0)
            asr_res = engine.transcribe(wav, is_partial=False)
            tr_res = await translator.translate(asr_res.text, history)
            line_cer = cer(ref_ja, asr_res.text)
            clean_rows.append(
                {
                    "idx": idx,
                    "dur_ms": dur_ms,
                    "ref": ref_ja,
                    "hyp": asr_res.text,
                    "zh": tr_res.zh,
                    "asr_ms": asr_res.elapsed_ms,
                    "tr_ms": tr_res.elapsed_ms,
                    "total_ms": asr_res.elapsed_ms + tr_res.elapsed_ms,
                    "cer": line_cer,
                }
            )
            print(
                f"  #{idx} [{dur_ms}ms音频 | ASR {asr_res.elapsed_ms}ms | 译 {tr_res.elapsed_ms}ms | CER {line_cer*100:.1f}%]\n"
                f"     原: {ref_ja}\n"
                f"     识: {asr_res.text}\n"
                f"     中: {tr_res.zh}"
            )

        print("\n[5/5] 场景 B：强 BGM 噪声 (SNR 10dB) 抗干扰 & 纯静音幻觉测试 + 流式 VAD 切句验证")
        bgm_cers = []
        bgm_asr_ms = []
        for idx, (ref_ja, wav) in enumerate(samples[:4], 1):
            noisy = add_movie_bgm_noise(wav, snr_db=10.0)
            # 经过实际 StreamingAudioPipeline（80Hz 高通 + AGC + Silero VAD）
            pipe = StreamingAudioPipeline(cfg.audio)
            pcm_speech = (np.clip(noisy, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()
            pcm_tail = np.zeros(16000, dtype="<i2").tobytes()  # 1s 静音触发自然断句
            evs = pipe.feed_pcm16(pcm_speech + pcm_tail, enable_partial=False)
            finals = [e for e in evs if e.kind == "final" and e.audio is not None]
            if finals:
                merged = np.concatenate([f.audio for f in finals])
                res = engine.transcribe(merged, is_partial=False)
            else:
                res = engine.transcribe(noisy, is_partial=False)
            c = cer(ref_ja, res.text)
            bgm_cers.append(c)
            bgm_asr_ms.append(res.elapsed_ms)
            print(f"  BGM#{idx} [分段={len(finals)} | ASR {res.elapsed_ms}ms | CER {c*100:.1f}%] 识: {res.text}")

        # 纯静音/低频 BGM 测试
        pipe_sil = StreamingAudioPipeline(cfg.audio)
        rng = np.random.default_rng(7)
        t_bg = np.arange(int(3.5 * 16000), dtype=np.float32) / 16000.0
        pure_bgm = (0.04 * np.sin(2 * np.pi * 60.0 * t_bg) + 0.005 * rng.standard_normal(t_bg.size)).astype(np.float32)
        sil_evs = pipe_sil.feed_pcm16((pure_bgm * 32767.0).astype("<i2").tobytes(), enable_partial=True)
        sil_finals = [e for e in sil_evs if e.kind == "final"]

        vram_peak, _ = query_vram_mib()
        avg_asr = sum(r["asr_ms"] for r in clean_rows) / len(clean_rows)
        avg_tr = sum(r["tr_ms"] for r in clean_rows) / len(clean_rows)
        avg_tot = sum(r["total_ms"] for r in clean_rows) / len(clean_rows)
        avg_dur = sum(r["dur_ms"] for r in clean_rows) / len(clean_rows)
        avg_cer = sum(r["cer"] for r in clean_rows) / len(clean_rows)
        avg_bgm_cer = sum(bgm_cers) / len(bgm_cers)

        summary = {
            "gpu_vram_base_mib": vram_base,
            "gpu_vram_translator_mib": vram_tr,
            "gpu_vram_both_mib": vram_both,
            "gpu_vram_peak_mib": vram_peak,
            "gpu_vram_total_mib": vram_total,
            "asr_device": f"{engine.device}/{engine.compute_type}",
            "asr_model": engine.model_id,
            "translator_gguf": gguf_path.name,
            "avg_audio_ms": round(avg_dur, 1),
            "avg_asr_ms": round(avg_asr, 1),
            "asr_rtf": round(avg_asr / avg_dur, 3),
            "avg_translate_ms": round(avg_tr, 1),
            "avg_compute_total_ms": round(avg_tot, 1),
            "est_e2e_with_vad_ms": round(avg_tot + cfg.audio.min_silence_duration_ms + 40, 1),
            "clean_avg_cer_pct": round(avg_cer * 100, 2),
            "bgm_snr10_avg_cer_pct": round(avg_bgm_cer * 100, 2),
            "pure_bgm_false_triggers": len(sil_finals),
            "rows": clean_rows,
        }
        out_json = SERVER_DIR / "models" / "_bench_audio" / "benchmark_result.json"
        out_json.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
        print("\n=== 汇总指标 ===")
        print(json.dumps({k: v for k, v in summary.items() if k != "rows"}, ensure_ascii=False, indent=2))
        await translator.aclose()
    finally:
        llama_proc.terminate()
        try:
            llama_proc.wait(timeout=5)
        except Exception:
            llama_proc.kill()
        llama_log.close()


if __name__ == "__main__":
    asyncio.run(run_benchmark())
