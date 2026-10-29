#!/usr/bin/env python3
"""Package genuine Minecraft F2 PNGs as a clearly labelled sparse-frame viewer.

No screenshots are generated, retouched, interpolated or captured by this script.
It only copies existing workspace PNGs and records their original names and hashes.
"""
from __future__ import annotations

import argparse
from datetime import datetime
import hashlib
import html
import json
from pathlib import Path
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[1]
NAME = re.compile(r"(\d{4}-\d{2}-\d{2}_\d{2}\.\d{2}\.\d{2})(?:_\d+)?\.png\Z")
MAX_FRAMES = 180
MAX_BYTES = 128 * 1024 * 1024


def workspace_path(value: str) -> Path:
    path = (ROOT / value).resolve()
    if not path.is_relative_to(ROOT):
        raise ValueError("All input and output paths must stay inside the project")
    return path


def capture_time(name: str) -> datetime:
    match = NAME.fullmatch(name)
    if not match:
        raise ValueError(f"Not a native Minecraft screenshot filename: {name}")
    return datetime.strptime(match.group(1), "%Y-%m-%d_%H.%M.%S")


def png_size(data: bytes) -> tuple[int, int]:
    if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
        raise ValueError("Input is not a PNG with an IHDR header")
    width, height = struct.unpack(">II", data[16:24])
    if not 1 <= width <= 8192 or not 1 <= height <= 8192:
        raise ValueError("Screenshot dimensions exceed the viewer limit")
    return width, height


def package(args: argparse.Namespace) -> dict:
    source, output = workspace_path(args.source), workspace_path(args.out)
    if not source.is_dir() or output.exists():
        raise ValueError("Source must be a directory; output must be a new directory")
    start, end = capture_time(args.first), capture_time(args.last)
    if start > end or not args.label.strip() or len(args.label) > 180:
        raise ValueError("Provide an ordered time range and a label of 1..180 characters")
    if not -12 <= args.utc_offset_hours <= 14:
        raise ValueError("UTC offset is outside the supported range")
    selected = []
    for path in source.iterdir():
        if path.is_file() and NAME.fullmatch(path.name) and start <= capture_time(path.name) <= end:
            checked = workspace_path(str(path))
            selected.append(checked)
    selected.sort(key=lambda path: (capture_time(path.name), path.name))
    if not 2 <= len(selected) <= MAX_FRAMES:
        raise ValueError(f"Select 2..{MAX_FRAMES} existing native screenshots")
    if sum(path.stat().st_size for path in selected) > MAX_BYTES:
        raise ValueError("Selected PNGs exceed the 128 MiB bound")
    manifest = {
        "format": "genesis-native-screenshot-viewer-v1",
        "kind": "sparse_actual_minecraft_f2_frames",
        "label": args.label,
        "source_directory": source.relative_to(ROOT).as_posix(),
        "local_capture_utc_offset_hours": args.utc_offset_hours,
        "timing_source": "native screenshot filenames; not a server tick clock",
        "display_seconds_per_frame": 2,
        "continuous_gameplay_recording": False,
        "interpolated_frames": False,
        "script_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "limitations": [
            "Only manually retained F2 screenshots are shown; activity between them was not recorded.",
            "Capture intervals vary. Playback holds each retained image for two seconds.",
            "Images are copied byte for byte; the HTML scales their display without editing them.",
            "Screenshots alone do not establish resource balance, survival duration or performance.",
        ],
        "frames": [],
    }
    # Verify every selected source before creating the artifact directory.
    parts, byte_count = [], 0
    for number, path in enumerate(selected):
        data = path.read_bytes()
        byte_count += len(data)
        if byte_count > MAX_BYTES:
            raise ValueError("Inputs grew beyond the 128 MiB bound")
        width, height = png_size(data)
        name = f"frames/{number:04d}-{path.name}"
        manifest["frames"].append({
            "path": name, "source_name": path.name,
            "captured_local": capture_time(path.name).isoformat(),
            "seconds_since_first_capture": (capture_time(path.name) - capture_time(selected[0].name)).total_seconds(),
            "sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data),
            "width": width, "height": height,
        })
        parts.append(data)
    output.mkdir(parents=True, exist_ok=False)
    (output / "frames").mkdir()
    for frame, data in zip(manifest["frames"], parts):
        with (output / frame["path"]).open("xb") as stream:
            stream.write(data)
    with (output / "manifest.json").open("x", encoding="utf-8") as stream:
        json.dump(manifest, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    embedded = json.dumps(manifest, ensure_ascii=False).replace("<", "\\u003c")
    title = html.escape(args.label)
    page = """<!doctype html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>__TITLE__ — реальные кадры Minecraft</title>
<style>body{margin:0;background:#111817;color:#e9eee9;font:16px system-ui}
main{max-width:1280px;margin:auto;padding:24px}h1{font-size:24px}p{line-height:1.55}
img{display:block;width:100%;height:auto;background:#080c0b;max-height:75vh;object-fit:contain}
.controls{display:flex;align-items:center;gap:16px;flex-wrap:wrap;margin:16px 0}
input{flex:1;min-width:180px}button{padding:10px 16px;font:inherit;cursor:pointer}
a{color:#9fdbbc}#caption{font-variant-numeric:tabular-nums}.note{color:#bdc9c0}</style>
<main><h1>__TITLE__</h1>
<p>Настоящие F2-кадры Minecraft с пропусками между снимками. Это последовательность
сохранённых изображений, а не непрерывная видеозапись. Движение между кадрами не восстановлено.</p>
<img id="frame" alt="Сохранённый кадр Minecraft">
<div class="controls"><button id="play">Показать по порядку</button>
<input id="position" aria-label="Номер кадра" type="range" min="0" value="0">
<a id="original" target="_blank" rel="noopener">Исходный PNG</a></div>
<p id="caption"></p><p class="note">Каждый снимок показывается 2 секунды независимо от реального
интервала съёмки. Время взято из имени PNG. Проверка поведения и количества ресурсов — в журнале опыта.</p>
<p><a href="manifest.json">Имена файлов, интервалы и SHA-256</a></p></main>
<script id="data" type="application/json">__DATA__</script><script>
'use strict';const data=JSON.parse(document.getElementById('data').textContent);
const slider=document.getElementById('position'),frame=document.getElementById('frame');
const button=document.getElementById('play');let timer=null;
slider.max=data.frames.length-1;
function show(){const n=Number(slider.value),f=data.frames[n];frame.src=f.path;
document.getElementById('original').href=f.path;
const gap=n?f.seconds_since_first_capture-data.frames[n-1].seconds_since_first_capture:0;
document.getElementById('caption').textContent=`Кадр ${n+1}/${data.frames.length} · ${f.captured_local.replace('T',' ')} (UTC${data.local_capture_utc_offset_hours>=0?'+':''}${data.local_capture_utc_offset_hours}) · интервал от предыдущего: ${gap} с`;}
function stop(){clearInterval(timer);timer=null;button.textContent='Показать по порядку';}
slider.addEventListener('input',()=>{stop();show();});
button.addEventListener('click',()=>{if(timer){stop();return;}if(Number(slider.value)>=data.frames.length-1)slider.value=0;
show();button.textContent='Остановить';timer=setInterval(()=>{if(Number(slider.value)>=data.frames.length-1){stop();return;}
slider.value=Number(slider.value)+1;show();},2000);});show();
</script></html>""".replace("__TITLE__", title).replace("__DATA__", embedded)
    with (output / "index.html").open("x", encoding="utf-8") as stream:
        stream.write(page)
    return {"output": output.relative_to(ROOT).as_posix(), "frames": len(parts), "source_bytes": byte_count}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--first", required=True, help="Inclusive native PNG filename timestamp")
    parser.add_argument("--last", required=True, help="Inclusive native PNG filename timestamp")
    parser.add_argument("--label", required=True)
    parser.add_argument("--utc-offset-hours", type=int, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(package(args), ensure_ascii=False))
        return 0
    except (OSError, ValueError, TypeError) as error:
        print(f"Frame packaging failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
