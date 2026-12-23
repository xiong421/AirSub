#include "sakura_llama_bridge.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "ggml.h"
#include "llama.h"

struct AirsubSakuraHandle {
  llama_model *model = nullptr;
  llama_context *ctx = nullptr;
  const llama_vocab *vocab = nullptr;
  int32_t n_ctx = 1024;
  int32_t n_threads = 6;
  // 记录当前 KV Cache seq_id=0 中已存在的精确 Token 序列，用于最长公共前缀 (LCP) 复用
  std::vector<llama_token> cached_tokens;
};

static std::once_flag g_llama_backend_once;

static void write_err(char *err_buf, int32_t err_buf_len, const char *msg) {
  if (!err_buf || err_buf_len <= 0 || !msg) return;
  std::snprintf(err_buf, static_cast<size_t>(err_buf_len), "%s", msg);
}

static void quiet_log_cb(enum ggml_log_level level, const char *text, void *user_data) {
  (void)user_data;
  if (level >= GGML_LOG_LEVEL_ERROR && text) {
    std::fprintf(stderr, "[llama] %s", text);
  }
}

static void ensure_backend_init() {
  std::call_once(g_llama_backend_once, []() {
    llama_log_set(quiet_log_cb, nullptr);
    llama_backend_init();
  });
}

AirsubSakuraHandle *airsub_sakura_create(
    const AirsubSakuraParams *params,
    char *err_buf,
    int32_t err_buf_len) {
  if (!params || !params->model_path || !params->model_path[0]) {
    write_err(err_buf, err_buf_len, "model_path 为空");
    return nullptr;
  }

  ensure_backend_init();

  llama_model_params mparams = llama_model_default_params();
  mparams.n_gpu_layers = params->n_gpu_layers > 0 ? params->n_gpu_layers : 0;
  mparams.use_extra_bufts = true;

  llama_model *model = llama_model_load_from_file(params->model_path, mparams);
  if (!model) {
    write_err(err_buf, err_buf_len, "llama_model_load_from_file 失败，请检查 GGUF 完整性与内存");
    return nullptr;
  }

  llama_context_params cparams = llama_context_default_params();
  const int32_t n_ctx = std::max<int32_t>(512, params->n_ctx);
  const int32_t n_threads = std::clamp<int32_t>(params->n_threads, 1, 8);
  cparams.n_ctx = static_cast<uint32_t>(n_ctx);
  cparams.n_batch = 512;
  cparams.n_ubatch = 256;
  cparams.n_seq_max = 1;
  cparams.n_threads = n_threads;
  cparams.n_threads_batch = n_threads;
  cparams.flash_attn_type =
      params->enable_flash_attn ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
  if (params->enable_kv_q8) {
    cparams.type_k = GGML_TYPE_Q8_0;
    cparams.type_v = GGML_TYPE_Q8_0;
  }

  llama_context *ctx = llama_init_from_model(model, cparams);
  if (!ctx) {
    llama_model_free(model);
    write_err(err_buf, err_buf_len, "llama_init_from_model 创建推理上下文失败");
    return nullptr;
  }

  auto *h = new AirsubSakuraHandle();
  h->model = model;
  h->ctx = ctx;
  h->vocab = llama_model_get_vocab(model);
  h->n_ctx = n_ctx;
  h->n_threads = n_threads;
  h->cached_tokens.reserve(static_cast<size_t>(n_ctx));
  return h;
}

void airsub_sakura_destroy(AirsubSakuraHandle *handle) {
  if (!handle) return;
  if (handle->ctx) {
    llama_free(handle->ctx);
    handle->ctx = nullptr;
  }
  if (handle->model) {
    llama_model_free(handle->model);
    handle->model = nullptr;
  }
  delete handle;
}

void airsub_sakura_set_threads(AirsubSakuraHandle *handle, int32_t n_threads) {
  if (!handle || !handle->ctx) return;
  int32_t t = std::clamp<int32_t>(n_threads, 1, 8);
  handle->n_threads = t;
  llama_set_n_threads(handle->ctx, t, t);
}

void airsub_sakura_clear_kv(AirsubSakuraHandle *handle) {
  if (!handle || !handle->ctx) return;
  llama_memory_clear(llama_get_memory(handle->ctx), false);
  handle->cached_tokens.clear();
}

static bool tokenize_prompt(
    const llama_vocab *vocab,
    const char *text,
    std::vector<llama_token> &out_tokens) {
  const int32_t text_len = static_cast<int32_t>(std::strlen(text));
  int32_t cap = text_len + 32;
  out_tokens.resize(static_cast<size_t>(cap));
  int32_t n = llama_tokenize(vocab, text, text_len, out_tokens.data(), cap, false, true);
  if (n < 0) {
    cap = -n;
    out_tokens.resize(static_cast<size_t>(cap));
    n = llama_tokenize(vocab, text, text_len, out_tokens.data(), cap, false, true);
  }
  if (n < 0) {
    return false;
  }
  out_tokens.resize(static_cast<size_t>(n));
  return true;
}

int32_t airsub_sakura_generate(
    AirsubSakuraHandle *handle,
    const char *prompt_utf8,
    int32_t max_tokens,
    float temperature,
    AirsubTokenCallback on_token,
    void *user_data,
    AirsubSakuraStats *out_stats,
    char *err_buf,
    int32_t err_buf_len) {
  if (!handle || !handle->ctx || !handle->vocab || !prompt_utf8) {
    write_err(err_buf, err_buf_len, "无效句柄或空提示词");
    return -1;
  }

  using clock = std::chrono::steady_clock;
  const auto t_start = clock::now();

  std::vector<llama_token> prompt_tokens;
  if (!tokenize_prompt(handle->vocab, prompt_utf8, prompt_tokens) || prompt_tokens.empty()) {
    write_err(err_buf, err_buf_len, "Prompt 分词失败");
    return -2;
  }

  const int32_t gen_limit = std::clamp<int32_t>(max_tokens, 8, 256);
  if (static_cast<int32_t>(prompt_tokens.size()) + gen_limit >= handle->n_ctx) {
    // 极端超长输入兜底截断前部，防止越界
    airsub_sakura_clear_kv(handle);
    const int32_t max_prompt = std::max<int32_t>(64, handle->n_ctx - gen_limit - 8);
    if (static_cast<int32_t>(prompt_tokens.size()) > max_prompt) {
      prompt_tokens.erase(
          prompt_tokens.begin(),
          prompt_tokens.begin() + (static_cast<int32_t>(prompt_tokens.size()) - max_prompt));
    }
  }

  // 计算与当前 KV Cache 的最长公共前缀 (LCP)，保留至少最后 1 个 token 重新计算 logits
  size_t common = 0;
  const size_t max_common = std::min(handle->cached_tokens.size(), prompt_tokens.size());
  while (common < max_common && handle->cached_tokens[common] == prompt_tokens[common]) {
    ++common;
  }
  if (common == prompt_tokens.size() && common > 0) {
    --common;
  }

  llama_memory_t mem = llama_get_memory(handle->ctx);
  if (common < handle->cached_tokens.size()) {
    if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
      llama_memory_clear(mem, false);
      common = 0;
      handle->cached_tokens.clear();
    } else {
      handle->cached_tokens.resize(common);
    }
  }

  const int32_t n_prompt = static_cast<int32_t>(prompt_tokens.size());
  const int32_t n_reused = static_cast<int32_t>(common);
  const int32_t n_eval = n_prompt - n_reused;

  // 分块 Prefill 新增 Token（仅算 LCP 之后的增量部分）
  const int32_t chunk_cap = 256;
  llama_batch batch = llama_batch_init(chunk_cap, 0, 1);

  int32_t cur = n_reused;
  while (cur < n_prompt) {
    const int32_t take = std::min<int32_t>(chunk_cap, n_prompt - cur);
    batch.n_tokens = take;
    for (int32_t i = 0; i < take; ++i) {
      batch.token[i] = prompt_tokens[static_cast<size_t>(cur + i)];
      batch.pos[i] = cur + i;
      batch.n_seq_id[i] = 1;
      batch.seq_id[i][0] = 0;
      batch.logits[i] = (cur + i == n_prompt - 1) ? 1 : 0;
    }
    if (llama_decode(handle->ctx, batch) != 0) {
      llama_batch_free(batch);
      airsub_sakura_clear_kv(handle);
      write_err(err_buf, err_buf_len, "Prefill llama_decode 失败");
      return -3;
    }
    cur += take;
  }
  handle->cached_tokens = prompt_tokens;

  const auto t_prefill_end = clock::now();

  // 构建极低开销采样链（低温稳态，防复读）
  llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
  llama_sampler *smpl = llama_sampler_chain_init(sparams);
  if (temperature <= 0.01f) {
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
  } else {
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.90f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(42));
  }

  int32_t n_cur_pos = n_prompt;
  int32_t n_gen = 0;
  int32_t ttft_ms = 0;
  char piece_buf[256];
  std::string utf8_pending;

  for (int32_t step = 0; step < gen_limit; ++step) {
    const llama_token next_tok = llama_sampler_sample(smpl, handle->ctx, -1);
    llama_sampler_accept(smpl, next_tok);

    if (llama_vocab_is_eog(handle->vocab, next_tok)) {
      break;
    }

    if (n_gen == 0) {
      ttft_ms = static_cast<int32_t>(
          std::chrono::duration_cast<std::chrono::milliseconds>(clock::now() - t_start).count());
    }
    ++n_gen;

    const int32_t plen =
        llama_token_to_piece(handle->vocab, next_tok, piece_buf, sizeof(piece_buf), 0, false);
    if (plen > 0) {
      utf8_pending.append(piece_buf, static_cast<size_t>(plen));
      // 仅在完整 UTF-8 字符边界处回调 Rust，避免半个多字节汉字产生乱码替代符
      size_t valid_len = utf8_pending.size();
      while (valid_len > 0) {
        unsigned char c = static_cast<unsigned char>(utf8_pending[valid_len - 1]);
        if ((c & 0x80) == 0) break;  // ASCII
        // 检查尾部是否为不完整的多字节 UTF-8 序列
        size_t start = valid_len - 1;
        while (start > 0 && (static_cast<unsigned char>(utf8_pending[start]) & 0xC0) == 0x80) {
          --start;
        }
        unsigned char lead = static_cast<unsigned char>(utf8_pending[start]);
        size_t expected = 1;
        if ((lead & 0xE0) == 0xC0) expected = 2;
        else if ((lead & 0xF0) == 0xE0) expected = 3;
        else if ((lead & 0xF8) == 0xF0) expected = 4;
        if (valid_len - start < expected) {
          valid_len = start;
        }
        break;
      }
      if (valid_len > 0 && on_token) {
        const int32_t stop = on_token(utf8_pending.data(), static_cast<int32_t>(valid_len), user_data);
        utf8_pending.erase(0, valid_len);
        if (stop != 0) {
          break;
        }
      }
    }

    if (n_cur_pos >= handle->n_ctx - 1) {
      break;
    }

    batch.n_tokens = 1;
    batch.token[0] = next_tok;
    batch.pos[0] = n_cur_pos;
    batch.n_seq_id[0] = 1;
    batch.seq_id[0][0] = 0;
    batch.logits[0] = 1;

    if (llama_decode(handle->ctx, batch) != 0) {
      airsub_sakura_clear_kv(handle);
      break;
    }
    handle->cached_tokens.push_back(next_tok);
    ++n_cur_pos;
  }

  if (!utf8_pending.empty() && on_token) {
    on_token(utf8_pending.data(), static_cast<int32_t>(utf8_pending.size()), user_data);
  }

  const auto t_end = clock::now();
  llama_sampler_free(smpl);
  llama_batch_free(batch);

  if (out_stats) {
    out_stats->prompt_tokens = n_prompt;
    out_stats->reused_tokens = n_reused;
    out_stats->generated_tokens = n_gen;
    out_stats->prefill_ms = static_cast<int32_t>(
        std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_start).count());
    out_stats->decode_ms = static_cast<int32_t>(
        std::chrono::duration_cast<std::chrono::milliseconds>(t_end - t_prefill_end).count());
    out_stats->ttft_ms = ttft_ms;
  }
  return 0;
}
