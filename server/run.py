from __future__ import annotations

import argparse
import os
import sys

import uvicorn

from app.config import load_config
from app.main import create_app, get_lan_ip


def print_banner(ws_url: str, web_url: str) -> None:
    print("=" * 64)
    print("  AirSub 浮影字幕 · 本地 GPU 实时听译服务端")
    print(f"  调试网页 : {web_url}")
    print(f"  手机地址 : {ws_url}")
    print("=" * 64)
    try:
        import qrcode

        qr = qrcode.QRCode(border=1)
        qr.add_data(ws_url)
        qr.make(fit=True)
        print("  手机端可直接使用 IP 或扫码填入连接地址:")
        qr.print_ascii(invert=True)
    except Exception:
        pass


def main() -> None:
    parser = argparse.ArgumentParser(description="Start Local Japanese Movie Subtitle Server")
    parser.add_argument("--config", default=None, help="Path to config.yaml")
    parser.add_argument("--host", default=None, help="Bind host override")
    parser.add_argument("--port", type=int, default=None, help="Bind port override")
    parser.add_argument("--no-preload", action="store_true", help="Lazy-load ASR model on first connection")
    args = parser.parse_args()

    # 默认启用国内 HuggingFace 镜像（若用户未手动设置）
    os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

    cfg = load_config(args.config)
    if args.host:
        cfg.server.host = args.host
    if args.port:
        cfg.server.port = args.port

    lan_ip = get_lan_ip()
    ws_url = f"ws://{lan_ip}:{cfg.server.port}/ws/stream"
    web_url = f"http://{lan_ip}:{cfg.server.port}/"
    print_banner(ws_url, web_url)

    app = create_app(config=cfg, preload_asr=not args.no_preload)
    uvicorn.run(
        app,
        host=cfg.server.host,
        port=cfg.server.port,
        log_level=cfg.server.log_level.lower(),
    )


if __name__ == "__main__":
    sys.exit(main())
