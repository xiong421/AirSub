#include <string.h>
#include <stdint.h>
#include "sherpa-onnx/c-api/c-api.h"

const SherpaOnnxVoiceActivityDetector *airsub_silero_vad_create(
    const char *model_path,
    float threshold,
    float min_silence_duration,
    float min_speech_duration,
    float max_speech_duration,
    int32_t sample_rate,
    int32_t num_threads) {
  SherpaOnnxVadModelConfig cfg;
  memset(&cfg, 0, sizeof(cfg));

  cfg.silero_vad.model = model_path;
  cfg.silero_vad.threshold = threshold;
  cfg.silero_vad.min_silence_duration = min_silence_duration;
  cfg.silero_vad.min_speech_duration = min_speech_duration;
  cfg.silero_vad.window_size = 512;
  cfg.silero_vad.max_speech_duration = max_speech_duration;

  cfg.sample_rate = sample_rate;
  cfg.num_threads = num_threads > 0 ? num_threads : 1;
  cfg.provider = "cpu";
  cfg.debug = 0;

  return SherpaOnnxCreateVoiceActivityDetector(&cfg, 10.0f);
}

int32_t airsub_silero_vad_feed_and_is_speech(
    const SherpaOnnxVoiceActivityDetector *vad,
    const float *samples,
    int32_t n_samples) {
  if (!vad || !samples || n_samples <= 0) {
    return 0;
  }
  SherpaOnnxVoiceActivityDetectorAcceptWaveform(vad, samples, n_samples);
  // 清空内部累计片段队列，避免内存无限增长（断句状态机由 Rust 侧换气谷点精确掌控）
  while (!SherpaOnnxVoiceActivityDetectorEmpty(vad)) {
    SherpaOnnxVoiceActivityDetectorPop(vad);
  }
  return SherpaOnnxVoiceActivityDetectorDetected(vad);
}

void airsub_silero_vad_reset(const SherpaOnnxVoiceActivityDetector *vad) {
  if (vad) {
    SherpaOnnxVoiceActivityDetectorReset(vad);
  }
}

void airsub_silero_vad_destroy(const SherpaOnnxVoiceActivityDetector *vad) {
  if (vad) {
    SherpaOnnxDestroyVoiceActivityDetector(vad);
  }
}
