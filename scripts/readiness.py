"""Bounded offline matrix around SettlementTrial; no substitute simulation or fabricated events."""
from __future__ import annotations

import argparse
import csv
import hashlib
import html
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import signal
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / '.tools/jdk-21.0.12.1+1/bin/java.exe'
FORMAT = 'genesis-readiness-v1'
REQUIRED = ('snapshot.json', 'summary.json', 'run.json', 'metrics.csv', 'events.csv', 'decision-trace.csv', 'observer.html')


def digest(path: Path) -> str:
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def write_json(path: Path, value: object) -> None:
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def contained(path: Path, root: Path = ROOT) -> Path:
    resolved = path.resolve()
    if not resolved.is_relative_to(root.resolve()):
        raise ValueError(f'Path must stay inside {root}: {path}')
    return resolved


def options(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, default=Path('runs/readiness') / datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ'))
    parser.add_argument('--seeds', default='1,2,3')
    parser.add_argument('--ticks', type=int, default=20_000)
    parser.add_argument('--checkpoint-every', type=int, default=1000)
    parser.add_argument('--timeout-seconds', type=int, default=900)
    parser.add_argument('--scenario-timeout-seconds', type=int, default=180)
    parser.add_argument('--runtime-manifest', type=Path, help='Use a previously exported, hash-verified readinessRuntime manifest instead of building.')
    args = parser.parse_args(argv)
    try:
        args.seeds = [int(seed) for seed in args.seeds.split(',')]
        if not 1 <= len(args.seeds) <= 8 or len(set(args.seeds)) != len(args.seeds):
            raise ValueError('Use 1..8 distinct seeds')
        if any(not -(2**63) <= seed < 2**63 for seed in args.seeds):
            raise ValueError('Seeds must fit a Java signed long')
        if not 100 <= args.ticks <= 50_000 or 2 * args.ticks * len(args.seeds) > 200_000:
            raise ValueError('Use 100..50000 ticks and at most 200000 requested matrix steps')
        if not 100 <= args.checkpoint_every <= 10_000:
            raise ValueError('Checkpoint interval must be 100..10000')
        if not 10 <= args.scenario_timeout_seconds <= 900 or not 30 <= args.timeout_seconds <= 3600:
            raise ValueError('Scenario deadline must be 10..900 seconds; whole deadline 30..3600 seconds')
        args.out = contained(ROOT / args.out, ROOT / 'runs')
        if args.out == (ROOT / 'runs').resolve():
            raise ValueError('Use a new subdirectory of runs')
        if args.runtime_manifest:
            args.runtime_manifest = contained(ROOT / args.runtime_manifest)
    except ValueError as error:
        parser.error(str(error))
    return args


def verify_runtime(manifest_path: Path) -> tuple[list[str], dict]:
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    if manifest.get('format') != 'genesis-readiness-runtime-v1':
        raise ValueError('Unsupported runtime manifest')
    source_paths = {str(path.relative_to(ROOT)).replace('\\', '/')
                    for module in ('simulation-core', 'persistence', 'experiments')
                    for path in (ROOT / module / 'src/main').rglob('*') if path.is_file()}
    if source_paths != set(manifest['source_sha256']):
        raise ValueError('Source inventory changed; export a fresh runtime')
    for group in ('source_sha256', 'runtime_sha256'):
        if not manifest.get(group):
            raise ValueError(f'Missing {group}')
        for relative, expected in manifest[group].items():
            path = contained(ROOT / relative)
            if not path.is_file() or digest(path) != expected:
                raise ValueError(f'Runtime/source changed since compilation: {relative}')
    classpath = [contained(ROOT / entry) for entry in manifest['classpath']]
    if not classpath or any(not entry.exists() for entry in classpath):
        raise ValueError('Missing runtime classpath')
    actual_runtime = {str(file.relative_to(ROOT)).replace('\\', '/')
                      for entry in classpath
                      for file in (entry.rglob('*') if entry.is_dir() else [entry]) if file.is_file()}
    if actual_runtime != set(manifest['runtime_sha256']):
        raise ValueError('Runtime file inventory changed; export a fresh runtime')
    return [str(path) for path in classpath], manifest


def terminate_child_tree(process: subprocess.Popen) -> None:
    if os.name == 'nt':
        # The batch launcher may own a Gradle daemon/JVM. Restrict termination to
        # this exact child tree; never enumerate or terminate unrelated Java jobs.
        subprocess.run(['taskkill.exe', '/PID', str(process.pid), '/T', '/F'],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10,
                       creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0), check=False)
    else:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


def child(command: list[str], log: Path, deadline: float, stop_directory: Path | None = None,
          matrix_stop: Path | None = None) -> dict:
    """Only the child we created is terminated; a trial first gets a graceful save request."""
    started = time.monotonic()
    with log.open('xb') as stream:
        process = subprocess.Popen(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0),
                                   start_new_session=os.name != 'nt')
        timed_out = False
        stop_requested = False
        try:
            while process.poll() is None:
                if time.monotonic() >= deadline or (matrix_stop is not None and matrix_stop.exists()):
                    stop_requested = matrix_stop is not None and matrix_stop.exists()
                    timed_out = not stop_requested
                    if stop_directory is not None:
                        stop_directory.mkdir(parents=True, exist_ok=True)
                        (stop_directory / 'STOP').touch(exist_ok=True)
                        try:
                            process.wait(timeout=10)
                        except subprocess.TimeoutExpired:
                            terminate_child_tree(process)
                    else:
                        terminate_child_tree(process)
                    break
                time.sleep(0.2)
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                terminate_child_tree(process)
                process.wait(timeout=5)
        except BaseException:
            terminate_child_tree(process)
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
            raise
    return {'exit_code': process.returncode, 'timed_out': timed_out, 'stop_requested': stop_requested,
            'wall_seconds': time.monotonic() - started, 'pid': process.pid}


def prepare_runtime(output: Path, deadline: float) -> Path:
    runtime = output / 'runtime.json'
    init = output / 'build-local.gradle'
    # Build outputs belong to this run, preserving every older report and compiled artifact.
    build_root = (output / 'build').as_posix().replace("'", "\\'")
    init.write_text("gradle.beforeProject { project ->\n"
                    f"  project.layout.buildDirectory.set(new File('{build_root}', project.path == ':' ? 'root' : project.path.substring(1).replace(':', '/')))\n"
                    "}\n", encoding='utf-8')
    # cmd.exe expands shell metacharacters even in some quoted batch arguments.
    if any(char in str(output) for char in '&|<>^%!"()\r\n'):
        raise ValueError('Build output path contains unsupported command-shell characters')
    command = [str(ROOT / 'scripts/gradle-local.cmd'), '-PheadlessOnly', '-I', str(init),
               ':experiments:readinessRuntime', '-PreadinessRuntimeFile=' + str(runtime)]
    result = child(command, output / 'build.log', deadline, matrix_stop=output / 'STOP')
    write_json(output / 'build-result.json', result)
    if result['exit_code'] != 0 or result['timed_out'] or result['stop_requested']:
        raise RuntimeError('Offline runtime build failed or exceeded deadline; see build.log')
    return runtime


def inspect_trial(directory: Path, seed: int, regime: str, ticks: int) -> dict:
    summary = json.loads((directory / 'summary.json').read_text(encoding='utf-8'))
    snapshot = json.loads((directory / 'snapshot.json').read_text(encoding='utf-8'))
    state = snapshot['state']
    if summary['status'] not in ('COMPLETED', 'EXTINCT'):
        raise ValueError('Trial did not reach a completed or extinct outcome')
    if summary['seed'] != str(seed) or summary['regime'] != regime or summary['start_tick'] != 0:
        raise ValueError('Trial identity does not match matrix scenario')
    if summary['requested_additional_steps'] != ticks or not 0 < summary['tick'] <= ticks:
        raise ValueError('Trial step bounds do not match matrix scenario')
    if summary['status'] == 'COMPLETED' and summary['tick'] != ticks:
        raise ValueError('Completed trial stopped before its target')
    for flag in ('conservation_verified', 'event_log_contiguous_verified'):
        if summary.get(flag) is not True:
            raise ValueError(f'No successful {flag}')
    if summary['minecraft_integration'] is not False or summary['neural_network'] is not False:
        raise ValueError('Runner expects the documented headless rule-based trial')
    if summary['disk_replay_checked_steps'] != summary['tick'] or summary['disk_replay_checks'] < 1:
        raise ValueError('Every completed step must have actual disk replay verification')
    if summary['snapshot_sha256'].lower() != digest(directory / 'snapshot.json'):
        raise ValueError('Snapshot hash differs from trial summary')
    # alive() is derived by SocialState.Resident; it is intentionally not a JSON field.
    alive = sum(resident['health'] > 0 for resident in state['residents'])
    if (state['tick'], len(state['residents']), alive) != (summary['tick'], summary['registered'], summary['alive']):
        raise ValueError('Snapshot population or tick differs from trial summary')
    if (summary['status'] == 'EXTINCT') != (alive == 0):
        raise ValueError('Extinction classification disagrees with the snapshot')
    births = sum(plan['status'] == 'BORN' for plan in state['lifecycle']['plans'])
    if (births, len(state['lifecycle']['deaths'])) != (summary['births'], summary['deaths']):
        raise ValueError('Lifecycle evidence differs from the trial summary')
    balances = {}
    for resource in ('food', 'water'):
        remaining = sum(patch['remaining'] for patch in state['patches'] if patch['resource'] == resource.upper())
        held = sum(resident['inventory'][resource] for resident in state['residents'])
        ledger, dynamics = state['ledger'], state['dynamics']
        initial = ledger['initial' + resource.capitalize()]
        generated, lost, consumed = (dynamics[resource + 'Generated'], dynamics[resource + 'Lost'], ledger[resource + 'Consumed'])
        if initial + generated - lost != remaining + held + consumed or ledger[resource + 'Harvested'] != held + consumed:
            raise ValueError(f'{resource} balance failed independent artifact check')
        balances[resource] = dict(initial=initial, generated=generated, lost=lost, remaining=remaining, held=held, consumed=consumed)
    with (directory / 'metrics.csv').open(encoding='utf-8', newline='') as stream:
        metrics = list(csv.DictReader(stream))
    if not metrics or int(metrics[0]['tick']) != 0 or int(metrics[0]['registered']) != 10 or int(metrics[0]['alive']) != 10:
        raise ValueError('Trial must begin with ten living residents')
    if int(metrics[-1]['tick']) != summary['tick']:
        raise ValueError('Metrics do not reach the final tick')
    event_counts: dict[str, int] = {}
    expected_id = summary['event_log_first_id_inclusive']
    if expected_id != 1 or summary['event_log_start_tick_exclusive'] != 0:
        raise ValueError('New trial must include its complete emitted event stream')
    with (directory / 'events.csv').open(encoding='utf-8', newline='') as stream:
        for event in csv.DictReader(stream):
            if int(event['event_id']) != expected_id or not 0 < int(event['tick']) <= summary['tick']:
                raise ValueError('Event stream contains a gap, duplicate or invalid tick')
            expected_id += 1
            event_counts[event['kind']] = event_counts.get(event['kind'], 0) + 1
    if expected_id != summary['event_log_next_id_exclusive'] or expected_id - 1 != summary['event_log_rows'] or expected_id != state['nextEventId']:
        raise ValueError('Event stream does not match snapshot and summary')
    hashes = {name: digest(directory / name) for name in REQUIRED}
    return {'seed': seed, 'regime': regime, 'integrity': 'PASS',
            'outcome': 'EXTINCT' if alive == 0 else 'SURVIVED_OBSERVATION_WINDOW',
            'tick': summary['tick'], 'alive': alive, 'registered': summary['registered'],
            'births': summary['births'], 'deaths': summary['deaths'],
            'disk_replay_checks': summary['disk_replay_checks'], 'disk_replay_checked_steps': summary['disk_replay_checked_steps'],
            'snapshot_schema': snapshot['schemaVersion'], 'event_counts': event_counts, 'resource_balance': balances,
            'step_p95_ms': summary['step_p95_ms'], 'observed_checkpoint_heap_bytes': summary['observed_checkpoint_heap_bytes'],
            'population_capacity_reached': summary['population_capacity_reached'], 'plan_capacity_reached': summary['plan_capacity_reached'],
            'artifacts_sha256': hashes}


def publish(output: Path, report: dict) -> None:
    write_json(output / 'readiness.json', report)
    rows = []
    for scenario in report['scenarios']:
        name = scenario['directory']
        cells = [str(scenario.get(key, '—')) for key in ('seed', 'regime', 'integrity', 'outcome', 'tick', 'alive', 'births', 'deaths')]
        rows.append('<tr>' + ''.join('<td>' + html.escape(cell) + '</td>' for cell in cells) +
                    '<td><a href="' + html.escape(name, quote=True) + '/observer.html">Наблюдать</a></td></tr>')
    page = '''<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>Genesis — проверка экспериментов</title><style>body{font:16px/1.6 system-ui;background:#101a19;color:#e6f1ed;max-width:1200px;margin:40px auto;padding:0 20px}a{color:#a9e7d2}table{border-collapse:collapse;width:100%;overflow:auto}td,th{padding:10px;border-bottom:1px solid #38534a;text-align:left}.note{color:#b7cfc6}</style>
<h1>Проверка экспериментов Genesis</h1><p class="note">Локальная симуляция правил. Это отчёты headless-движка, не запись Minecraft и не доказательство переноса всех социальных правил в игру. Мир — сетка 16 × 16; в начале каждого опыта 10 жителей.</p>
<p>Целостность: <strong>STATUS</strong>. PASS означает сохранение баланса, непрерывность событий и точное продолжение с диска. Вымирание показывается отдельно: успешная проверка данных не означает выживания поселения.</p>
<table><thead><tr><th>Seed</th><th>Среда</th><th>Данные</th><th>Исход</th><th>Шаг</th><th>Живы</th><th>Рождены</th><th>Умерли</th><th>Отчёт</th></tr></thead><tbody>ROWS</tbody></table>
<p class="note">SURVIVED_OBSERVATION_WINDOW означает выживание только до указанного шага. Достигнутые лимиты населения/планов, ресурсные балансы, события, хеши, сроки и ограничения памяти перечислены в <a href="readiness.json">полном JSON</a>. Истории решений и кадры наблюдателя ограничены; полный поток испущенных событий остаётся в events.csv. Время шага исключает повтор с диска и создание отчётов; память измеряется в точках сохранения, это не пик RAM процесса.</p></html>'''
    (output / 'index.html').write_text(page.replace('STATUS', html.escape(report['status'])).replace('ROWS', ''.join(rows)), encoding='utf-8')


def main(argv: list[str] | None = None) -> int:
    args = options(sys.argv[1:] if argv is None else argv)
    output = args.out
    if output.exists() and any(output.iterdir()):
        print('Output already contains files; choose a NEW directory.', file=sys.stderr)
        return 2
    output.mkdir(parents=True, exist_ok=True)
    try:
        # Claim before any report-writing handler: a losing launcher must never
        # overwrite the winner's report while reporting its own ownership error.
        with (output / 'request.json').open('x', encoding='utf-8') as stream:
            json.dump({key: str(value) if isinstance(value, Path) else value for key, value in vars(args).items()}, stream, indent=2)
    except FileExistsError:
        print('Another launcher already claimed this output directory.', file=sys.stderr)
        return 2
    started = time.monotonic()
    deadline = started + args.timeout_seconds
    report = {'format': FORMAT, 'status': 'RUNNING', 'scope': 'headless SettlementTrial; not Minecraft integration',
              'created_utc': datetime.now(timezone.utc).isoformat(), 'ticks_per_scenario': args.ticks,
              'seeds': args.seeds, 'regimes': ['NORMAL', 'DROUGHT'], 'scenarios': [],
              'limits': {'heap_mib': 512, 'active_processors': 2, 'parallel_trials': 1,
                         'total_seconds': args.timeout_seconds, 'scenario_seconds': args.scenario_timeout_seconds,
                         'timeout_grace_seconds': 15, 'max_requested_steps': 200000},
              'runner_sha256': digest(Path(__file__).resolve()),
              'minecraft_integration': False, 'neural_network': False, 'cloud_spend_usd': 0}
    try:
        if not JAVA.is_file():
            raise RuntimeError('Prepared local Java 21 is missing; no download attempted')
        manifest_path = args.runtime_manifest or prepare_runtime(output, deadline)
        classpath, runtime = verify_runtime(manifest_path)
        write_json(output / 'runtime-evidence.json', runtime)
        report['runtime_manifest_sha256'] = digest(manifest_path)
        report['runtime_manifest'] = str(manifest_path.relative_to(ROOT))
        for seed in args.seeds:
            for regime in ('NORMAL', 'DROUGHT'):
                if time.monotonic() >= deadline or (output / 'STOP').exists():
                    raise RuntimeError('Matrix stopped before all scenarios completed')
                name = f'seed-{seed}-{regime.lower()}'
                trial = output / name
                command = [str(JAVA), '-Xmx512m', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8',
                           '-cp', os.pathsep.join(classpath), 'dev.genesis.social.SettlementTrial',
                           '--seed', str(seed), '--regime', regime, '--ticks', str(args.ticks),
                           '--checkpoint-every', str(args.checkpoint_every), '--out', str(trial)]
                print(f'Running {name}; target {args.ticks} steps', flush=True)
                process = child(command, output / (name + '.log'), min(deadline, time.monotonic() + args.scenario_timeout_seconds), trial, output / 'STOP')
                if process['exit_code'] != 0 or process['timed_out'] or process['stop_requested']:
                    report['scenarios'].append({'seed': seed, 'regime': regime, 'directory': name, 'integrity': 'NOT_VERIFIED',
                                                'outcome': 'STOPPED' if process['stop_requested'] else ('TIME_LIMIT' if process['timed_out'] else 'EXECUTION_FAILED'), 'process': process})
                    raise RuntimeError(f'{name} failed or reached its deadline; preserved partial files and log')
                try:
                    evidence = inspect_trial(trial, seed, regime, args.ticks)
                except (OSError, ValueError, KeyError) as error:
                    report['scenarios'].append({'seed': seed, 'regime': regime, 'directory': name, 'integrity': 'FAIL',
                                                'outcome': 'ARTIFACT_CHECK_FAILED', 'process': process, 'error': str(error)})
                    raise
                evidence.update(directory=name, process=process)
                report['scenarios'].append(evidence)
                publish(output, report)
                print(f"  integrity=PASS outcome={evidence['outcome']} alive={evidence['alive']} tick={evidence['tick']}", flush=True)
        verify_runtime(manifest_path)
        report['runtime_unchanged_after_trials'] = True
        report['status'] = 'PASS'
    except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError) as error:
        report['status'] = 'FAILED'
        report['error'] = str(error)
        print(str(error), file=sys.stderr, flush=True)
    report['wall_seconds'] = time.monotonic() - started
    publish(output, report)
    print('Readiness report: ' + str(output / 'index.html'), flush=True)
    return 0 if report['status'] == 'PASS' else 2


if __name__ == '__main__':
    raise SystemExit(main())
