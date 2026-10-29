#!/usr/bin/env python3
"""Render real SettlementTrial checkpoints. This is not a Minecraft screen recorder.

Uses an already installed Pillow and, only with --encode, an existing local FFmpeg.
No downloads, network access, simulation, interpolation or invented events.
"""
from __future__ import annotations

import argparse
import copy
import csv
import hashlib
from html.parser import HTMLParser
from io import BytesIO
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import unittest

# Installed packages are read-only dependencies; never create their cache files.
sys.dont_write_bytecode = True
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
FORMAT = "genesis-settlement-trial-v1"
CAPTION = "Визуализация сохранённых снимков; не запись Minecraft"
WIDTH, HEIGHT = 1280, 720
MAX_SOURCE_BYTES = 32 * 1024 * 1024
PALETTE = ["#e8bc73", "#86d5aa", "#87bcea", "#e99ab7", "#c1a1ec", "#e5a47a",
           "#83cfcf", "#ccd887", "#b4bce8", "#e5c4a3", "#e1a9d5", "#99c9b1"]


def workspace_path(value: str | Path) -> Path:
    path = Path(value)
    path = (ROOT / path if not path.is_absolute() else path).resolve()
    if not path.is_relative_to(ROOT):
        raise ValueError("Source and output must remain inside the project workspace")
    return path


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def read_bounded(path: Path, limit: int) -> bytes:
    path = workspace_path(path)
    if path.stat().st_size > limit:
        raise ValueError(f"Input too large: {path.name}")
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise ValueError(f"Input grew beyond its limit: {path.name}")
    return data


def strict_json(text: str):
    def pairs(entries):
        result = {}
        for key, value in entries:
            if key in result:
                raise ValueError(f"Duplicate JSON field: {key}")
            result[key] = value
        return result

    def invalid_constant(value):
        raise ValueError(f"Nonfinite JSON value: {value}")

    return json.loads(text, object_pairs_hook=pairs, parse_constant=invalid_constant)


class DataScript(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.matches = 0
        self.collect = False
        self.parts = []

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag == "script" and values.get("id") == "genesis-data":
            self.matches += 1
            if values.get("type") != "application/json":
                raise ValueError("Observer data must be an application/json script")
            self.collect = True

    def handle_data(self, data):
        if self.collect:
            self.parts.append(data)

    def handle_endtag(self, tag):
        if tag == "script":
            self.collect = False


def extract_snapshots(html: str):
    parser = DataScript()
    parser.feed(html)
    parser.close()
    if parser.matches != 1 or parser.collect:
        raise ValueError("Expected exactly one complete genesis-data JSON script")
    snapshots = strict_json("".join(parser.parts))
    if not isinstance(snapshots, list) or not 1 <= len(snapshots) <= 32:
        raise ValueError("Expected 1..32 retained observer snapshots")
    return snapshots


def integer(value, label: str, low: int = 0, high: int = 10**12) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or not low <= value <= high:
        raise ValueError(f"Invalid {label}")
    return value


def finite(value, label: str, low: float, high: float) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or not low <= value <= high:
        raise ValueError(f"Invalid {label}")
    return float(value)


def validate_timeline(frames, summary, run):
    if summary.get("format") != FORMAT or run.get("format") != FORMAT:
        raise ValueError("Only SettlementTrial v1 output is supported")
    if summary.get("status") not in {"COMPLETED", "STOPPED", "EXTINCT"}:
        raise ValueError("Finish or stop the source run before rendering")
    if summary.get("conservation_verified") is not True or summary.get("minecraft_integration") is not False:
        raise ValueError("Expected a verified headless trial, not Minecraft gameplay data")
    if summary.get("seed") != run.get("seed") or summary.get("regime") != run.get("regime"):
        raise ValueError("Run configuration and summary disagree")
    if frames[0].get("tick") != run.get("start_tick") or run.get("start_tick") != summary.get("start_tick"):
        raise ValueError("Initial observer checkpoint does not match the run start")
    previous = -1
    condition = frames[0].get("condition")
    memory = frames[0].get("memory")
    checkpoint_every = integer(run.get("checkpoint_every"), "checkpoint interval", 1)
    gaps = []
    for frame in frames:
        tick = integer(frame.get("tick"), "checkpoint tick")
        if tick <= previous or frame.get("seed") != run.get("seed") or frame.get("condition") != condition or frame.get("memory") != memory:
            raise ValueError("Observer contains different scenarios or unordered checkpoints")
        if previous >= 0 and tick - previous > checkpoint_every:
            gaps.append({"after_tick": previous, "before_tick": tick})
        previous = tick
        if frame.get("dynamics", {}).get("regime") != run.get("regime"):
            raise ValueError("Observer regime disagrees with source configuration")
        people = frame.get("residents")
        if not isinstance(people, list) or not 1 <= len(people) <= 32:
            raise ValueError("Invalid observer population")
        ids = set()
        for person in people:
            person_id = integer(person.get("id"), "resident ID", 0, 31)
            if person_id in ids or not isinstance(person.get("alive"), bool):
                raise ValueError("Duplicate identity or invalid alive flag")
            ids.add(person_id)
            for axis in ("x", "z"):
                integer(person.get(axis), "resident coordinate", 0, 15)
            for need in ("health", "hunger", "thirst", "fatigue"):
                finite(person.get(need), need, 0, 1)
            for field, limit in (("relationships", 31), ("memory", 64), ("knowledge", 64), ("decisionTrace", 32)):
                values = person.get(field, [])
                if not isinstance(values, list) or len(values) > limit:
                    raise ValueError(f"Oversized {field}")
            for relation in person.get("relationships", []):
                finite(relation.get("trust"), "trust", -1, 1)
            for entry in person.get("memory", []):
                event = entry.get("event", {})
                integer(event.get("id"), "event ID")
                if integer(event.get("tick"), "event tick") > tick:
                    raise ValueError("Memory contains a future event")
            trace = person.get("decisionTrace", [])
            if trace:
                sequence, trace_tick = 0, -1
                for entry in trace:
                    current = integer(entry.get("sequence"), "decision sequence", 1)
                    at_tick = integer(entry.get("tick"), "decision tick", 0, tick)
                    if current <= sequence or at_tick < trace_tick:
                        raise ValueError("Unordered recorded decisions")
                    sequence, trace_tick = current, at_tick
        for person in people:
            for relation in person.get("relationships", []):
                if relation.get("other") not in ids:
                    raise ValueError("Relationship points to an unknown resident")
        patches = frame.get("worldPatches", [])
        if not isinstance(patches, list) or len(patches) > 64:
            raise ValueError("Oversized patch list")
        for patch in patches:
            if patch.get("resource") not in {"FOOD", "WATER"}:
                raise ValueError("Unsupported patch resource")
            for axis in ("x", "z"):
                integer(patch.get(axis), "patch coordinate", 0, 15)
            integer(patch.get("amount"), "patch stock")
        for metric in ("gifts", "trades", "refusals", "moves", "pressuredTransfers"):
            integer(frame.get("metrics", {}).get(metric), metric)
    last = frames[-1]
    if (last["tick"] != summary.get("tick") or len(last["residents"]) != summary.get("registered")
            or sum(person["alive"] for person in last["residents"]) != summary.get("alive")
            or last.get("lifecycle", {}).get("month") != summary.get("month")):
        raise ValueError("Final observer checkpoint does not match summary")
    if len(frames) != summary.get("observer_frames"):
        raise ValueError("Retained snapshot count does not match summary")
    return gaps


def saved_trace_view(entry):
    context = entry["context"]
    flat = {key: value for key, value in context.items() if key not in {"position", "needs", "inventory", "autonomy"}}
    flat.update(context["position"])
    flat.update(context["needs"])
    flat.update(context["inventory"])
    flat["autonomy"] = {("source" if key == "sourceId" else key): value for key, value in context["autonomy"].items()}
    return {**{key: entry[key] for key in ("sequence", "tick", "goal", "action", "reason")},
            "targetResident": entry["targetResidentId"], "targetPatch": entry["targetPatchId"],
            "proposal": entry["proposalId"], "context": flat}


def validate_final_checkpoint(frame, snapshot):
    if snapshot.get("format") != "genesis-social-experiment" or snapshot.get("schemaVersion") not in {4, 5}:
        raise ValueError("Expected a schema-4 or schema-5 social snapshot")
    state = snapshot["state"]
    if state.get("tick") != frame["tick"] or str(state.get("seed")) != frame["seed"]:
        raise ValueError("Observer does not match the saved checkpoint clock")
    actual = {person["id"]: person for person in state["residents"]}
    if set(actual) != {person["id"] for person in frame["residents"]}:
        raise ValueError("Observer population does not match the saved checkpoint")
    for person in frame["residents"]:
        source = actual[person["id"]]
        for need in ("health", "hunger", "thirst", "fatigue"):
            if person[need] != source[need]:
                raise ValueError("Observer needs do not match the saved checkpoint")
        if (person["x"] != source["position"]["x"] or person["z"] != source["position"]["z"]
                or person["alive"] != (source["health"] > 0)):
            raise ValueError("Observer position or life state differs from the saved checkpoint")
        relations = {str(relation["other"]): {key: relation[key] for key in ("trust", "gratitude", "updatedAt")}
                     for relation in person.get("relationships", [])}
        if relations != source["relationships"]["relationships"]:
            raise ValueError("Observer relationships do not match the saved checkpoint")
        if snapshot["schemaVersion"] == 5:
            saved = source["decisionTrace"]
            if (person.get("decisionTrace") != [saved_trace_view(entry) for entry in saved["entries"]]
                    or person.get("traceCapacity") != 32 or person.get("traceNextSequence") != saved["nextSequence"]):
                raise ValueError("Observer decision trace does not match the saved checkpoint")
    for key, value in frame["metrics"].items():
        if value != state["metrics"].get(key):
            raise ValueError("Observer interactions do not match the saved checkpoint")


def load_source(directory: Path):
    limits = {"observer.html": MAX_SOURCE_BYTES, "snapshot.json": 4 * 1024 * 1024,
              "summary.json": 64 * 1024, "run.json": 64 * 1024}
    raw = {name: read_bounded(directory / name, size) for name, size in limits.items()}
    summary = strict_json(raw["summary.json"].decode("utf-8-sig"))
    run = strict_json(raw["run.json"].decode("utf-8-sig"))
    if digest(raw["snapshot.json"]) != summary.get("snapshot_sha256"):
        raise ValueError("Snapshot SHA-256 does not match summary; source may be incomplete")
    frames = extract_snapshots(raw["observer.html"].decode("utf-8-sig"))
    gaps = validate_timeline(frames, summary, run)
    validate_final_checkpoint(frames[-1], strict_json(raw["snapshot.json"].decode("utf-8-sig")))
    # Refuse a mixture of generations if another process updated these files while they were read.
    for name, size in limits.items():
        if digest(read_bounded(directory / name, size)) != digest(raw[name]):
            raise ValueError("Source changed during reading; render a completed stable run")
    sources = {name: {"sha256": digest(data), "bytes": len(data)} for name, data in raw.items()}
    return frames, summary, run, gaps, sources


def sample_indices(count, maximum):
    if count <= maximum:
        return list(range(count))
    return sorted({round(index * (count - 1) / (maximum - 1)) for index in range(maximum)})


def observations(frame):
    events = {}
    for person in frame["residents"]:
        for entry in person.get("memory", []):
            event = entry["event"]
            prior = events.get(event["id"])
            if prior is not None and prior != event:
                raise ValueError("Conflicting event payloads in retained personal memories")
            events[event["id"]] = event
    return sorted(events.values(), key=lambda event: (event["tick"], event["id"]), reverse=True)


def statistics(frame):
    relations = [relation["trust"] for person in frame["residents"] for relation in person.get("relationships", [])]
    life = frame.get("lifecycle", {})
    return {"tick": frame["tick"], "month": life.get("month", 0), "registered": len(frame["residents"]),
            "alive": sum(person["alive"] for person in frame["residents"]),
            "births": sum(plan.get("status") == "BORN" for plan in life.get("plans", [])),
            "deaths": len(life.get("deaths", [])),
            "gifts": frame["metrics"]["gifts"], "trades": frame["metrics"]["trades"],
            "refusals": frame["metrics"]["refusals"], "pressured_transfers": frame["metrics"]["pressuredTransfers"],
            "directed_relationships": len(relations), "mean_recorded_trust": sum(relations) / len(relations) if relations else 0,
            "positive_relationships": sum(value > 0 for value in relations), "negative_relationships": sum(value < 0 for value in relations)}


def fonts():
    regular = Path(os.environ.get("WINDIR", "C:/Windows")) / "Fonts/segoeui.ttf"
    bold = regular.with_name("seguisb.ttf")
    if not regular.is_file() or not bold.is_file():
        raise ValueError("Existing Segoe UI fonts are required; no fonts will be installed")
    return {name: ImageFont.truetype(str(bold if name in {"title", "number", "section"} else regular), size)
            for name, size in {"title": 28, "number": 30, "section": 18, "body": 16, "small": 13, "tiny": 11}.items()}


def render_frame(frame, source_index, count, previous_visible_tick, label, summary, face):
    image = Image.new("RGB", (WIDTH, HEIGHT), "#0a111c")
    draw = ImageDraw.Draw(image)
    ink, muted = "#e6edf5", "#a2b2c7"

    def text(x, y, value, font="body", color=ink, width=None):
        value = str(value).replace("\n", " ")[:360]
        if width is not None:
            while value and draw.textlength(value, font=face[font]) > width:
                value = value[:-2] + "…" if len(value) > 2 else ""
        draw.text((x, y), value, fill=color, font=face[font])

    def box(rect):
        draw.rounded_rectangle(rect, radius=12, fill="#142132", outline="#26364a", width=1)

    stats = statistics(frame)
    text(32, 19, "GENESIS  /  СОЦИАЛЬНОЕ НАБЛЮДЕНИЕ", "title")
    text(34, 59, label, color="#e8bc73", width=1210)
    text(34, 90, f"Seed {frame['seed']} · {frame['dynamics']['regime']} · шаг {frame['tick']:,} · месяц {stats['month']}", "section")
    text(817, 26, f"Снимок {source_index + 1} / {count}", "section", width=420)
    text(817, 55, f"Длительность исходного запуска: {summary.get('wall_seconds', 0):.2f} с", "small")
    text(817, 78, "Правила и память; обучения весов не было", "small", muted)

    box((28, 132, 578, 656))
    text(48, 147, "Объективная карта · поле 16 × 16", "section")
    start_x, start_y, cell = 73, 184, 27
    for z in range(16):
        for x in range(16):
            draw.rectangle((start_x + x * cell, start_y + z * cell, start_x + (x + 1) * cell,
                            start_y + (z + 1) * cell), fill="#101c29", outline="#233246")
    for patch in frame.get("worldPatches", []):
        px, py = start_x + patch["x"] * cell, start_y + patch["z"] * cell
        color = "#3a9670" if patch.get("resource") == "FOOD" else "#397caa"
        if patch["amount"] == 0:
            color = "#344354"
        draw.rectangle((px + 3, py + 3, px + cell - 3, py + cell - 3), fill=color)
    groups = {}
    for person in frame["residents"]:
        groups.setdefault((person["x"], person["z"]), []).append(person)
    for (x, z), people in groups.items():
        alive = [person for person in people if person["alive"]]
        px, py = start_x + x * cell + cell // 2, start_y + z * cell + cell // 2
        if alive:
            color = PALETTE[alive[0]["id"] % len(PALETTE)]
            draw.ellipse((px - 9, py - 9, px + 9, py + 9), fill=color, outline="#f3f6ff", width=1)
            number = str(alive[0]["id"] + 1) if len(alive) == 1 else f"×{len(alive)}"
            bounds = draw.textbbox((0, 0), number, font=face["tiny"])
            draw.text((px - (bounds[2] - bounds[0]) / 2, py - 8), number, fill="#07111e", font=face["tiny"])
        else:
            draw.line((px - 5, py - 5, px + 5, py + 5), fill="#7e8999", width=2)
            draw.line((px + 5, py - 5, px - 5, py + 5), fill="#7e8999", width=2)
    text(48, 624, "Зелёный: пища · синий: вода · ×N: совпавшие позиции", "small", muted)

    box((596, 132, 1252, 230))
    for index, (value, name) in enumerate(((f"{stats['alive']}/{stats['registered']}", "живы / записей"),
                                         (stats["births"], "рождений"), (stats["gifts"], "передач еды/воды"),
                                         (stats["refusals"], "отказов"))):
        x = 616 + index * 156
        text(x, 147, value, "number", PALETTE[index])
        text(x, 190, name, "small", muted)

    box((596, 244, 914, 546))
    text(614, 256, "Доверие: выборка до 10 ID", "section")
    text(614, 282, "Строка → столбец; записи направлены", "small", muted)
    degree = {person["id"]: 0 for person in frame["residents"]}
    for person in frame["residents"]:
        for relation in person.get("relationships", []):
            degree[person["id"]] += 1
            degree[relation["other"]] += 1
    connected = sorted(frame["residents"], key=lambda person: (-degree[person["id"]], person["id"]))[:10]
    shown = sorted(connected, key=lambda person: person["id"])
    for row, person in enumerate(shown):
        known = {relation["other"]: relation["trust"] for relation in person.get("relationships", [])}
        text(620, 320 + row * 18, person["id"] + 1, "tiny", muted)
        for column, target in enumerate(shown):
            if row == 0:
                text(644 + column * 23, 302, target["id"] + 1, "tiny", muted)
            trust = known.get(target["id"], 0)
            color = (int(42 + 30 * max(-trust, 0)), int(48 + 134 * max(trust, 0)), int(62 + 40 * max(trust, 0)))
            if row == column:
                color = "#0d1724"
            draw.rectangle((642 + column * 23, 322 + row * 18, 661 + column * 23, 336 + row * 18), fill=color)
    text(614, 510, "Зелёный: доверие · красный: недоверие", "small", muted)

    box((928, 244, 1252, 546))
    text(946, 256, "Факты текущего снимка", "section")
    lines = [f"Смертей: {stats['deaths']}", f"Обменов: {stats['trades']}",
             f"Передач под давлением: {stats['pressured_transfers']}",
             f"Направленных отношений: {stats['directed_relationships']}",
             f"Среднее записанное доверие: {stats['mean_recorded_trust']:.3f}"]
    for index, line in enumerate(lines):
        text(946, 289 + index * 25, line, "small", width=290)
    text(946, 427, "Действия первых трёх жителей", "small", "#e8bc73")
    for index, person in enumerate(sorted(frame["residents"], key=lambda person: person["id"])[:3]):
        action = person.get("lastAction", "не записано") if person["alive"] else "DECEASED"
        text(946, 448 + index * 30, f"#{person['id'] + 1}: {action}", "small", width=288)
        text(946, 463 + index * 30, f"Голод {person['hunger']:.0%} · жажда {person['thirst']:.0%} · здоровье {person['health']:.0%}", "tiny", muted)

    box((596, 560, 1252, 656))
    text(614, 570, "Сохранённые социальные события · история ограничена", "small", "#e8bc73")
    events = [event for event in observations(frame) if event["kind"] not in {"GATHER", "CONSUME"}]
    for index, event in enumerate(events[:2]):
        target = f" → #{event['target'] + 1}" if event.get("target", -1) >= 0 else ""
        text(614, 594 + index * 23,
             f"t={event['tick']}  #{event['actor'] + 1}{target}  {event['kind']} · еда {event.get('food', 0)}, вода {event.get('water', 0)}",
             "small", width=616)
    if not events:
        text(614, 598, "Социальных событий в сохранённой памяти нет.", "small", muted)
    draw.rectangle((0, 672, WIDTH, HEIGHT), fill="#283323")
    text(30, 679, CAPTION, "section", "#d9e7a6")
    text(30, 704, f"Показанные шаги: {previous_visible_tick} → {frame['tick']}. Между снимками движение не восстанавливалось. Данные — в исходном каталоге.", "tiny", muted)
    return image


def existing_ffmpeg(value):
    path = Path(value) if value else Path(os.environ.get("LOCALAPPDATA", "")) / "ms-playwright/ffmpeg-1011/ffmpeg-win64.exe"
    path = path.resolve()
    if not path.is_file():
        raise ValueError("No existing FFmpeg found; install/download is never performed")
    return path


def make_recording(args):
    source, output = workspace_path(args.source), workspace_path(args.out)
    if output.exists():
        raise ValueError("Output already exists; choose a new directory to preserve previous artifacts")
    if not 2 <= args.max_frames <= 32 or not 1 <= args.hold_seconds <= 5:
        raise ValueError("Use 2..32 frames and 1..5 seconds per static snapshot")
    if not args.label.strip() or len(args.label) > 180:
        raise ValueError("Supply an accurate source label of 1..180 characters")
    frames, summary, run, gaps, sources = load_source(source)
    if summary.get("neural_network") is not False:
        raise ValueError("This renderer's no-weight-training caption requires a rule-only source")
    indices = sample_indices(len(frames), args.max_frames)
    face = fonts()
    encoder = existing_ffmpeg(args.ffmpeg) if args.encode else None
    # Validate retained accounts before making any output file.
    for frame in frames:
        observations(frame)
    output.mkdir(parents=True, exist_ok=False)
    frame_dir = output / "frames"
    frame_dir.mkdir()
    manifest = {"format": "genesis-social-recording-v1", "kind": "static_saved_snapshot_visualization",
                "caption": CAPTION, "source_label": args.label, "source_directory": source.relative_to(ROOT).as_posix(),
                "sources": sources, "script_sha256": digest(Path(__file__).read_bytes()),
                "source_status": summary["status"], "seed": summary["seed"], "regime": summary["regime"],
                "source_wall_seconds": summary.get("wall_seconds"), "source_ticks": [frames[0]["tick"], frames[-1]["tick"]],
                "source_snapshot_count": len(frames), "source_checkpoint_gaps": gaps,
                "frame_indices": indices, "rendered_ticks": [frames[index]["tick"] for index in indices],
                "seconds_per_static_snapshot": args.hold_seconds, "width": WIDTH, "height": HEIGHT,
                "fps_if_encoded": 30, "encoding_threads": 2, "video": None,
                "limitations": ["Not a Minecraft gameplay recording.", "Discrete retained checkpoints; no reconstructed movement between them.",
                                "Event and knowledge histories are bounded retained accounts, not a complete event stream.",
                                "Displayed resident labels are one-based; source resident IDs are zero-based.",
                                "Source uses rules and memory updates, with no neural weight training."], "frames": []}
    for number, source_index in enumerate(indices):
        previous_tick = frames[indices[max(0, number - 1)]]["tick"]
        image = render_frame(frames[source_index], source_index, len(frames), previous_tick, args.label, summary, face)
        target = frame_dir / f"frame{number:04d}.png"
        image.save(target, format="PNG", optimize=False)
        image.close()
        data = target.read_bytes()
        manifest["frames"].append({"path": target.relative_to(output).as_posix(), "sha256": digest(data), "bytes": len(data),
                                   "source_index": source_index, "tick": frames[source_index]["tick"]})
    rows = [statistics(frame) for frame in frames]
    with (output / "timeline.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    manifest_path = output / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if encoder is not None:
        target = output / "social-observer.webm"
        # The installed minimal build has image2pipe + MJPEG decoding, but no image2 or PNG decoder.
        # Keep original PNGs and pipe a bounded high-quality JPEG representation for encoding.
        png_paths = [frame_dir / f"frame{number:04d}.png" for number in range(len(indices))]
        if sum(path.stat().st_size for path in png_paths) > 32 * 1024 * 1024:
            raise ValueError("PNG stream exceeds its 32 MiB encoding input bound")
        jpeg_parts = []
        jpeg_size = 0
        for path in png_paths:
            with Image.open(path) as source_image:
                buffer = BytesIO()
                source_image.save(buffer, format="JPEG", quality=95, subsampling=0)
                part = buffer.getvalue()
            jpeg_size += len(part)
            if jpeg_size > 32 * 1024 * 1024:
                raise ValueError("JPEG stream exceeds its 32 MiB encoding input bound")
            jpeg_parts.append(part)
        jpeg_stream = b"".join(jpeg_parts)
        manifest["encoding_input"] = {"codec": "MJPEG", "jpeg_quality": 95, "chroma_subsampling": 0,
                                      "bytes": len(jpeg_stream), "sha256": digest(jpeg_stream)}
        command = [str(encoder), "-hide_banner", "-n", "-f", "image2pipe", "-framerate", f"1/{args.hold_seconds}",
                   "-c:v", "mjpeg", "-i", "pipe:0", "-c:v", "libvpx", "-b:v", "900k", "-r", "30",
                   "-pix_fmt", "yuv420p", "-threads", "2", "-an", "-fs", "33554432", str(target)]
        with (output / "encoding.log").open("w", encoding="utf-8") as log:
            result = subprocess.run(command, cwd=ROOT, input=jpeg_stream, stdout=log, stderr=log,
                                    timeout=180, check=False, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if result.returncode != 0 or not target.is_file() or target.stat().st_size == 0:
            raise ValueError("Encoding failed; see encoding.log. PNGs and manifest remain for inspection")
        probe = subprocess.run([str(encoder), "-hide_banner", "-i", str(target)], cwd=ROOT, stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=15, check=False,
                               creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        metadata = probe.stdout.decode("utf-8", errors="replace")
        with (output / "encoding.log").open("a", encoding="utf-8") as log:
            log.write("\nOUTPUT METADATA CHECK\n" + metadata)
        duration = re.search(r"Duration: (\d+):(\d+):(\d+\.\d+)", metadata)
        if duration is None:
            raise ValueError("Encoded video duration could not be verified")
        seconds = int(duration[1]) * 3600 + int(duration[2]) * 60 + float(duration[3])
        if abs(seconds - len(indices) * args.hold_seconds) > 0.15 or f"{WIDTH}x{HEIGHT}" not in metadata:
            raise ValueError("Encoded video was truncated or has unexpected dimensions")
        data = target.read_bytes()
        manifest["video"] = {"path": target.name, "bytes": len(data), "sha256": digest(data),
                             "encoder_sha256": digest(encoder.read_bytes()), "codec": "VP8", "container": "WebM",
                             "expected_seconds": len(indices) * args.hold_seconds, "verified_seconds": seconds}
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"output": output.relative_to(ROOT).as_posix(), "frames": len(indices),
                      "ticks": manifest["source_ticks"], "video": manifest["video"]}, ensure_ascii=False))


class ValidationTests(unittest.TestCase):
    def fixture(self):
        person = {"id": 0, "alive": True, "x": 1, "z": 1, "health": 1.0, "hunger": 0.1, "thirst": 0.1,
                  "fatigue": 0.0, "memory": [], "knowledge": [], "relationships": []}
        frame = {"tick": 0, "seed": "1", "condition": "ABUNDANT", "memory": True, "residents": [person],
                 "dynamics": {"regime": "NORMAL"}, "lifecycle": {"month": 0}, "worldPatches": [],
                 "metrics": {key: 0 for key in ("gifts", "trades", "refusals", "moves", "pressuredTransfers")}}
        last = copy.deepcopy(frame)
        last["tick"], last["lifecycle"]["month"] = 100, 5
        summary = {"format": FORMAT, "status": "COMPLETED", "conservation_verified": True, "minecraft_integration": False,
                   "seed": "1", "regime": "NORMAL", "start_tick": 0, "tick": 100, "month": 5,
                   "registered": 1, "alive": 1, "observer_frames": 2}
        run = {"format": FORMAT, "seed": "1", "regime": "NORMAL", "start_tick": 0, "checkpoint_every": 100}
        return [frame, last], summary, run

    def test_valid_same_world_timeline(self):
        self.assertEqual([], validate_timeline(*self.fixture()))

    def test_summary_mismatch_rejected(self):
        frames, summary, run = self.fixture()
        summary["tick"] = 101
        with self.assertRaisesRegex(ValueError, "Final observer"):
            validate_timeline(frames, summary, run)

    def test_mixed_scenarios_rejected(self):
        frames, summary, run = self.fixture()
        frames[1]["seed"] = "2"
        with self.assertRaisesRegex(ValueError, "different scenarios"):
            validate_timeline(frames, summary, run)

    def test_future_memory_rejected(self):
        frames, summary, run = self.fixture()
        frames[1]["residents"][0]["memory"] = [{"event": {"id": 1, "tick": 101}}]
        with self.assertRaisesRegex(ValueError, "future event"):
            validate_timeline(frames, summary, run)

    def test_unfinished_run_rejected(self):
        frames, summary, run = self.fixture()
        summary["status"] = "RUNNING"
        with self.assertRaisesRegex(ValueError, "Finish or stop"):
            validate_timeline(frames, summary, run)

    def test_malformed_or_duplicate_data_rejected(self):
        for html in ("<html></html>", '<script id="genesis-data" type="application/json">no json</script>',
                     '<script id="genesis-data" type="application/json">[]</script>' * 2):
            with self.assertRaises(ValueError):
                extract_snapshots(html)

    def test_nonfinite_and_duplicate_json_rejected(self):
        for value in ('{"x":NaN}', '{"x":1,"x":2}'):
            with self.assertRaises(ValueError):
                strict_json(value)

    def test_sparse_checkpoints_are_disclosed(self):
        frames, summary, run = self.fixture()
        run["checkpoint_every"] = 20
        self.assertEqual([{"after_tick": 0, "before_tick": 100}], validate_timeline(frames, summary, run))

    def test_sampling_keeps_first_and_last(self):
        self.assertEqual([0, 10, 20], sample_indices(21, 3))

    def test_observer_tampering_against_checkpoint_rejected(self):
        frames, _, _ = self.fixture()
        person = frames[-1]["residents"][0]
        actual = {key: person[key] for key in ("id", "health", "hunger", "thirst", "fatigue")}
        actual.update({"position": {"x": 1, "z": 1}, "relationships": {"relationships": {}}})
        checkpoint = {"format": "genesis-social-experiment", "schemaVersion": 4,
                      "state": {"tick": 100, "seed": 1, "residents": [actual], "metrics": frames[-1]["metrics"]}}
        validate_final_checkpoint(frames[-1], checkpoint)
        person["x"] = 2
        with self.assertRaisesRegex(ValueError, "position"):
            validate_final_checkpoint(frames[-1], checkpoint)

    def test_schema_five_trace_is_compared_to_saved_evidence(self):
        frames, _, _ = self.fixture()
        person = frames[-1]["residents"][0]
        actual = {key: person[key] for key in ("id", "health", "hunger", "thirst", "fatigue")}
        actual.update({"position": {"x": 1, "z": 1}, "relationships": {"relationships": {}}})
        actual["decisionTrace"] = {"nextSequence": 1, "entries": []}
        person.update({"decisionTrace": [], "traceNextSequence": 1, "traceCapacity": 32})
        checkpoint = {"format": "genesis-social-experiment", "schemaVersion": 5,
                      "state": {"tick": 100, "seed": 1, "residents": [actual], "metrics": frames[-1]["metrics"]}}
        validate_final_checkpoint(frames[-1], checkpoint)
        person["traceNextSequence"] = 2
        with self.assertRaisesRegex(ValueError, "decision trace"):
            validate_final_checkpoint(frames[-1], checkpoint)

    def test_future_decision_is_rejected(self):
        frames, summary, run = self.fixture()
        frames[1]["residents"][0]["decisionTrace"] = [{"sequence": 1, "tick": 101}]
        with self.assertRaisesRegex(ValueError, "decision tick"):
            validate_timeline(frames, summary, run)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source")
    parser.add_argument("--out")
    parser.add_argument("--label")
    parser.add_argument("--max-frames", type=int, default=32)
    parser.add_argument("--hold-seconds", type=int, default=3)
    parser.add_argument("--encode", action="store_true", help="Encode WebM with an existing local FFmpeg")
    parser.add_argument("--ffmpeg", help="Optional existing FFmpeg executable; never downloaded")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(ValidationTests))
        return 0 if result.wasSuccessful() else 1
    if not args.source or not args.out or not args.label:
        parser.error("--source, --out and an accurate --label are required")
    try:
        make_recording(args)
    except (ValueError, OSError, KeyError, TypeError, subprocess.TimeoutExpired) as error:
        print(f"Recording failed: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
