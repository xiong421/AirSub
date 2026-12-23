"""Windows WASAPI Loopback 系统内录采集器（非阻塞回调 + 静音补帧防断句卡住 + 16kHz Mono PCM16）。"""
from __future__ import annotations

import logging
import threading
import time
from dataclasses import dataclass
from typing import Callable, List, Optional

import numpy as np

logger = logging.getLogger("pc_audio_loopback")

TARGET_SR = 16000
FRAME_SAMPLES = 640  # 40ms @ 16kHz
FRAME_BYTES = FRAME_SAMPLES * 2  # 1280 bytes
SILENCE_FRAME = bytes(FRAME_BYTES)


@dataclass
class LoopbackDevice:
    index: int
    name: str
    sample_rate: int
    channels: int
    is_default: bool = False


def list_loopback_devices() -> List[LoopbackDevice]:
    import pyaudiowpatch as pyaudio

    p = pyaudio.PyAudio()
    devices: List[LoopbackDevice] = []
    try:
        default_name = ""
        try:
            default_lb = p.get_default_wasapi_loopback()
            default_name = str(default_lb.get("name", ""))
        except Exception:
            pass

        for lb in p.get_loopback_device_info_generator():
            name = str(lb.get("name", f"Device {lb['index']}"))
            devices.append(
                LoopbackDevice(
                    index=int(lb["index"]),
                    name=name,
                    sample_rate=int(round(float(lb.get("defaultSampleRate", 48000)))),
                    channels=max(1, int(lb.get("maxInputChannels", 2))),
                    is_default=(name == default_name),
                )
            )
    finally:
        p.terminate()
    return devices


def resample_mono_to_16k(mono_f32: np.ndarray, src_rate: int) -> np.ndarray:
    """将任意采样率单声道 float32 重采样到 16kHz（轻量低延迟线性插值，适合语音流）。"""
    if mono_f32.size == 0 or src_rate == TARGET_SR:
        return mono_f32
    out_len = max(1, int(round(mono_f32.size * (TARGET_SR / float(src_rate)))))
    x_old = np.linspace(0.0, 1.0, num=mono_f32.size, endpoint=False)
    x_new = np.linspace(0.0, 1.0, num=out_len, endpoint=False)
    return np.interp(x_new, x_old, mono_f32).astype(np.float32)


class WasapiLoopbackCapture:
    """非阻塞抓取 Windows 扬声器正在播放的电影声音，以 40ms PCM16 帧输出。

    当电影暂停或 Windows WASAPI 静音停包时，自动补发少量静音帧触发服务端 VAD 立即定稿。
    """

    def __init__(
        self,
        on_pcm_frame: Callable[[bytes], None],
        on_signal_change: Optional[Callable[[bool], None]] = None,
    ) -> None:
        self._on_pcm_frame = on_pcm_frame
        self._on_signal_change = on_signal_change
        self._stop_evt = threading.Event()
        self._lock = threading.Lock()
        self._pa = None
        self._stream = None
        self._watch_thread: Optional[threading.Thread] = None
        self._pcm_buf = bytearray()
        self._last_callback_ts = 0.0
        self._sent_trailing_silence = 0
        self._last_has_sig = False
        self.active_device_name: str = ""

    def start(self, device_index: Optional[int] = None) -> str:
        self.stop()
        self._stop_evt.clear()
        self._pcm_buf.clear()
        self._last_callback_ts = 0.0
        self._sent_trailing_silence = 0

        import pyaudiowpatch as pyaudio

        p = pyaudio.PyAudio()
        if device_index is None:
            dev = p.get_default_wasapi_loopback()
        else:
            dev = p.get_device_info_by_index(device_index)

        dev_idx = int(dev["index"])
        dev_name = str(dev["name"])
        src_rate = int(round(float(dev["defaultSampleRate"])))
        channels = max(1, int(dev["maxInputChannels"]))
        chunk_frames = max(256, int(src_rate * 0.04))

        def callback(in_data, _frame_count, _time_info, _status):
            if self._stop_evt.is_set():
                return (None, pyaudio.paComplete)
            if in_data:
                arr = np.frombuffer(in_data, dtype="<i2").astype(np.float32) / 32768.0
                if channels > 1:
                    arr = arr.reshape(-1, channels).mean(axis=1)
                mono_16k = resample_mono_to_16k(arr, src_rate)
                pcm16 = (np.clip(mono_16k, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()

                frames_to_emit: List[bytes] = []
                with self._lock:
                    self._last_callback_ts = time.monotonic()
                    self._sent_trailing_silence = 0
                    self._pcm_buf.extend(pcm16)
                    while len(self._pcm_buf) >= FRAME_BYTES:
                        frames_to_emit.append(bytes(self._pcm_buf[:FRAME_BYTES]))
                        del self._pcm_buf[:FRAME_BYTES]

                for frame in frames_to_emit:
                    self._on_pcm_frame(frame)
                    if self._on_signal_change:
                        peak = int(np.max(np.abs(np.frombuffer(frame, dtype="<i2"))))
                        if peak > 120 and not self._last_has_sig:
                            self._last_has_sig = True
                            self._on_signal_change(True)
            return (None, pyaudio.paContinue)

        stream = p.open(
            format=pyaudio.paInt16,
            channels=channels,
            rate=src_rate,
            input=True,
            input_device_index=dev_idx,
            frames_per_buffer=chunk_frames,
            stream_callback=callback,
        )
        stream.start_stream()

        self._pa = p
        self._stream = stream
        self.active_device_name = dev_name
        logger.info("WASAPI Loopback 已启动 (非阻塞): %s (%dHz, %dch)", dev_name, src_rate, channels)

        # 看门狗线程：WASAPI 停包时补发最多 15 帧 (600ms) 静音，确保暂停电影时最后一句立刻出字幕
        self._watch_thread = threading.Thread(
            target=self._silence_pad_loop,
            daemon=True,
            name="WasapiSilencePad",
        )
        self._watch_thread.start()
        return dev_name

    def _silence_pad_loop(self) -> None:
        while not self._stop_evt.is_set():
            time.sleep(0.04)
            should_pad = False
            with self._lock:
                if (
                    self._last_callback_ts > 0.0
                    and (time.monotonic() - self._last_callback_ts) > 0.10
                    and self._sent_trailing_silence < 15
                ):
                    self._sent_trailing_silence += 1
                    should_pad = True
                    if self._sent_trailing_silence == 15 and self._last_has_sig:
                        self._last_has_sig = False
                        if self._on_signal_change:
                            self._on_signal_change(False)
            if should_pad:
                self._on_pcm_frame(SILENCE_FRAME)

    def stop(self) -> None:
        self._stop_evt.set()
        if self._watch_thread and self._watch_thread.is_alive():
            self._watch_thread.join(timeout=0.5)
        self._watch_thread = None

        if self._stream is not None:
            try:
                if self._stream.is_active():
                    self._stream.stop_stream()
                self._stream.close()
            except Exception:
                pass
            self._stream = None

        if self._pa is not None:
            try:
                self._pa.terminate()
            except Exception:
                pass
            self._pa = None
