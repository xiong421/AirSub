"""按真实 1x 语速推流一段 5.2s 日语电影台词，打印每一个边说边译 + 自动纠正事件时间线。"""
from __future__ import annotations

import asyncio
import json
import subprocess
import sys
import threading
import time
from pathlib import Path

import numpy as np
import uvicorn
import websockets

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))

from app.config import load_config
from app.main import create_app
from scripts.benchmark_e2e import decode_mp3_to_16k_f32, wait_llama_ready


async def main() -> None:
    cfg = load_config(SERVER_DIR / "config.yaml")
    gguf_path = SERVER_DIR / "models" / "translator" / cfg.translator.gguf_file
    llama = subprocess.Popen(
        [
            str(SERVER_DIR / "bin" / "llama-server.exe"),
            "-m",
            str(gguf_path),
            "--host",
            "127.0.0.1",
            "--port",
            "8081",
            "-ngl",
            "99",
            "-c",
            "1024",
            "-np",
            "2",
            "-fa",
            "on",
            "--alias",
            cfg.translator.model,
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    try:
        assert await wait_llama_ready(cfg.translator.base_url), "llama-server timeout"
        app = create_app(config=cfg, preload_asr=True)
        if len(sys.argv) > 1 and sys.argv[1].endswith(".npy"):
            wav = np.load(sys.argv[1])[: 14 * 16000]
            print(f"使用真实视频音轨前 {wav.size/16000:.1f}s ({gguf_path.name}):")
        else:
            wav = decode_mp3_to_16k_f32(SERVER_DIR / "models" / "_bench_audio" / "line_03.mp3")
            print("原台词 (5.28s): じゃあ、今すぐ駅まで行こう。間に合わないかもしれない。")
        pcm = (np.clip(wav, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()
        pcm += bytes(16000)  # 0.5s 尾静音

        srv = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=18765, log_level="error"))
        th = threading.Thread(target=srv.run, daemon=True)
        th.start()
        for _ in range(50):
            await asyncio.sleep(0.15)
            if srv.started:
                break

        async with websockets.connect("ws://127.0.0.1:18765/ws/stream") as ws:
            ready = json.loads(await ws.recv())
            print("连接就绪:", ready)
            t0 = time.perf_counter()

            async def recv_loop() -> None:
                try:
                    async for raw in ws:
                        d = json.loads(raw)
                        at_ms = int((time.perf_counter() - t0) * 1000)
                        tp = d.get("type", "")
                        if tp == "stream_zh":
                            continue
                        seq = d.get("seq_id", "")
                        ja = d.get("ja", "")
                        zh = d.get("zh", "")
                        lat = d.get("latency_ms", 0)
                        print(f"  t={at_ms:5d}ms | {tp:10s} | seq={seq} | lat={lat:3d}ms | 日: {ja} | 中: {zh}")
                except Exception:
                    pass

            rt = asyncio.create_task(recv_loop())
            chunk = 1280  # 40ms @ 16kHz
            for off in range(0, len(pcm), chunk):
                await ws.send(pcm[off : off + chunk])
                await asyncio.sleep(0.04)
            await asyncio.sleep(1.0)
            rt.cancel()
        srv.should_exit = True
    finally:
        llama.terminate()
        try:
            llama.wait(timeout=4)
        except Exception:
            llama.kill()


if __name__ == "__main__":
    asyncio.run(main())
