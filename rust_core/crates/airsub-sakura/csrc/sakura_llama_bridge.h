#ifndef AIRSUB_SAKURA_LLAMA_BRIDGE_H_
#define AIRSUB_SAKURA_LLAMA_BRIDGE_H_

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct AirsubSakuraHandle AirsubSakuraHandle;

typedef struct AirsubSakuraParams {
  const char *model_path;
  int32_t n_ctx;
  int32_t n_threads;
  int32_t n_gpu_layers;
  int32_t enable_kv_q8;
  int32_t enable_flash_attn;
} AirsubSakuraParams;

typedef struct AirsubSakuraStats {
  int32_t prompt_tokens;
  int32_t reused_tokens;
  int32_t generated_tokens;
  int32_t prefill_ms;
  int32_t decode_ms;
  int32_t ttft_ms;
} AirsubSakuraStats;

/// 逐 Token 流式回调；返回 0 继续生成，返回非 0 提前中止生成
typedef int32_t (*AirsubTokenCallback)(const char *piece_utf8, int32_t piece_len, void *user_data);

AirsubSakuraHandle *airsub_sakura_create(const AirsubSakuraParams *params, char *err_buf, int32_t err_buf_len);
void airsub_sakura_destroy(AirsubSakuraHandle *handle);

/// 动态调整推理线程数（供 Android ThermalStatus 温控降级调用）
void airsub_sakura_set_threads(AirsubSakuraHandle *handle, int32_t n_threads);

/// 清空 KV Cache（场景静音重置或 onTrimMemory 时调用）
void airsub_sakura_clear_kv(AirsubSakuraHandle *handle);

/// 返回当前实际激活的推理后端描述（例如 "Vulkan GPU (Adreno 830) + CPU (armv8.6 i8mm)"）
const char *airsub_sakura_backend_info(const AirsubSakuraHandle *handle);

/// 执行一次完整的 ChatML 推理（自动启用最长公共前缀 KV Cache 复用）
/// 返回 0 表示成功，非 0 表示失败
int32_t airsub_sakura_generate(
    AirsubSakuraHandle *handle,
    const char *prompt_utf8,
    int32_t max_tokens,
    float temperature,
    AirsubTokenCallback on_token,
    void *user_data,
    AirsubSakuraStats *out_stats,
    char *err_buf,
    int32_t err_buf_len);

#ifdef __cplusplus
}
#endif

#endif
