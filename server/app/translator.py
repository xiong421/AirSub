from __future__ import annotations

import json
import logging
import re
import time
from collections import deque
from dataclasses import dataclass
from typing import Awaitable, Callable, Deque, List, Optional, Tuple

import httpx

from .config import TranslatorSettings

logger = logging.getLogger(__name__)

_THINK_BLOCK_RE = re.compile(r"<think>.*?</think>", flags=re.DOTALL)
_PREFIX_NOISE_RE = re.compile(r"^(?:中文|译文|翻译|字幕)[:：]\s*")


def _clean_translation(text: str) -> str:
    if not text:
        return ""
    cleaned = _THINK_BLOCK_RE.sub("", text).strip()
    # 只取首行有效字幕，防止模型啰嗦换行解释
    lines = [ln.strip() for ln in cleaned.splitlines() if ln.strip()]
    if not lines:
        return ""
    cleaned = lines[0]
    cleaned = _PREFIX_NOISE_RE.sub("", cleaned).strip()
    if len(cleaned) >= 2 and cleaned[0] in "「『\"“" and cleaned[-1] in "」』\"”":
        cleaned = cleaned[1:-1].strip()
    return cleaned


@dataclass
class TranslationResult:
    zh: str
    elapsed_ms: int
    ok: bool


class SubtitleTranslator:
    """对接本机 llama-server / Ollama 的低延迟影视日译中引擎（带 3 句滑动上下文）。"""

    def __init__(self, settings: TranslatorSettings) -> None:
        self.cfg = settings
        self._client = httpx.AsyncClient(
            base_url=settings.base_url.rstrip("/"),
            timeout=httpx.Timeout(settings.timeout_s),
        )

    async def aclose(self) -> None:
        await self._client.aclose()

    async def check_health(self) -> Tuple[bool, str]:
        if not self.cfg.enabled or self.cfg.backend == "noop":
            return False, "disabled"
        try:
            resp = await self._client.get("/models")
            if resp.status_code == 200:
                data = resp.json()
                models = [m.get("id", "") for m in data.get("data", [])]
                return True, f"online ({', '.join(models[:2]) or self.cfg.model})"
            return False, f"http_{resp.status_code}"
        except Exception as exc:
            return False, f"offline ({exc.__class__.__name__})"

    def _build_messages(
        self,
        ja_text: str,
        history: Deque[Tuple[str, str]],
    ) -> List[dict]:
        style = self.cfg.prompt_style.lower()
        if style == "hymt":
            # 严格遵循腾讯 HY-MT1.5 官方训练模板（单条 user 消息，不加额外 system 干扰）
            if history:
                ctx = "\n".join(prev_ja for prev_ja, _ in history)
                prompt = (
                    f"{ctx}\n"
                    "参考上面的信息，把下面的文本翻译成中文，注意不需要翻译上文，也不要额外解释：\n"
                    f"{ja_text}"
                )
            else:
                prompt = (
                    "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\n"
                    f"{ja_text}"
                )
            return [{"role": "user", "content": prompt}]

        if style == "sakura":
            # 严格遵循 Sakura-7B-Qwen2.5-v1.0 官方训练模板 + 真实多轮对话历史（可复用 llama-server KV cache）
            msgs: List[dict] = [
                {
                    "role": "system",
                    "content": (
                        "你是一个轻小说翻译模型，可以流畅通顺地以日本轻小说的风格将日文翻译成简体中文，"
                        "并联系上下文正确使用人称代词，不擅自添加原文中没有的代词。"
                    ),
                }
            ]
            for prev_ja, prev_zh in history:
                msgs.append({"role": "user", "content": f"将下面的日文文本翻译成中文：\n{prev_ja}"})
                msgs.append({"role": "assistant", "content": prev_zh})
            msgs.append({"role": "user", "content": f"将下面的日文文本翻译成中文：\n{ja_text}"})
            return msgs

        sys_prompt = (
            "将日文电影台词翻译为自然口语化的简体中文字幕。只输出译文，不输出任何额外说明。/no_think"
        )
        ctx_lines: List[str] = []
        if history:
            ctx_lines.append("【前文参考（仅用于理解上下文与人称，禁止重复翻译）】")
            for prev_ja, prev_zh in history:
                ctx_lines.append(f"日: {prev_ja} -> 中: {prev_zh}")
            ctx_lines.append("")
        ctx_lines.append(f"请将下面这句日文台词翻译成简体中文：\n{ja_text}")

        return [
            {"role": "system", "content": sys_prompt},
            {"role": "user", "content": "\n".join(ctx_lines)},
        ]

    async def translate_fast(self, ja_text: str) -> TranslationResult:
        """用于边说边译的极速无上下文翻译（不写入历史上下文，单句 ~110~170ms）。"""
        if not ja_text or not self.cfg.enabled or self.cfg.backend == "noop":
            return TranslationResult(zh="", elapsed_ms=0, ok=False)

        t0 = time.perf_counter()
        empty_hist: Deque[Tuple[str, str]] = deque(maxlen=0)
        payload = {
            "model": self.cfg.model,
            "messages": self._build_messages(ja_text, empty_hist),
            "temperature": self.cfg.temperature,
            "max_tokens": self.cfg.partial_max_tokens,
            "stream": False,
        }
        headers = {}
        if self.cfg.api_key:
            headers["Authorization"] = f"Bearer {self.cfg.api_key}"

        try:
            resp = await self._client.post("/chat/completions", json=payload, headers=headers)
            resp.raise_for_status()
            body = resp.json()
            content = body["choices"][0]["message"]["content"]
            zh = _clean_translation(content)
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            return TranslationResult(zh=zh, elapsed_ms=elapsed_ms, ok=bool(zh))
        except Exception as exc:
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            logger.debug("流式快译跳过 (%dms): %s", elapsed_ms, exc)
            return TranslationResult(zh="", elapsed_ms=elapsed_ms, ok=False)

    async def translate_stream(
        self,
        ja_text: str,
        history: Deque[Tuple[str, str]],
        on_chunk: Optional[Callable[[str, int], Awaitable[None]]] = None,
    ) -> TranslationResult:
        """SSE 逐字流式翻译：TTFT ~240ms 即吐出首字，不等待整句算完，零推翻零闪烁。"""
        if not ja_text or not self.cfg.enabled or self.cfg.backend == "noop":
            return TranslationResult(zh="", elapsed_ms=0, ok=False)

        t0 = time.perf_counter()
        payload = {
            "model": self.cfg.model,
            "messages": self._build_messages(ja_text, history),
            "temperature": self.cfg.temperature,
            "max_tokens": self.cfg.max_tokens,
            "stream": True,
        }
        headers = {}
        if self.cfg.api_key:
            headers["Authorization"] = f"Bearer {self.cfg.api_key}"

        raw_acc = ""
        last_emitted = ""
        try:
            async with self._client.stream("POST", "/chat/completions", json=payload, headers=headers) as resp:
                resp.raise_for_status()
                async for line in resp.aiter_lines():
                    if not line or not line.startswith("data: "):
                        continue
                    data_str = line[6:].strip()
                    if data_str == "[DONE]":
                        break
                    try:
                        chunk_obj = json.loads(data_str)
                        delta = chunk_obj["choices"][0].get("delta", {}).get("content", "")
                    except Exception:
                        continue
                    if not delta:
                        continue
                    raw_acc += delta
                    cleaned = _clean_translation(raw_acc)
                    if cleaned and cleaned != last_emitted and on_chunk is not None:
                        last_emitted = cleaned
                        await on_chunk(cleaned, int((time.perf_counter() - t0) * 1000))

            zh = _clean_translation(raw_acc)
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            if zh and history.maxlen:
                history.append((ja_text, zh))
            return TranslationResult(zh=zh, elapsed_ms=elapsed_ms, ok=bool(zh))
        except Exception as exc:
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            logger.warning("本地流式翻译请求失败 (%dms): %s", elapsed_ms, exc)
            return TranslationResult(zh="", elapsed_ms=elapsed_ms, ok=False)

    async def translate(
        self,
        ja_text: str,
        history: Deque[Tuple[str, str]],
    ) -> TranslationResult:
        if not ja_text or not self.cfg.enabled or self.cfg.backend == "noop":
            return TranslationResult(zh="", elapsed_ms=0, ok=False)

        t0 = time.perf_counter()
        payload = {
            "model": self.cfg.model,
            "messages": self._build_messages(ja_text, history),
            "temperature": self.cfg.temperature,
            "max_tokens": self.cfg.max_tokens,
            "stream": False,
        }
        headers = {}
        if self.cfg.api_key:
            headers["Authorization"] = f"Bearer {self.cfg.api_key}"

        try:
            resp = await self._client.post("/chat/completions", json=payload, headers=headers)
            resp.raise_for_status()
            body = resp.json()
            content = body["choices"][0]["message"]["content"]
            zh = _clean_translation(content)
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            if zh:
                history.append((ja_text, zh))
            return TranslationResult(zh=zh, elapsed_ms=elapsed_ms, ok=bool(zh))
        except Exception as exc:
            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            logger.warning("本地翻译请求失败 (%dms): %s", elapsed_ms, exc)
            return TranslationResult(zh="", elapsed_ms=elapsed_ms, ok=False)
