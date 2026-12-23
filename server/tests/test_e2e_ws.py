from collections import deque
from typing import Deque, Tuple

import numpy as np
from fastapi.testclient import TestClient

from app.asr_engine import AsrResult
from app.audio_pipeline import VAD_FRAME_SAMPLES
from app.config import AppConfig
from app.main import create_app
from app.translator import TranslationResult


class FakeAsrEngine:
    def __init__(self) -> None:
        self.active_profile = "kotoba"
        self.model_id = "fake-kotoba"
        self.device = "cpu"
        self.compute_type = "int8"
        self.is_loaded = True

    def load(self, profile: str | None = None) -> None:
        if profile:
            self.active_profile = profile

    def transcribe(self, audio_f32: np.ndarray, is_partial: bool = False) -> AsrResult:
        if is_partial:
            return AsrResult(text="ちょっと待って", elapsed_ms=15, raw_text="ちょっと待って")
        return AsrResult(
            text="ちょっと待って、それ本当なの？",
            elapsed_ms=35,
            raw_text="ちょっと待って、それ本当なの？",
        )


class FakeTranslator:
    async def aclose(self) -> None:
        return None

    async def check_health(self) -> Tuple[bool, str]:
        return True, "fake-online"

    async def translate_fast(self, ja_text: str) -> TranslationResult:
        return TranslationResult(zh="等一下…", elapsed_ms=12, ok=True)

    async def translate(
        self,
        ja_text: str,
        history: Deque[Tuple[str, str]],
    ) -> TranslationResult:
        zh = "等一下，那是真的吗？"
        history.append((ja_text, zh))
        return TranslationResult(zh=zh, elapsed_ms=25, ok=True)


def test_health_and_ws_bilingual_flow(monkeypatch):
    from app import main as main_mod
    from app.audio_pipeline import EnergyVadFallback

    orig_cls = main_mod.StreamingAudioPipeline
    monkeypatch.setattr(
        main_mod,
        "StreamingAudioPipeline",
        lambda cfg: orig_cls(cfg, vad=EnergyVadFallback(rms_scale=0.02)),
    )

    cfg = AppConfig()
    cfg.audio.enable_highpass = False
    cfg.audio.enable_agc = False
    cfg.audio.min_speech_duration_ms = 160
    cfg.audio.min_silence_duration_ms = 200
    cfg.audio.partial_interval_ms = 0

    app = create_app(config=cfg, asr_engine=FakeAsrEngine(), translator=FakeTranslator())
    client = TestClient(app)

    health = client.get("/health")
    assert health.status_code == 200
    hdata = health.json()
    assert hdata["status"] == "ok"
    assert hdata["translator"]["online"] is True

    with client.websocket_connect("/ws/stream") as ws:
        ready = ws.receive_json()
        assert ready["type"] == "ready"

        # 推送 12 帧模拟人声 + 10 帧静音触发 final_ja & final_zh
        t = np.arange(12 * VAD_FRAME_SAMPLES, dtype=np.float32) / 16000.0
        tone = (np.sin(2 * np.pi * 440.0 * t) * 10000.0).astype("<i2").tobytes()
        silence = np.zeros(10 * VAD_FRAME_SAMPLES, dtype="<i2").tobytes()

        ws.send_bytes(tone)
        ws.send_bytes(silence)

        m1 = ws.receive_json()
        m2 = ws.receive_json()
        types = {m1["type"], m2["type"]}
        assert types == {"final_ja", "final_zh"}
        zh_msg = m1 if m1["type"] == "final_zh" else m2
        assert zh_msg["ja"] == "ちょっと待って、それ本当なの？"
        assert zh_msg["zh"] == "等一下，那是真的吗？"
