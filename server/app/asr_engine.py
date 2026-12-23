from __future__ import annotations

import logging
import os
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import List, Tuple

import numpy as np

from .config import AsrSettings
from .hallucination import clean_and_filter_ja

logger = logging.getLogger(__name__)


def _register_windows_nvidia_dlls() -> None:
    """在 Windows 下自动注册 pip 安装的 nvidia-cublas-cu12 / nvidia-cudnn-cu12 DLL 目录。"""
    if sys.platform != "win32":
        return
    site_packages_dirs: List[Path] = []
    for p in sys.path:
        if p and "site-packages" in p.lower():
            site_packages_dirs.append(Path(p))
    for sp in site_packages_dirs:
        nvidia_root = sp / "nvidia"
        if not nvidia_root.exists():
            continue
        for bin_dir in nvidia_root.glob("*/bin"):
            if bin_dir.is_dir():
                try:
                    os.add_dll_directory(str(bin_dir))
                except OSError:
                    pass
                os.environ["PATH"] = str(bin_dir) + os.pathsep + os.environ.get("PATH", "")


def detect_best_device_and_compute(
    requested_device: str,
    requested_compute: str,
) -> Tuple[str, str]:
    """根据本机 GPU 架构（含 GTX 1070 Pascal sm_61）自动选择最优 device 与 compute_type。"""
    _register_windows_nvidia_dlls()
    try:
        import ctranslate2
    except Exception:
        return "cpu", "int8"

    cuda_count = 0
    try:
        cuda_count = ctranslate2.get_cuda_device_count()
    except Exception:
        cuda_count = 0

    device = requested_device
    if device == "auto":
        device = "cuda" if cuda_count > 0 else "cpu"

    if device == "cuda" and cuda_count == 0:
        logger.warning("未检测到可用 CUDA 设备，自动回退至 CPU")
        device = "cpu"

    if requested_compute != "auto":
        return device, requested_compute

    if device == "cuda":
        try:
            supported = ctranslate2.get_supported_compute_types("cuda", 0)
            logger.info("CUDA 支持的 CTranslate2 精度类型: %s", sorted(supported))
            if "int8_float16" in supported:
                return "cuda", "int8_float16"
            if "int8" in supported:
                return "cuda", "int8"
            if "float32" in supported:
                return "cuda", "float32"
        except Exception as exc:
            logger.warning("查询 CUDA compute_type 失败 (%s)，回退 int8", exc)
            return "cuda", "int8"

    return "cpu", "int8"


@dataclass
class AsrResult:
    text: str
    elapsed_ms: int
    raw_text: str


class SenseVoiceOnnxEngine:
    """基于 sherpa-onnx 的 SenseVoiceSmall int8 极速流式引擎（CPU 零显存，30~100ms 延迟）。"""

    def __init__(self, model_dir: str, language: str = "ja", num_threads: int = 4) -> None:
        self._dir = Path(model_dir)
        self._language = language
        self._num_threads = num_threads
        self._lock = threading.Lock()
        self._recognizer = None

    @property
    def is_loaded(self) -> bool:
        return self._recognizer is not None

    def load(self) -> None:
        with self._lock:
            if self._recognizer is not None:
                return
            import sherpa_onnx

            model_path = self._dir / "model.int8.onnx"
            tokens_path = self._dir / "tokens.txt"
            if not model_path.exists() or not tokens_path.exists():
                raise FileNotFoundError(
                    f"未找到 SenseVoice 模型文件: {model_path} / {tokens_path}"
                )
            t0 = time.perf_counter()
            self._recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
                model=str(model_path),
                tokens=str(tokens_path),
                language=self._language,
                use_itn=True,
                num_threads=self._num_threads,
                provider="cpu",
            )
            logger.info("SenseVoiceSmall ONNX 加载完成 (CPU %d线程), 耗时 %.2fs", self._num_threads, time.perf_counter() - t0)

    def transcribe(self, audio_f32: np.ndarray) -> AsrResult:
        if not self.is_loaded:
            self.load()
        t0 = time.perf_counter()
        arr = np.ascontiguousarray(audio_f32, dtype=np.float32)
        with self._lock:
            stream = self._recognizer.create_stream()
            stream.accept_waveform(16000, arr)
            self._recognizer.decode_stream(stream)
            raw_text = (stream.result.text or "").strip()
        cleaned = clean_and_filter_ja(raw_text)
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return AsrResult(text=cleaned, elapsed_ms=elapsed_ms, raw_text=raw_text)


class FasterWhisperEngine:
    """统一多引擎日语 ASR 路由器：
    - sensevoice: 全链路 SenseVoiceSmall ONNX（30~100ms 极速边说边出字，零显存）
    - hybrid    : SenseVoice 极速流式预览 (40ms) + Kotoba-Whisper GPU 终稿精修
    - kotoba / kotoba22 / turbo: 纯 Faster-Whisper (CUDA/CPU)
    """

    def __init__(self, settings: AsrSettings) -> None:
        self.cfg = settings
        self._lock = threading.Lock()
        self._whisper_model = None
        self._sensevoice = SenseVoiceOnnxEngine(
            model_dir=settings.sensevoice_dir,
            language=settings.language,
            num_threads=settings.sensevoice_threads,
        )
        self.active_profile = settings.active_profile
        self.model_id = settings.resolve_model(settings.active_profile)
        self.device = "unloaded"
        self.compute_type = "unloaded"

    def _load_whisper(self, target_model_id: str) -> None:
        from faster_whisper import WhisperModel

        device, compute_type = detect_best_device_and_compute(
            self.cfg.device,
            self.cfg.compute_type,
        )
        download_root = Path(self.cfg.download_root)
        download_root.mkdir(parents=True, exist_ok=True)

        logger.info(
            "正在加载 Whisper 模型: %s (device=%s, compute=%s)",
            target_model_id,
            device,
            compute_type,
        )
        t0 = time.perf_counter()
        try:
            model = WhisperModel(
                target_model_id,
                device=device,
                compute_type=compute_type,
                cpu_threads=self.cfg.cpu_threads,
                download_root=str(download_root),
            )
        except Exception as exc:
            if device == "cuda":
                logger.warning("CUDA 加载模型失败 (%s)，自动降级为 CPU int8", exc)
                device = "cpu"
                compute_type = "int8"
                model = WhisperModel(
                    target_model_id,
                    device=device,
                    compute_type=compute_type,
                    cpu_threads=self.cfg.cpu_threads,
                    download_root=str(download_root),
                )
            else:
                raise

        self._whisper_model = model
        self.device = device
        self.compute_type = compute_type
        logger.info("Whisper 模型加载完成，耗时 %.2fs", time.perf_counter() - t0)

    def load(self, profile: str | None = None) -> None:
        with self._lock:
            target_profile = profile or self.active_profile
            target_model_id = self.cfg.resolve_model(target_profile)

            if target_profile == "sensevoice":
                self._sensevoice.load()
                self.active_profile = target_profile
                self.model_id = target_model_id
                self.device = "cpu-onnx"
                self.compute_type = "int8"
                return

            if target_profile == "hybrid":
                self._sensevoice.load()
                if self._whisper_model is None or target_model_id != self.model_id:
                    self._load_whisper(target_model_id)
                self.active_profile = target_profile
                self.model_id = f"sensevoice + {target_model_id}"
                return

            if self._whisper_model is not None and target_model_id == self.model_id:
                return
            self._load_whisper(target_model_id)
            self.active_profile = target_profile
            self.model_id = target_model_id

    @property
    def is_loaded(self) -> bool:
        if self.active_profile == "sensevoice":
            return self._sensevoice.is_loaded
        if self.active_profile == "hybrid":
            return self._sensevoice.is_loaded and self._whisper_model is not None
        return self._whisper_model is not None

    def transcribe(self, audio_f32: np.ndarray, is_partial: bool = False) -> AsrResult:
        if not self.is_loaded:
            self.load()

        # sensevoice 全链路极速，或 hybrid 模式的 partial 均走 SenseVoice (30~100ms, 不阻塞 GPU)
        if self.active_profile == "sensevoice" or (self.active_profile == "hybrid" and is_partial):
            return self._sensevoice.transcribe(audio_f32)

        t0 = time.perf_counter()
        beam = self.cfg.partial_beam_size if is_partial else self.cfg.beam_size

        with self._lock:
            segments, _info = self._whisper_model.transcribe(
                audio_f32,
                language=self.cfg.language,
                task="transcribe",
                beam_size=beam,
                best_of=1 if is_partial else beam,
                vad_filter=False,
                condition_on_previous_text=False,
                no_speech_threshold=self.cfg.no_speech_threshold,
                log_prob_threshold=self.cfg.log_prob_threshold,
                compression_ratio_threshold=self.cfg.compression_ratio_threshold,
                without_timestamps=True,
            )
            parts = [seg.text.strip() for seg in segments if seg.text and seg.text.strip()]

        raw_text = "".join(parts).strip()
        cleaned = clean_and_filter_ja(raw_text)
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        return AsrResult(text=cleaned, elapsed_ms=elapsed_ms, raw_text=raw_text)
