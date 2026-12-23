from __future__ import annotations

from pathlib import Path
from typing import Dict

import yaml
from pydantic import BaseModel, Field


class ServerSettings(BaseModel):
    host: str = "0.0.0.0"
    port: int = 8765
    log_level: str = "INFO"


class AudioSettings(BaseModel):
    sample_rate: int = 16000
    enable_highpass: bool = True
    highpass_cutoff_hz: float = 80.0
    enable_agc: bool = True
    target_rms: float = 0.08
    vad_threshold: float = 0.58
    speech_pad_ms: int = 180
    min_speech_duration_ms: int = 450
    min_silence_duration_ms: int = 260
    max_speech_duration_s: float = 4.5
    partial_min_speech_ms: int = 1000
    partial_interval_ms: int = 600
    scene_reset_silence_s: float = 30.0


class AsrSettings(BaseModel):
    # 可选: sensevoice (默认极速流式 30~100ms) | hybrid (SenseVoice预览+Kotoba定稿) | kotoba | kotoba22 | turbo
    active_profile: str = "sensevoice"
    profiles: Dict[str, str] = Field(
        default_factory=lambda: {
            "sensevoice": "sensevoice-int8",
            "hybrid": "kotoba-tech/kotoba-whisper-v2.0-faster",
            "kotoba": "kotoba-tech/kotoba-whisper-v2.0-faster",
            "kotoba22": "RoachLin/kotoba-whisper-v2.2-faster",
            "turbo": "Systran/faster-whisper-large-v3-turbo",
        }
    )
    sensevoice_dir: str = "./models/asr/sensevoice-int8"
    sensevoice_threads: int = 4
    device: str = "auto"
    compute_type: str = "auto"
    cpu_threads: int = 8
    beam_size: int = 2
    partial_beam_size: int = 1
    language: str = "ja"
    no_speech_threshold: float = 0.60
    log_prob_threshold: float = -1.0
    compression_ratio_threshold: float = 2.4
    download_root: str = "./models/asr"

    def resolve_model(self, profile: str | None = None) -> str:
        key = profile or self.active_profile
        if key == "sensevoice":
            return self.sensevoice_dir
        repo_or_path = self.profiles.get(key, key)
        local_candidate = Path(self.download_root) / repo_or_path.replace("/", "__")
        if (local_candidate / "model.bin").exists():
            return str(local_candidate)
        return repo_or_path


class TranslatorSettings(BaseModel):
    enabled: bool = True
    backend: str = "openai_compat"
    base_url: str = "http://127.0.0.1:8081/v1"
    api_key: str = "local"
    model: str = "local-ja-zh"
    gguf_file: str = "sakura-7b-qwen2.5-v1.0-iq4xs.gguf"
    prompt_style: str = "sakura"
    enable_partial_translate: bool = False
    timeout_s: float = 8.0
    max_tokens: int = 160
    partial_max_tokens: int = 80
    temperature: float = 0.1
    context_turns: int = 2


class AppConfig(BaseModel):
    server: ServerSettings = Field(default_factory=ServerSettings)
    audio: AudioSettings = Field(default_factory=AudioSettings)
    asr: AsrSettings = Field(default_factory=AsrSettings)
    translator: TranslatorSettings = Field(default_factory=TranslatorSettings)


def load_config(path: str | Path | None = None) -> AppConfig:
    cfg_path = Path(path) if path else Path(__file__).resolve().parent.parent / "config.yaml"
    if not cfg_path.exists():
        return AppConfig()
    with cfg_path.open("r", encoding="utf-8") as f:
        raw = yaml.safe_load(f) or {}
    return AppConfig.model_validate(raw)
