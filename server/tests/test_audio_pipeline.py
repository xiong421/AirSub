import numpy as np

from app.audio_pipeline import StreamingAudioPipeline, VAD_FRAME_SAMPLES
from app.config import AudioSettings


class SequenceVad:
    """按预设概率序列返回的确定性 VAD，用于精确测试切句状态机。"""

    def __init__(self, probs):
        self._probs = list(probs)
        self._idx = 0

    def speech_prob(self, frame_f32: np.ndarray) -> float:
        if self._idx < len(self._probs):
            val = self._probs[self._idx]
            self._idx += 1
            return val
        return 0.0

    def reset(self) -> None:
        self._idx = 0


def _make_pcm_frames(n_frames: int, amp: int = 4000) -> bytes:
    samples = np.full(n_frames * VAD_FRAME_SAMPLES, amp, dtype="<i2")
    return samples.tobytes()


def test_silence_produces_no_events():
    cfg = AudioSettings(enable_highpass=False, enable_agc=False)
    vad = SequenceVad([0.05] * 40)
    pipe = StreamingAudioPipeline(cfg, vad=vad)
    events = pipe.feed_pcm16(_make_pcm_frames(40, amp=0))
    assert events == []


def test_speech_followed_by_silence_emits_final():
    cfg = AudioSettings(
        enable_highpass=False,
        enable_agc=False,
        speech_pad_ms=64,
        min_speech_duration_ms=200,
        min_silence_duration_ms=256,  # 8 frames
        partial_interval_ms=0,
    )
    # 2 frames silence + 15 frames speech (~480ms) + 10 frames silence (~320ms)
    probs = [0.05] * 2 + [0.9] * 15 + [0.05] * 10
    pipe = StreamingAudioPipeline(cfg, vad=SequenceVad(probs))
    events = pipe.feed_pcm16(_make_pcm_frames(len(probs)))
    finals = [e for e in events if e.kind == "final"]
    assert len(finals) == 1
    assert finals[0].audio is not None
    assert finals[0].duration_ms >= 480


def test_long_continuous_speech_forces_split_and_partials():
    cfg = AudioSettings(
        enable_highpass=False,
        enable_agc=False,
        speech_pad_ms=64,
        min_speech_duration_ms=200,
        min_silence_duration_ms=400,
        max_speech_duration_s=1.6,  # 50 frames
        partial_interval_ms=640,    # 20 frames
    )
    probs = [0.95] * 70
    pipe = StreamingAudioPipeline(cfg, vad=SequenceVad(probs))
    events = pipe.feed_pcm16(_make_pcm_frames(len(probs)), enable_partial=True)
    partials = [e for e in events if e.kind == "partial"]
    finals = [e for e in events if e.kind == "final"]
    assert len(partials) >= 1
    assert len(finals) == 1
