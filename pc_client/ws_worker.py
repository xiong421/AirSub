"""PC 客户端 WebSocket 推流与字幕接收线程（与 Android 端共用完全相同的服务端协议）。"""
from __future__ import annotations

import asyncio
import json
import logging
import queue
from typing import Optional

from PyQt6.QtCore import QThread, pyqtSignal

logger = logging.getLogger("pc_ws_worker")


class SubtitleWsWorker(QThread):
    subtitle_received = pyqtSignal(dict)
    status_changed = pyqtSignal(bool, str)

    def __init__(
        self,
        ws_url: str,
        mode: str = "bilingual",
        enable_partial: bool = True,
        parent=None,
    ) -> None:
        super().__init__(parent)
        self._ws_url = ws_url
        self._mode = mode
        self._enable_partial = enable_partial
        self._running = True
        # 有界队列：最多缓 ~1 秒 PCM（25 帧），网络抖动时丢旧帧保低延迟
        self._audio_q: queue.Queue[bytes] = queue.Queue(maxsize=25)
        self._ctrl_q: queue.Queue[dict] = queue.Queue(maxsize=32)

    def set_url(self, ws_url: str) -> None:
        self._ws_url = ws_url.strip()
        self._ctrl_q.put({"__reconnect__": True})

    def enqueue_pcm(self, pcm_frame: bytes) -> None:
        if not self._running:
            return
        if self._audio_q.full():
            try:
                self._audio_q.get_nowait()
            except queue.Empty:
                pass
        try:
            self._audio_q.put_nowait(pcm_frame)
        except queue.Full:
            pass

    def update_config(self, mode: str, enable_partial: Optional[bool] = None) -> None:
        self._mode = mode
        if enable_partial is not None:
            self._enable_partial = enable_partial
        try:
            self._ctrl_q.put_nowait(
                {"type": "config", "mode": self._mode, "enable_partial": self._enable_partial}
            )
        except queue.Full:
            pass

    def stop(self) -> None:
        self._running = False
        self.wait(2000)

    def run(self) -> None:
        asyncio.run(self._async_main())

    async def _async_main(self) -> None:
        import websockets

        retry_s = 1.0
        while self._running:
            url = self._ws_url
            try:
                self.status_changed.emit(False, f"正在连接 {url} ...")
                async with websockets.connect(url, ping_interval=15, ping_timeout=15) as ws:
                    retry_s = 1.0
                    self.status_changed.emit(True, f"已连接 {url}")
                    await ws.send(
                        json.dumps(
                            {
                                "type": "config",
                                "mode": self._mode,
                                "enable_partial": self._enable_partial,
                            }
                        )
                    )

                    reconnect_flag = asyncio.Event()

                    async def sender():
                        while self._running and not reconnect_flag.is_set():
                            sent_any = False
                            while not self._ctrl_q.empty():
                                cmd = self._ctrl_q.get_nowait()
                                if cmd.get("__reconnect__"):
                                    reconnect_flag.set()
                                    await ws.close()
                                    return
                                await ws.send(json.dumps(cmd))
                                sent_any = True
                            while not self._audio_q.empty():
                                frame = self._audio_q.get_nowait()
                                await ws.send(frame)
                                sent_any = True
                            if not sent_any:
                                await asyncio.sleep(0.01)

                    async def receiver():
                        async for raw in ws:
                            if not self._running:
                                break
                            if isinstance(raw, str):
                                try:
                                    data = json.loads(raw)
                                    self.subtitle_received.emit(data)
                                except json.JSONDecodeError:
                                    pass

                    send_task = asyncio.create_task(sender())
                    recv_task = asyncio.create_task(receiver())
                    done, pending = await asyncio.wait(
                        {send_task, recv_task},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    for t in pending:
                        t.cancel()
                    for t in done:
                        if not t.cancelled() and t.exception():
                            raise t.exception()
            except Exception as exc:
                if not self._running:
                    break
                logger.warning("WebSocket 连接断开: %s", exc)
                self.status_changed.emit(False, f"重连中 ({retry_s:.0f}s): {exc}")
                await asyncio.sleep(retry_s)
                retry_s = min(6.0, retry_s * 1.6)
