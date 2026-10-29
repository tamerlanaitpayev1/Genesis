#!/usr/bin/env python3
"""Build a local, offline viewer of CLOSED physical-recorder statistics.

No simulation, Minecraft image generation, network calls or replay is performed.
Requires the project's independent auditor to accept the exact source artifacts.
"""
from __future__ import annotations

import argparse
import hashlib
import html
import importlib.util
import json
from pathlib import Path
import sys

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[1]
MAX_VIEWER_ROWS = 10_000
MAX_PAYLOAD_BYTES = 12 * 1024 * 1024


def load_auditor():
    source = ROOT / 'scripts/audit-physical-experiment.py'
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    spec = importlib.util.spec_from_file_location('genesis_physical_auditor', source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    if hashlib.sha256(source.read_bytes()).hexdigest() != digest:
        raise ValueError('Auditor source changed while loading')
    module.loaded_source_sha256 = digest
    return module


def safe_json(value):
    # A JSON script element is raw text: escape '<' even when labels came from local logs.
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(',', ':')).replace('<', '\\u003c').replace('&', '\\u0026')


def verified_read(source, artifact):
    path = source / artifact['path']
    with path.open('rb') as stream:
        data = stream.read(artifact['bytes'] + 1)
    if len(data) != artifact['bytes'] or hashlib.sha256(data).hexdigest() != artifact['sha256']:
        raise ValueError('Artifact changed after audit: ' + artifact['path'])
    return data


def prepare(source, label, auditor):
    if not label.strip() or len(label) > 180:
        raise ValueError('Label must contain 1..180 characters')
    report = auditor.audit_directory(source)
    if report['status'] != 'CONSISTENT_RECORDED_EVIDENCE':
        raise ValueError('Only finalized, consistent recordings can be viewed: ' + '; '.join(report['errors']))
    artifacts = {entry['path']: entry for entry in report['artifacts']}
    rows = auditor.csv_rows(verified_read(source, artifacts['metrics.csv']))
    if not 1 <= len(rows) <= MAX_VIEWER_ROWS:
        raise ValueError(f'Viewer requires 1..{MAX_VIEWER_ROWS} recorded rows; no hidden downsampling is performed')
    events = list(auditor.ndjson(verified_read(source, artifacts['events.ndjson']), 'events.ndjson'))
    # Audit metadata is copied verbatim, and the whole report retains its stated evidence limits.
    metadata = auditor.parse_json(verified_read(source, artifacts['metadata.json']), 'metadata.json')
    payload = dict(format='genesis-physical-statistics-viewer-v1', label=label,
                   kind='Recorded Minecraft statistics, not gameplay video, reconstructed motion or replay',
                   metadata=metadata, audit=report, samples=rows, events=events)
    encoded = safe_json(payload)
    if len(encoded.encode('utf-8')) > MAX_PAYLOAD_BYTES:
        raise ValueError('Viewer data exceeds the 12 MiB limit')
    return payload, encoded


def page(label, encoded):
    before, after = TEMPLATE.split('@@DATA@@', 1)
    return before.replace('@@TITLE@@', html.escape(label)) + encoded + after


TEMPLATE = '''<!doctype html>
<html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'none'; img-src 'none'; base-uri 'none'">
<title>@@TITLE@@ — статистика Genesis</title>
<style>
:root{color-scheme:dark;font:16px/1.5 system-ui,sans-serif;background:#10171e;color:#e3eaf0}
body{max-width:1100px;margin:auto;padding:24px}h1{font-size:1.8rem;margin-bottom:.4em}h2{font-size:1.2rem;margin-top:1.8em}
.note{border-left:4px solid #d3a762;background:#1b2733;padding:12px 16px}.muted{color:#b7c4cf}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:12px;margin:18px 0}
.card{padding:14px;background:#1c2935;border-radius:8px}.value{font-size:1.6rem;font-weight:650}button,input{font:inherit}button{padding:6px 14px;background:#263d4e;color:#edf5fa;border:1px solid #7894a9;border-radius:5px;cursor:pointer}button:disabled{opacity:.4;cursor:default}
input[type=range]{width:100%;accent-color:#8dd3bd}table{border-collapse:collapse;width:100%}td,th{text-align:left;border-bottom:1px solid #344756;padding:8px;overflow-wrap:anywhere}th{color:#a6d8cd}pre{white-space:pre-wrap;overflow-wrap:anywhere;padding:12px;background:#18242f;font-size:.85rem}li{margin:6px 0}.scroll{overflow-x:auto}.state{font-weight:700;color:#aad9cc}a{color:#a4d5ff}
</style>
<h1>@@TITLE@@</h1>
<p class="note">Сохранённая статистика физического Minecraft. Это <strong>не видеозапись игры</strong> и не воспроизведение симуляции. Ползунок выбирает реальные строки журнала; движение между ними не восстанавливается.</p>
<p id="outcome" class="state"></p><p id="conditions" class="muted"></p>
<div id="summary" class="grid"></div>
<label for="sample">Выбор измерения — <span id="selection"></span></label>
<input id="sample" type="range" min="0" value="0" aria-label="Выбрать сохранённое измерение">
<p><button id="first">Первое</button> <button id="previous">←</button> <button id="next">→</button> <button id="last">Последнее</button></p>
<div id="metrics" class="grid"></div>
<p class="note">Средние здоровье, голод, жажда и усталость рассчитаны только по живым. Рост среднего после смерти жителей не означает исцеления. «Построено» — сохранённые записи размещения, не независимая проверка целости блоков мира.</p>
<h2>Записанные события к выбранному измерению</h2>
<p id="event-count" class="muted"></p><ol id="events"></ol>
<h2>Покрытие и ограничения проверки</h2><ul id="limits"></ul>
<details><summary>Итог независимой проверки и наблюдаемая нагрузка</summary><pre id="audit"></pre></details>
<details><summary>Исходные условия записи</summary><pre id="metadata"></pre></details>
<p class="muted">Страница работает локально и не обращается к сети. Идентификаторы и SHA-256 исходных файлов сохранены в manifest.json. Проверка журнала не заменяет сверку настоящей бочки или чанков.</p>
<script id="recording" type="application/json">@@DATA@@</script>
<script>
'use strict';
const data=JSON.parse(document.getElementById('recording').textContent), audit=data.audit, rows=data.samples;
const el=id=>document.getElementById(id), fmt=(v,d=2)=>Number(v).toLocaleString('ru-RU',{maximumFractionDigits:d});
function card(parent,label,value){const box=document.createElement('div');box.className='card';const a=document.createElement('div');a.textContent=label;const b=document.createElement('div');b.className='value';b.textContent=value;box.append(a,b);parent.append(box)}
el('outcome').textContent='Исход записи: '+audit.outcome+' · проверка: '+audit.status;
const initial=audit.initialNeeds;el('conditions').textContent='Начало UTC: '+data.metadata.startedUtc+' · seed: '+data.metadata.worldSeed+' · профиль потребностей: '+(initial?initial.profile+' v'+initial.version:'не записан');
card(el('summary'),'Активные тики',fmt(audit.activeTicks,0)+' / '+fmt(audit.requestedActiveTicks,0));
card(el('summary'),'Реальное время записи',fmt(audit.elapsedWallSeconds/60)+' мин');
card(el('summary'),'Сохранённые измерения',fmt(rows.length,0));
card(el('summary'),'События / пропуски истории',fmt(audit.historyEvents,0)+' / '+fmt(audit.historyGaps,0));
for(const text of [...(audit.warnings||[]),...(audit.notVerified||[])]){const li=document.createElement('li');li.textContent=text;el('limits').append(li)}
el('audit').textContent=JSON.stringify(audit,null,2);el('metadata').textContent=JSON.stringify(data.metadata,null,2);
el('sample').max=rows.length-1;el('sample').value=rows.length-1;
function render(){const i=Number(el('sample').value), r=rows[i];el('selection').textContent=(i+1)+' / '+rows.length+' · t = '+r.tick+' · '+fmt(r.elapsed_wall_seconds/60)+' мин от начала записи';const metrics=el('metrics');metrics.replaceChildren();
card(metrics,'Живы / зарегистрированы',r.alive+' / '+r.registered);card(metrics,'Дети среди живых',String(r.children));
card(metrics,'Среднее здоровье живых',fmt(r.mean_health));card(metrics,'Средний голод живых',fmt(r.mean_hunger));card(metrics,'Средняя жажда живых',fmt(r.mean_thirst));card(metrics,'Средняя усталость живых',fmt(r.mean_fatigue));
card(metrics,'Укрытия / развитие: размещения',r.placed_shelter_records+' / '+r.placed_development_records);card(metrics,'Использованный heap JVM, выборка',fmt(r.heap_sample_bytes/1048576)+' MiB');card(metrics,'Пауза поселения',r.paused?'Да':'Нет');
const matching=data.events.filter(e=>e.observedAtTick<=r.tick), visible=matching.slice(-50);el('event-count').textContent='Показаны последние '+visible.length+' из '+matching.length+' событий с observedAtTick ≤ '+r.tick+'. Время обнаружения события может отличаться от его собственного тика. Одинаковые тики не задают порядок по реальному времени.';el('events').replaceChildren();for(const event of visible){const li=document.createElement('li');li.textContent=JSON.stringify(event);el('events').append(li)}
el('first').disabled=el('previous').disabled=i===0;el('last').disabled=el('next').disabled=i===rows.length-1;}
function select(i){el('sample').value=Math.max(0,Math.min(rows.length-1,i));render()}
el('sample').addEventListener('input',render);el('first').onclick=()=>select(0);el('last').onclick=()=>select(rows.length-1);el('previous').onclick=()=>select(Number(el('sample').value)-1);el('next').onclick=()=>select(Number(el('sample').value)+1);render();
</script></html>'''


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('recording', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--label', required=True)
    args = parser.parse_args(argv)
    auditor = load_auditor()
    source, output = auditor.workspace_path(args.recording), auditor.workspace_path(args.output)
    if output.exists() or not output.is_relative_to(ROOT / 'runs' / 'recordings') or output.is_relative_to(source):
        raise ValueError('Choose a new output directory under runs/recordings, outside the source')
    payload, encoded = prepare(source, args.label, auditor)
    rendered = page(args.label, encoded) + '\n'
    manifest = dict(kind=payload['kind'], viewerScriptSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                    auditorScriptSha256=auditor.loaded_source_sha256,
                    source=source.relative_to(ROOT).as_posix(), sourceArtifacts=payload['audit']['artifacts'],
                    sampleCount=len(payload['samples']), downsampled=False,
                    indexSha256=hashlib.sha256(rendered.encode('utf-8')).hexdigest())
    output.mkdir(parents=True, exist_ok=False)
    for name, content in [('index.html', rendered), ('manifest.json', json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')]:
        with (output / name).open('x', encoding='utf-8', newline='\n') as stream:
            stream.write(content)
    print(json.dumps(dict(output=str(output), outcome=payload['audit']['outcome'], samples=len(payload['samples'])), ensure_ascii=False))
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(2)
