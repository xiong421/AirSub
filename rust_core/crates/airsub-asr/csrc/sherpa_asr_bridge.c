#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "sherpa-onnx/c-api/c-api.h"

const SherpaOnnxOfflineRecognizer *airsub_sensevoice_create(
    const char *model_path,
    const char *tokens_path,
    const char *language,
    int32_t num_threads,
    int32_t use_itn) {
  SherpaOnnxOfflineRecognizerConfig cfg;
  memset(&cfg, 0, sizeof(cfg));

  cfg.feat_config.sample_rate = 16000;
  cfg.feat_config.feature_dim = 80;

  cfg.model_config.sense_voice.model = model_path;
  cfg.model_config.sense_voice.language = (language && language[0]) ? language : "ja";
  cfg.model_config.sense_voice.use_itn = use_itn ? 1 : 0;

  cfg.model_config.tokens = tokens_path;
  cfg.model_config.num_threads = num_threads > 0 ? num_threads : 4;
  cfg.model_config.provider = "cpu";
  cfg.model_config.debug = 0;

  cfg.decoding_method = "greedy_search";
  return SherpaOnnxCreateOfflineRecognizer(&cfg);
}

char *airsub_sensevoice_transcribe(
    const SherpaOnnxOfflineRecognizer *rec,
    const float *samples,
    int32_t n_samples,
    int32_t sample_rate) {
  if (!rec || !samples || n_samples <= 0) {
    return NULL;
  }
  const SherpaOnnxOfflineStream *stream = SherpaOnnxCreateOfflineStream(rec);
  if (!stream) {
    return NULL;
  }
  SherpaOnnxAcceptWaveformOffline(stream, sample_rate, samples, n_samples);
  SherpaOnnxDecodeOfflineStream(rec, stream);
  const SherpaOnnxOfflineRecognizerResult *res = SherpaOnnxGetOfflineStreamResult(stream);

  char *out = NULL;
  if (res && res->text) {
    size_t len = strlen(res->text);
    out = (char *)malloc(len + 1);
    if (out) {
      memcpy(out, res->text, len + 1);
    }
  }
  if (res) {
    SherpaOnnxDestroyOfflineRecognizerResult(res);
  }
  SherpaOnnxDestroyOfflineStream(stream);
  return out;
}

void airsub_sensevoice_free_str(char *s) {
  if (s) {
    free(s);
  }
}

void airsub_sensevoice_destroy(const SherpaOnnxOfflineRecognizer *rec) {
  if (rec) {
    SherpaOnnxDestroyOfflineRecognizer(rec);
  }
}
