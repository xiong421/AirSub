"""自动下载最新版 llama.cpp Windows Vulkan x64 运行时到 server/bin/（支持国内下载镜像兜底）。"""
from __future__ import annotations

import os
import re
import zipfile
from pathlib import Path

import httpx


def _get_with_fallback(url: str, headers: dict, timeout: float = 30.0) -> httpx.Response:
    proxies = [url]
    if url.startswith("https://github.com/"):
        custom_prefix = os.environ.get("GH_PROXY", "").strip()
        if custom_prefix:
            proxies.insert(0, custom_prefix.rstrip("/") + "/" + url)
        proxies.append("https://ghfast.top/" + url)
    last_err = None
    for u in proxies:
        try:
            r = httpx.get(u, headers=headers, follow_redirects=True, timeout=timeout)
            r.raise_for_status()
            return r
        except Exception as exc:
            last_err = exc
    raise RuntimeError(f"下载请求失败: {last_err}")


def main() -> None:
    bin_dir = Path(__file__).resolve().parent.parent / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    server_exe = bin_dir / "llama-server.exe"
    if server_exe.exists():
        print(f"[llama-server] 已存在: {server_exe}")
        return

    print("[llama-server] 正在解析 llama.cpp 最新 Windows Vulkan 发布版...")
    headers = {"User-Agent": "AirSub-Setup"}
    r = _get_with_fallback("https://github.com/ggml-org/llama.cpp/releases", headers=headers)
    tags = re.findall(r"/ggml-org/llama\.cpp/releases/tag/(b\d+)", r.text)
    if not tags:
        raise RuntimeError("未在 llama.cpp releases 页面找到 bXXXX 版本标签")
    tag = tags[0]
    print(f"[llama-server] 最新版本标签: {tag}")

    exp = _get_with_fallback(
        f"https://github.com/ggml-org/llama.cpp/releases/expanded_assets/{tag}",
        headers=headers,
    )
    matches = re.findall(
        r'href="(/ggml-org/llama\.cpp/releases/download/[^"]+win-vulkan-x64\.zip)"',
        exp.text,
    )
    if not matches:
        raise RuntimeError(f"未在 {tag} 找到 win-vulkan-x64.zip 资源")

    raw_url = "https://github.com" + matches[0]
    candidates = [raw_url, "https://ghfast.top/" + raw_url]
    custom_prefix = os.environ.get("GH_PROXY", "").strip()
    if custom_prefix:
        candidates.insert(0, custom_prefix.rstrip("/") + "/" + raw_url)

    zip_path = bin_dir / "llama-win-vulkan-x64.zip"
    downloaded = False
    last_err = None
    for url in candidates:
        try:
            print(f"[llama-server] 正在下载: {url}")
            with httpx.stream("GET", url, headers=headers, follow_redirects=True, timeout=180) as resp:
                resp.raise_for_status()
                total = int(resp.headers.get("content-length", 0))
                done = 0
                with zip_path.open("wb") as f:
                    for chunk in resp.iter_bytes(chunk_size=1024 * 256):
                        f.write(chunk)
                        done += len(chunk)
            print(f"[llama-server] 下载完成: {done / 1048576:.1f} MB (expected {total / 1048576:.1f} MB)")
            downloaded = True
            break
        except Exception as exc:
            last_err = exc
            print(f"[llama-server] 该源失败，尝试备用源: {exc}")

    if not downloaded:
        raise RuntimeError(f"所有源均下载失败: {last_err}")

    print(f"[llama-server] 正在解压到 {bin_dir} ...")
    with zipfile.ZipFile(zip_path, "r") as zf:
        for member in zf.infolist():
            name = Path(member.filename).name
            if not name:
                continue
            if name.lower().endswith(".dll") or name.lower() in (
                "llama-server.exe",
                "llama-cli.exe",
                "llama-bench.exe",
            ):
                target = bin_dir / name
                with zf.open(member, "r") as src, target.open("wb") as dst:
                    dst.write(src.read())

    zip_path.unlink(missing_ok=True)
    if not server_exe.exists():
        raise RuntimeError("解压后未找到 llama-server.exe")
    print(f"[llama-server] 部署完成: {server_exe}")


if __name__ == "__main__":
    main()
