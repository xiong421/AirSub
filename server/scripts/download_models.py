"""AirSub 一键模型下载器（默认走 hf-mirror 国内镜像，支持断点续传）：
- 默认 ASR: SenseVoiceSmall int8 ONNX (仅 239MB，CPU 极速 0 显存，免 CUDA 环境！)
- 默认翻译: Sakura-7B-IQ4_XS (4.1GB，8GB+ 显卡推荐) 或 HY-MT1.5-1.8B-Q8 (1.9GB，低配/无独显推荐)
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path


WHISPER_MODELS = {
    "kotoba": "kotoba-tech/kotoba-whisper-v2.0-faster",
    "kotoba22": "RoachLin/kotoba-whisper-v2.2-faster",
    "turbo": "Systran/faster-whisper-large-v3-turbo",
}

SENSEVOICE_REPO = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"

TRANSLATOR_GGUF = {
    "sakura-7b": (
        "SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF",
        "sakura-7b-qwen2.5-v1.0-iq4xs.gguf",
    ),
    "hymt-1.8b": (
        "tencent/HY-MT1.5-1.8B-GGUF",
        "HY-MT1.5-1.8B-Q8_0.gguf",
    ),
    "hymt-1.8b-q4": (
        "tencent/HY-MT1.5-1.8B-GGUF",
        "HY-MT1.5-1.8B-Q4_K_M.gguf",
    ),
    "sakura-1.5b": (
        "SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF",
        "sakura-1.5b-qwen2.5-v1.0-fp16.gguf",
    ),
}


def main() -> None:
    parser = argparse.ArgumentParser(description="Download AirSub ASR & JA->ZH GGUF models")
    parser.add_argument(
        "--asr",
        choices=["sensevoice"] + list(WHISPER_MODELS.keys()) + ["none"],
        default="sensevoice",
    )
    parser.add_argument(
        "--translator",
        choices=list(TRANSLATOR_GGUF.keys()) + ["none"],
        default="sakura-7b",
    )
    parser.add_argument(
        "--mirror",
        default=os.environ.get("HF_ENDPOINT", "https://hf-mirror.com"),
        help="HuggingFace endpoint / mirror URL",
    )
    args = parser.parse_args()

    os.environ["HF_ENDPOINT"] = args.mirror
    from huggingface_hub import hf_hub_download, snapshot_download

    root = Path(__file__).resolve().parent.parent / "models"
    asr_dir = root / "asr"
    tr_dir = root / "translator"
    asr_dir.mkdir(parents=True, exist_ok=True)
    tr_dir.mkdir(parents=True, exist_ok=True)

    if args.asr == "sensevoice":
        sv_dir = asr_dir / "sensevoice-int8"
        sv_dir.mkdir(parents=True, exist_ok=True)
        print(f"[1/2] 正在下载 SenseVoiceSmall int8 ONNX (~239MB) -> {sv_dir}")
        for fname in ("model.int8.onnx", "tokens.txt"):
            hf_hub_download(repo_id=SENSEVOICE_REPO, filename=fname, local_dir=str(sv_dir))
        print("      SenseVoiceSmall 下载完成！")
    elif args.asr in WHISPER_MODELS:
        asr_repo = WHISPER_MODELS[args.asr]
        print(f"[1/2] 正在下载 Faster-Whisper 模型: {asr_repo} -> {asr_dir}")
        snapshot_download(
            repo_id=asr_repo,
            local_dir=str(asr_dir / asr_repo.replace("/", "__")),
        )
        print(f"      ASR 模型下载完成: {asr_repo}")

    if args.translator != "none":
        repo_id, filename = TRANSLATOR_GGUF[args.translator]
        print(f"[2/2] 正在下载日译中 GGUF 模型: {repo_id}/{filename} -> {tr_dir}")
        path = hf_hub_download(
            repo_id=repo_id,
            filename=filename,
            local_dir=str(tr_dir),
        )
        print(f"      翻译模型下载完成: {path}")


if __name__ == "__main__":
    main()
