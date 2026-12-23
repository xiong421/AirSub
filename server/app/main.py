from __future__ import annotations

import asyncio
import json
import logging
import socket
import time
from collections import deque
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Deque, Optional, Tuple

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
import numpy as np

from .asr_engine import FasterWhisperEngine
from .audio_pipeline import StreamingAudioPipeline, create_default_vad
from .config import AppConfig, load_config
from .translator import SubtitleTranslator

logger = logging.getLogger("local_subtitle_server")


def get_lan_ip() -> str:
    # 优先排除代理 TUN 网段 (198.18.x.x) 与回环/链路本地地址，挑选真实局域网 IP
    candidates: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith(("127.", "169.254.", "198.18.", "198.19.")):
                continue
            if ip not in candidates:
                candidates.append(ip)
    except Exception:
        pass

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            routed = s.getsockname()[0]
            if not routed.startswith(("127.", "169.254.", "198.18.", "198.19.")):
                return routed
    except Exception:
        pass

    # 优先 192.168.x.x（跳过常见虚拟网卡 .1 网关），其次 10.x / 172.16-31.x
    non_gw_192 = [ip for ip in candidates if ip.startswith("192.168.") and not ip.endswith(".1")]
    if non_gw_192:
        return non_gw_192[0]
    for prefix in ("192.168.", "10.", "172."):
        for ip in candidates:
            if ip.startswith(prefix) and not ip.endswith(".1"):
                return ip
    return candidates[0] if candidates else "127.0.0.1"


def create_app(
    config: AppConfig | None = None,
    asr_engine: FasterWhisperEngine | None = None,
    translator: SubtitleTranslator | None = None,
    preload_asr: bool = False,
) -> FastAPI:
    cfg = config or load_config()
    logging.basicConfig(
        level=getattr(logging, cfg.server.log_level.upper(), logging.INFO),
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    engine = asr_engine or FasterWhisperEngine(cfg.asr)
    trans = translator or SubtitleTranslator(cfg.translator)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if preload_asr:
            t_warm = time.perf_counter()
            # 1) 加载并预热 ASR（完成 ONNX/CUDA 图优化与显存分配）
            if not engine.is_loaded:
                await asyncio.to_thread(engine.load)
            try:
                await asyncio.to_thread(engine.transcribe, np.zeros(8000, dtype=np.float32), False)
                logger.info("[预热 1/3] ASR 推理引擎预热完成")
            except Exception as exc:
                logger.warning("[预热 1/3] ASR 预热跳过: %s", exc)

            # 2) 预热 Silero ONNX VAD，避免首个客户端连入时再花 ~1.5s 初始化
            try:
                vad = await asyncio.to_thread(create_default_vad, cfg.audio.sample_rate)
                vad.speech_prob(np.zeros(512, dtype=np.float32))
                logger.info("[预热 2/3] Silero ONNX VAD 预热完成")
            except Exception as exc:
                logger.warning("[预热 2/3] VAD 预热跳过: %s", exc)

            # 3) 等待本地 llama-server 就绪并跑 1 次热身翻译（编译 Vulkan shader + 缓存系统提示词 KV）
            if cfg.translator.enabled and cfg.translator.backend != "noop":
                tr_ready = False
                for _ in range(40):
                    ok, _ = await trans.check_health()
                    if ok:
                        tr_ready = True
                        break
                    await asyncio.sleep(0.5)
                if tr_ready:
                    warm_res = await trans.translate("こんにちは。", deque(maxlen=0))
                    logger.info(
                        "[预热 3/3] 本地翻译引擎预热完成 (ok=%s, %dms)",
                        warm_res.ok,
                        warm_res.elapsed_ms,
                    )
                else:
                    logger.warning("[预热 3/3] 本地翻译引擎暂未就绪，跳过热身")

            logger.info("[预热完毕] 全链路热身总耗时 %.2fs，首句台词即可直接高速响应", time.perf_counter() - t_warm)
        yield
        await trans.aclose()

    app = FastAPI(title="Local Japanese Movie Subtitle Server", lifespan=lifespan)
    app.state.config = cfg
    app.state.asr = engine
    app.state.translator = trans

    static_dir = Path(__file__).resolve().parent / "static"
    if static_dir.exists():
        app.mount("/static", StaticFiles(directory=str(static_dir)), name="static")

    @app.get("/")
    async def index():
        index_html = static_dir / "index.html"
        if index_html.exists():
            return FileResponse(str(index_html))
        return JSONResponse({"status": "ok", "ws": "/ws/stream"})

    @app.get("/health")
    async def health():
        tr_ok, tr_detail = await trans.check_health()
        lan_ip = get_lan_ip()
        return {
            "status": "ok",
            "lan_ip": lan_ip,
            "ws_url": f"ws://{lan_ip}:{cfg.server.port}/ws/stream",
            "asr": {
                "loaded": engine.is_loaded,
                "profile": engine.active_profile,
                "model": engine.model_id,
                "device": engine.device,
                "compute_type": engine.compute_type,
                "available_profiles": list(cfg.asr.profiles.keys()),
            },
            "translator": {
                "enabled": cfg.translator.enabled,
                "online": tr_ok,
                "detail": tr_detail,
                "base_url": cfg.translator.base_url,
                "model": cfg.translator.model,
            },
        }

    @app.websocket("/ws/stream")
    async def ws_stream(websocket: WebSocket):
        await websocket.accept()
        logger.info("客户端已连接: %s", websocket.client)

        pipeline = StreamingAudioPipeline(cfg.audio)
        history: Deque[Tuple[str, str]] = deque(maxlen=max(0, cfg.translator.context_turns))
        mode = "bilingual"  # bilingual | zh_only | ja_only
        enable_partial = True
        active_seq = 1
        partial_asr_busy = False
        partial_tr_busy = False
        last_partial_ja = ""
        last_partial_tr_ja = ""
        send_lock = asyncio.Lock()
        pending_tasks: set[asyncio.Task] = set()

        async def safe_send(payload: dict) -> None:
            async with send_lock:
                try:
                    await websocket.send_text(json.dumps(payload, ensure_ascii=False))
                except Exception:
                    pass

        await safe_send(
            {
                "type": "ready",
                "asr_profile": engine.active_profile,
                "mode": mode,
                "sample_rate": cfg.audio.sample_rate,
            }
        )

        async def handle_final(audio, duration_ms: int, current_seq: int, cur_mode: str) -> None:
            t_start = time.perf_counter()
            asr_res = await asyncio.to_thread(engine.transcribe, audio, False)
            if not asr_res.text:
                return

            asr_latency = int((time.perf_counter() - t_start) * 1000)
            await safe_send(
                {
                    "type": "final_ja",
                    "seq_id": current_seq,
                    "ja": asr_res.text,
                    "zh": "",
                    "audio_ms": duration_ms,
                    "asr_ms": asr_res.elapsed_ms,
                    "latency_ms": asr_latency,
                    "ts_ms": int(time.time() * 1000),
                }
            )

            if cur_mode == "ja_only":
                return

            tr_res = await trans.translate(asr_res.text, history)
            total_latency = int((time.perf_counter() - t_start) * 1000)
            if tr_res.ok and tr_res.zh:
                await safe_send(
                    {
                        "type": "final_zh",
                        "seq_id": current_seq,
                        "ja": asr_res.text,
                        "zh": tr_res.zh,
                        "asr_ms": asr_res.elapsed_ms,
                        "translate_ms": tr_res.elapsed_ms,
                        "latency_ms": total_latency,
                        "ts_ms": int(time.time() * 1000),
                    }
                )

        async def handle_partial_translate(ja_text: str, current_seq: int, asr_ms: int) -> None:
            nonlocal partial_tr_busy, last_partial_tr_ja
            if partial_tr_busy:
                return
            partial_tr_busy = True
            try:
                cur_ja = ja_text
                while True:
                    last_partial_tr_ja = cur_ja
                    tr_res = await trans.translate_fast(cur_ja)
                    if current_seq != active_seq:
                        return
                    if tr_res.ok and tr_res.zh:
                        # 仅更新中文不回退客户端已更新的更长日文 (ja 留空由客户端保持最新日文)
                        await safe_send(
                            {
                                "type": "partial_zh",
                                "seq_id": current_seq,
                                "ja": "",
                                "zh": tr_res.zh,
                                "asr_ms": asr_ms,
                                "translate_ms": tr_res.elapsed_ms,
                                "latency_ms": asr_ms + tr_res.elapsed_ms,
                                "ts_ms": int(time.time() * 1000),
                            }
                        )
                    # 若翻译期间 ASR 又吐出了更新更长的半句，紧接着自动续翻最新内容实现微信同传式实时纠错
                    if (
                        current_seq == active_seq
                        and last_partial_ja
                        and last_partial_ja != last_partial_tr_ja
                        and len(last_partial_ja) >= 2
                    ):
                        cur_ja = last_partial_ja
                        continue
                    break
            finally:
                partial_tr_busy = False

        async def handle_partial(audio, duration_ms: int, current_seq: int, cur_mode: str) -> None:
            nonlocal partial_asr_busy, last_partial_ja
            if partial_asr_busy:
                return
            partial_asr_busy = True
            try:
                t_start = time.perf_counter()
                asr_res = await asyncio.to_thread(engine.transcribe, audio, True)
                if not asr_res.text or current_seq != active_seq:
                    return
                if asr_res.text == last_partial_ja:
                    return
                last_partial_ja = asr_res.text
                elapsed_ms = int((time.perf_counter() - t_start) * 1000)
                await safe_send(
                    {
                        "type": "partial",
                        "seq_id": current_seq,
                        "ja": asr_res.text,
                        "zh": "",
                        "audio_ms": duration_ms,
                        "latency_ms": elapsed_ms,
                        "ts_ms": int(time.time() * 1000),
                    }
                )
                # 极速逐短语同传门控：只要满 3 个有效字且相对上次新增 >= 2 个字就立刻快译推送（速度优先！）
                norm_ja = asr_res.text.strip("。！？!?、., ")
                norm_prev = last_partial_tr_ja.strip("。！？!?、., ")
                ready_for_partial_zh = len(norm_ja) >= 3
                enough_delta = (not norm_prev) or (abs(len(norm_ja) - len(norm_prev)) >= 2)
                if (
                    cur_mode != "ja_only"
                    and cfg.translator.enable_partial_translate
                    and ready_for_partial_zh
                    and enough_delta
                    and asr_res.text != last_partial_tr_ja
                    and not partial_tr_busy
                ):
                    spawn(handle_partial_translate(asr_res.text, current_seq, elapsed_ms))
            finally:
                partial_asr_busy = False

        def spawn(coro) -> None:
            task = asyncio.create_task(coro)
            pending_tasks.add(task)
            task.add_done_callback(pending_tasks.discard)

        try:
            while True:
                msg = await websocket.receive()
                if msg["type"] == "websocket.disconnect":
                    break

                if msg.get("bytes"):
                    events = pipeline.feed_pcm16(msg["bytes"], enable_partial=enable_partial)
                    for ev in events:
                        if ev.kind == "scene_reset":
                            history.clear()
                        elif ev.kind == "partial" and ev.audio is not None:
                            if not partial_asr_busy:
                                spawn(handle_partial(ev.audio, ev.duration_ms, active_seq, mode))
                        elif ev.kind == "final" and ev.audio is not None:
                            cur_seq = active_seq
                            active_seq += 1
                            last_partial_ja = ""
                            last_partial_tr_ja = ""
                            spawn(handle_final(ev.audio, ev.duration_ms, cur_seq, mode))

                elif msg.get("text"):
                    try:
                        cmd = json.loads(msg["text"])
                    except json.JSONDecodeError:
                        continue
                    ctype = cmd.get("type")
                    if ctype == "ping":
                        await safe_send(
                            {"type": "pong", "ts_ms": cmd.get("ts_ms", int(time.time() * 1000))}
                        )
                    elif ctype == "config":
                        if cmd.get("mode") in ("bilingual", "zh_only", "ja_only"):
                            mode = cmd["mode"]
                        if isinstance(cmd.get("enable_partial"), bool):
                            enable_partial = cmd["enable_partial"]
                        if cmd.get("asr_profile") and cmd["asr_profile"] != engine.active_profile:
                            profile_name = cmd["asr_profile"]
                            await asyncio.to_thread(engine.load, profile_name)
                        await safe_send(
                            {
                                "type": "config_ack",
                                "mode": mode,
                                "enable_partial": enable_partial,
                                "asr_profile": engine.active_profile,
                            }
                        )
                    elif ctype == "reset":
                        pipeline.reset()
                        history.clear()
                        last_partial_ja = ""
                        last_partial_tr_ja = ""
                    elif ctype == "flush":
                        ev = pipeline.flush()
                        if ev is not None and ev.audio is not None:
                            cur_seq = active_seq
                            active_seq += 1
                            last_partial_ja = ""
                            last_partial_tr_ja = ""
                            await handle_final(ev.audio, ev.duration_ms, cur_seq, mode)
        except WebSocketDisconnect:
            logger.info("客户端已断开: %s", websocket.client)
        finally:
            if pending_tasks:
                await asyncio.gather(*pending_tasks, return_exceptions=True)

    return app


app = create_app(preload_asr=False)
