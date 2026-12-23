from __future__ import annotations

import logging
import math
from collections import deque
from dataclasses import dataclass
from typing import List, Protocol

import numpy as np

from .config import AudioSettings

logger = logging.getLogger(__name__)

VAD_FRAME_SAMPLES = 512  # Silero VAD @ 16kHz 固定 32ms 一帧


class VoiceActivityDetector(Protocol):
    """VAD 检测接口，便于生产环境使用 Silero ONNX 且单元测试可注入确定性实现。"""

    def speech_prob(self, frame_f32: np.ndarray) -> float:
        ...

    def reset(self) -> None:
        ...


class EnergyVadFallback:
    """当 silero-vad / onnxruntime 不可用时的轻量能量 VAD 兜底。"""

    def __init__(self, rms_scale: float = 0.03) -> None:
        self._rms_scale = max(rms_scale, 1e-4)

    def speech_prob(self, frame_f32: np.ndarray) -> float:
        rms = float(np.sqrt(np.mean(frame_f32 * frame_f32) + 1e-12))
        return min(1.0, rms / self._rms_scale)

    def reset(self) -> None:
        return None


class SileroOnnxVad:
    """基于 silero-vad (ONNX) 的低延迟 CPU VAD，无需 CUDA 显存。"""

    def __init__(self, sample_rate: int = 16000) -> None:
        import torch
        from silero_vad import load_silero_vad

        self._torch = torch
        self._sample_rate = sample_rate
        self._model = load_silero_vad(onnx=True)
        self._model.reset_states()

    def speech_prob(self, frame_f32: np.ndarray) -> float:
        tensor = self._torch.from_numpy(np.ascontiguousarray(frame_f32, dtype=np.float32))
        with self._torch.no_grad():
            prob = self._model(tensor, self._sample_rate)
        return float(prob.item())

    def reset(self) -> None:
        self._model.reset_states()


def create_default_vad(sample_rate: int = 16000) -> VoiceActivityDetector:
    try:
        vad = SileroOnnxVad(sample_rate=sample_rate)
        logger.info("Silero ONNX VAD 已加载 (16kHz, 32ms/帧)")
        return vad
    except Exception as exc:
        logger.warning("Silero ONNX VAD 加载失败 (%s)，回退至轻量能量 VAD", exc)
        return EnergyVadFallback()


@dataclass
class PipelineEvent:
    kind: str  # "partial" | "final" | "scene_reset"
    audio: np.ndarray | None = None
    duration_ms: int = 0


class StreamingAudioPipeline:
    """电影音频流前置滤波 + Silero VAD 动态断句状态机。"""

    def __init__(
        self,
        settings: AudioSettings,
        vad: VoiceActivityDetector | None = None,
    ) -> None:
        self.cfg = settings
        self.vad = vad or create_default_vad(settings.sample_rate)
        self._sr = settings.sample_rate
        self._frame_ms = (VAD_FRAME_SAMPLES * 1000.0) / self._sr  # 32ms

        # 一阶高通滤波器状态（切掉电影爆炸/低频隆隆声，保留人声频段）
        rc = 1.0 / (2.0 * math.pi * max(settings.highpass_cutoff_hz, 1.0))
        dt = 1.0 / self._sr
        self._hp_alpha = rc / (rc + dt)
        self._hp_prev_x = 0.0
        self._hp_prev_y = 0.0

        self._pcm_remainder = bytearray()
        self._preroll_frames = max(1, int(round(settings.speech_pad_ms / self._frame_ms)))
        self._preroll: deque[np.ndarray] = deque(maxlen=self._preroll_frames)

        self._in_speech = False
        self._speech_frames: List[np.ndarray] = []
        self._speech_probs: List[float] = []
        self._silence_ms = 0.0
        self._total_silence_ms = 0.0
        self._scene_reset_emitted = False
        self._since_last_partial_ms = 0.0
        self._overlap_frames = max(1, int(round(160.0 / self._frame_ms)))

    def reset(self) -> None:
        self._pcm_remainder.clear()
        self._preroll.clear()
        self._speech_frames.clear()
        self._speech_probs.clear()
        self._in_speech = False
        self._silence_ms = 0.0
        self._total_silence_ms = 0.0
        self._scene_reset_emitted = False
        self._since_last_partial_ms = 0.0
        self._hp_prev_x = 0.0
        self._hp_prev_y = 0.0
        self.vad.reset()

    def _apply_highpass(self, x: np.ndarray) -> np.ndarray:
        if not self.cfg.enable_highpass or x.size == 0:
            return x
        y = np.empty_like(x)
        alpha = self._hp_alpha
        prev_x = self._hp_prev_x
        prev_y = self._hp_prev_y
        for i in range(x.size):
            xi = float(x[i])
            yi = alpha * (prev_y + xi - prev_x)
            y[i] = yi
            prev_x = xi
            prev_y = yi
        self._hp_prev_x = prev_x
        self._hp_prev_y = prev_y
        return y

    def _normalize_utterance(self, audio: np.ndarray) -> np.ndarray:
        if not self.cfg.enable_agc or audio.size == 0:
            return audio
        rms = float(np.sqrt(np.mean(audio * audio) + 1e-12))
        if rms < 1e-4:
            return audio
        gain = min(6.0, max(0.35, self.cfg.target_rms / rms))
        return np.clip(audio * gain, -1.0, 1.0).astype(np.float32, copy=False)

    def feed_pcm16(self, pcm_bytes: bytes, enable_partial: bool = True) -> List[PipelineEvent]:
        """输入 16kHz 16-bit signed LE Mono PCM 字节流，返回零个或多个切句事件。"""
        if not pcm_bytes:
            return []

        self._pcm_remainder.extend(pcm_bytes)
        frame_bytes = VAD_FRAME_SAMPLES * 2
        events: List[PipelineEvent] = []

        while len(self._pcm_remainder) >= frame_bytes:
            chunk = bytes(self._pcm_remainder[:frame_bytes])
            del self._pcm_remainder[:frame_bytes]

            raw = np.frombuffer(chunk, dtype="<i2").astype(np.float32) / 32768.0
            filtered = self._apply_highpass(raw)
            prob = self.vad.speech_prob(filtered)
            is_speech = prob >= self.cfg.vad_threshold

            if is_speech:
                self._total_silence_ms = 0.0
                self._scene_reset_emitted = False
                if not self._in_speech:
                    self._in_speech = True
                    self._speech_frames = list(self._preroll)
                    self._speech_probs = [0.0] * len(self._speech_frames)
                    self._silence_ms = 0.0
                    self._since_last_partial_ms = 0.0
                self._speech_frames.append(filtered)
                self._speech_probs.append(prob)
                self._silence_ms = 0.0
                self._since_last_partial_ms += self._frame_ms
            else:
                self._preroll.append(filtered)
                if self._in_speech:
                    self._speech_frames.append(filtered)
                    self._speech_probs.append(prob)
                    self._silence_ms += self._frame_ms
                    self._since_last_partial_ms += self._frame_ms
                else:
                    self._total_silence_ms += self._frame_ms
                    if (
                        not self._scene_reset_emitted
                        and self._total_silence_ms >= self.cfg.scene_reset_silence_s * 1000.0
                    ):
                        self._scene_reset_emitted = True
                        events.append(PipelineEvent(kind="scene_reset"))

            if not self._in_speech:
                continue

            utterance_ms = len(self._speech_frames) * self._frame_ms
            max_ms = self.cfg.max_speech_duration_s * 1000.0

            # 情况 1：停顿达到阈值 -> 正常断句定稿
            if self._silence_ms >= self.cfg.min_silence_duration_ms:
                active_ms = utterance_ms - self._silence_ms
                if active_ms >= self.cfg.min_speech_duration_ms:
                    audio = self._normalize_utterance(np.concatenate(self._speech_frames))
                    events.append(
                        PipelineEvent(kind="final", audio=audio, duration_ms=int(utterance_ms))
                    )
                self._speech_frames.clear()
                self._speech_probs.clear()
                self._in_speech = False
                self._silence_ms = 0.0
                self._since_last_partial_ms = 0.0
                continue

            # 情况 2：连续长句达到上限 -> 寻找后半段 VAD 概率最低的「换气谷点」切分，避免把词从中间劈开
            if utterance_ms >= max_ms:
                total_n = len(self._speech_frames)
                search_start = max(self._preroll_frames + 10, int(total_n * 0.45))
                search_end = max(search_start + 1, total_n - 3)
                split_idx = total_n
                if search_end > search_start + 3:
                    best_score = 999.0
                    best_i = total_n
                    for idx in range(search_start, search_end):
                        # 3 帧滑动窗口寻找最短暂的换气低谷
                        score = (
                            self._speech_probs[idx - 1]
                            + self._speech_probs[idx]
                            + self._speech_probs[idx + 1]
                        ) / 3.0
                        if score < best_score:
                            best_score = score
                            best_i = idx
                    # 仅当找到明显换气低谷 (prob < 0.72) 时才在谷点切分，否则保留尾重叠切分
                    if best_score < 0.72:
                        split_idx = best_i

                cut_frames = self._speech_frames[:split_idx]
                audio = self._normalize_utterance(np.concatenate(cut_frames))
                events.append(
                    PipelineEvent(
                        kind="final",
                        audio=audio,
                        duration_ms=int(len(cut_frames) * self._frame_ms),
                    )
                )
                if split_idx < total_n:
                    # 谷点之后的音频完整留给下一句开头，不再腰斩半个词
                    self._speech_frames = self._speech_frames[split_idx:]
                    self._speech_probs = self._speech_probs[split_idx:]
                else:
                    self._speech_frames = list(self._speech_frames[-self._overlap_frames :])
                    self._speech_probs = list(self._speech_probs[-self._overlap_frames :])
                self._since_last_partial_ms = 0.0
                continue

            # 情况 3：说话过程中的定时低延迟增量预览（边说边出字）
            if (
                enable_partial
                and self.cfg.partial_interval_ms > 0
                and utterance_ms >= max(float(self.cfg.partial_min_speech_ms), self.cfg.min_speech_duration_ms)
                and self._since_last_partial_ms >= self.cfg.partial_interval_ms
            ):
                audio = self._normalize_utterance(np.concatenate(self._speech_frames))
                events.append(
                    PipelineEvent(kind="partial", audio=audio, duration_ms=int(utterance_ms))
                )
                self._since_last_partial_ms = 0.0

        return events

    def flush(self) -> PipelineEvent | None:
        """流结束或手动停止时吐出残留语音段。"""
        if not self._in_speech or not self._speech_frames:
            return None
        utterance_ms = len(self._speech_frames) * self._frame_ms
        if utterance_ms < self.cfg.min_speech_duration_ms:
            self._speech_frames.clear()
            self._in_speech = False
            return None
        audio = self._normalize_utterance(np.concatenate(self._speech_frames))
        self._speech_frames.clear()
        self._in_speech = False
        self._silence_ms = 0.0
        self._since_last_partial_ms = 0.0
        return PipelineEvent(kind="final", audio=audio, duration_ms=int(utterance_ms))
