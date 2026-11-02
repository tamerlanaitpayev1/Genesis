"""Bounded, read-only consistency audit of CLOSED LiveExperimentRecorder artifacts.

This checks recorded evidence, not Minecraft chunks, actual inventories, gameplay,
authenticity, survival between samples, or a headless replay. No Minecraft is run.
Only the CLI writes a new report directory, under this project's runs/validation.
"""
from __future__ import annotations

import argparse
from collections import deque
import csv
import hashlib
import io
import json
import math
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
MAX_BYTES = 32 * 1024 * 1024
MAX_SNAPSHOT = 2 * 1024 * 1024
MAX_ROWS = 100_000  # An explicit audit safety bound, not a recorder guarantee.
MAX_CHANGE_DETAILS = 64
MAX_DURATION_MS = (2**63 - 1) / 1_000_000.0
COLUMNS = ('tick,elapsed_wall_seconds,alive,registered,children,mean_health,mean_hunger,'
           'mean_thirst,mean_fatigue,placed_shelter_records,placed_development_records,'
           'paused,heap_sample_bytes').split(',')
# Personal-learning aggregates belong only to snapshots, not the recorder's frozen CSV schema.
STATE_CSV_COLUMNS = tuple(key for key in COLUMNS if key not in ('elapsed_wall_seconds', 'heap_sample_bytes'))
NOT_VERIFIED = [
    'No Minecraft execution, chunk/NBT inspection, physical barrel reconciliation or gameplay capture.',
    'Ledger counters are recorded claims; they do not independently prove real resource conservation.',
    'Validated personal-memory fields are recorded claims; they do not independently prove perception, learning quality or autonomous industry.',
    'Personal-learning shapes/counters do not verify executable compatibility, actual model use, reward correctness, gradients or improved behavior; incompatible contracts remain archival claims.',
    'Samples and snapshots do not prove continuous survival, navigation, growth or every intermediate action.',
    'CSV means include living residents only: a rising mean after deaths is not evidence of healing or resurrection.',
    'Observer proximity is not measurement of random ticks in every resource chunk.',
    'Heap samples are not peak process memory; rolling controller costs are not FPS or whole-run peaks.',
    'Live-controller timings exclude native navigation/AI and recorder/extra Bridge save costs; low live timings do not establish a cheap whole client.',
    'Rolling windows overlap and may contain calls before recording or while paused/unloaded; their percentiles cannot reconstruct run-wide percentiles.',
    'Hashes identify the bytes audited now; without a trusted earlier manifest they do not prove authenticity.',
]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def integer(value, label, minimum=0, maximum=2**63 - 1):
    require(type(value) is int and minimum <= value <= maximum, f'{label}: invalid integer')
    return value


def number(value, label, minimum=0, maximum=math.inf):
    require(type(value) in (int, float) and math.isfinite(value) and minimum <= value <= maximum,
            f'{label}: invalid finite number')
    return value


def boolean(value, label):
    require(type(value) is bool, f'{label}: expected boolean')
    return value


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f'Duplicate JSON key: {key}')
        result[key] = value
    return result


def parse_json(raw, label):
    try:
        return json.loads(raw, object_pairs_hook=unique_object,
                          parse_constant=lambda value: (_ for _ in ()).throw(ValueError(value)))
    except (ValueError, UnicodeError, RecursionError) as error:
        raise ValueError(f'{label}: invalid JSON ({error})') from error


def workspace_path(path):
    path = Path(path).absolute()
    require(path.resolve().is_relative_to(ROOT), 'Path must stay inside the project')
    for component in (path, *path.parents):
        require(not component.is_symlink() and not component.is_junction(), 'Links/junctions are not audit inputs')
        if component == ROOT:
            break
    return path.resolve()


def profile(value, label):
    if value is None:
        return None
    require(isinstance(value, dict) and set(value) == {'version', 'profile'} and value.get('version') == 1
            and value.get('profile') in ('LEGACY', 'NATIVE_LONG'), f'{label}: unknown needs profile')
    integer(value['version'], label + '.version', 1, 1)
    return value


def resource_memory(value, owner_id, tick, label):
    """Mirror the bounded persisted LiveResourceMemory domain, without simulating its decisions."""
    maximum_tick = 2**63 - 1
    kinds = ('WATER', 'OAK_LOG', 'OAK_LEAVES', 'BERRIES', 'WHEAT', 'SEED_GRASS', 'MINERAL')
    fields = {'kind', 'cell', 'observedFrom', 'observedAt', 'present', 'blockedUntil',
              'successes', 'failures', 'lastSuccessAt', 'lastFailureAt', 'consecutiveFailures'}
    require(isinstance(value, dict) and set(value) == {'ownerId', 'lastTick', 'sightings'},
            label + ': invalid memory shape')
    require(isinstance(owner_id, str) and re.fullmatch(r'resident-([1-9]|[12][0-9]|3[0-2])', owner_id)
            and value['ownerId'] == owner_id, label + ': foreign or invalid owner')
    last_tick = integer(value['lastTick'], label + '.lastTick', 0, tick)
    require(isinstance(value['sightings'], list) and len(value['sightings']) <= 64, label + ': memory capacity exceeded')

    def cell(point, location):
        require(isinstance(point, dict) and set(point) == {'x', 'y', 'z'}, location + ': invalid cell shape')
        return (integer(point['x'], location + '.x', -30_000_000, 29_999_999),
                integer(point['y'], location + '.y', -(2**31), 2**31 - 2),
                integer(point['z'], location + '.z', -30_000_000, 29_999_999))

    keys, previous_order = set(), None
    for index, sighting in enumerate(value['sightings']):
        location = label + '.sightings[' + str(index) + ']'
        require(isinstance(sighting, dict) and set(sighting) == fields, location + ': invalid sighting shape')
        require(sighting['kind'] in kinds, location + ': unknown resource kind')
        target = cell(sighting['cell'], location + '.cell')
        observed = integer(sighting['observedAt'], location + '.observedAt', -1)
        success_at = integer(sighting['lastSuccessAt'], location + '.lastSuccessAt', -1)
        failure_at = integer(sighting['lastFailureAt'], location + '.lastFailureAt', -1)
        blocked = integer(sighting['blockedUntil'], location + '.blockedUntil')
        successes = integer(sighting['successes'], location + '.successes', 0, 1_000_000)
        failures = integer(sighting['failures'], location + '.failures', 0, 1_000_000)
        consecutive = integer(sighting['consecutiveFailures'], location + '.consecutiveFailures', 0, 6)
        present = boolean(sighting['present'], location + '.present')
        require((sighting['observedFrom'] is None) == (observed == -1)
                and not (observed == -1 and present), location + ': observation origin/time mismatch')
        if sighting['observedFrom'] is not None:
            origin = cell(sighting['observedFrom'], location + '.observedFrom')
            require(sum((a - b) ** 2 for a, b in zip(target, origin)) <= 64,
                    location + ': observation exceeds personal radius')
        require(consecutive <= failures and ((consecutive == 0) == (blocked == 0))
                and not (consecutive > 0 and success_at > failure_at), location + ': inconsistent route failures')
        require((successes == 0) == (success_at == -1) and (failures == 0) == (failure_at == -1)
                and success_at <= observed and not (observed == -1 and failures == 0),
                location + ': inconsistent evidence counters/times')
        require(blocked == 0 or failure_at >= 0 and consecutive > 0
                and blocked == min(maximum_tick, failure_at + consecutive * 200),
                location + ': inconsistent route cooldown')
        evidence_at = max(observed, success_at, failure_at)
        require(evidence_at <= last_tick and blocked <= min(maximum_tick, last_tick + 1200),
                location + ': future evidence or cooldown')
        key = (sighting['kind'], target)
        order = (evidence_at, kinds.index(sighting['kind']), *target)
        require(key not in keys, location + ': duplicate resource sighting')
        require(previous_order is None or previous_order < order, location + ': unordered memory')
        keys.add(key)
        previous_order = order


def raw_member_size(raw, member):
    """Measure the emitted member bytes, avoiding float/Unicode reserialization differences.

    Called only after parse_json validated the containing object, including duplicate keys.
    Walking top-level values with the JSON decoder avoids matching a key inside a string.
    """
    text = raw.decode('utf-8') if isinstance(raw, bytes) else raw
    decoder = json.JSONDecoder()
    cursor = len(text) - len(text.lstrip())
    require(text[cursor] == '{', 'Expected top-level JSON object')
    cursor += 1
    while True:
        while text[cursor].isspace():
            cursor += 1
        if text[cursor] == '}':
            return None
        key, cursor = decoder.raw_decode(text, cursor)
        while text[cursor].isspace():
            cursor += 1
        require(text[cursor] == ':', 'Malformed JSON member')
        cursor += 1
        while text[cursor].isspace():
            cursor += 1
        start = cursor
        _, cursor = decoder.raw_decode(text, cursor)
        if key == member:
            return len(text[start:cursor].encode('utf-8'))
        while text[cursor].isspace():
            cursor += 1
        if text[cursor] == '}':
            return None
        require(text[cursor] == ',', 'Malformed JSON object')
        cursor += 1


def distribution(value, label, total, capacity, cpu=False):
    require(isinstance(value, dict), label + ': expected distribution object')
    samples = integer(value.get('samples'), label + '.samples', 0, capacity)
    available = boolean(value.get('available'), label + '.available')
    require(available == (samples > 0), label + ': samples/available mismatch')
    require(samples <= min(total, capacity), label + ': more samples than monitor calls')
    if not cpu:
        require(samples == min(total, capacity), label + ': elapsed window count disagrees with total/capacity')
    if available:
        values = [number(value.get(field), label + '.' + field, 0, MAX_DURATION_MS) for field in ('p50', 'p95', 'max')]
        require(values == sorted(values), label + ': expected p50 <= p95 <= max')
        # PerformanceMonitor uses ceil(n*.95)-1 and (n-1)/2 indices.
        require(samples >= 20 or values[1] == values[2], label + ': small-window p95 must equal max')
        require(samples != 1 or values[0] == values[2], label + ': one-sample quantiles must be identical')
    else:
        require(not any(field in value for field in ('p50', 'p95', 'max')), label + ': unavailable distribution invented percentiles')


def performance_config(value, label):
    if value is None:
        return None
    require(isinstance(value, dict), label + ': expected performance object')
    observed = boolean(value.get('observed'), label + '.observed')
    if not observed:
        require(not any(field in value for field in ('totalSamples', 'elapsedMs', 'cpuMs', 'liveMonitorPresent')),
                label + ': unobserved runtime contains monitor measurements')
        return None
    require(value.get('profile') in ('low', 'balanced', 'custom'), label + ': unknown performance profile')
    capacity = integer(value.get('windowCapacity'), label + '.windowCapacity', 32, 4096)
    limits = value.get('sharedPerTickLimits')
    require(isinstance(limits, dict), label + ': missing shared limits')
    for field, low, high in (('scanCells', 64, 65536), ('pathProbes', 1, 64),
                             ('machineOperations', 1, 256), ('structuralNodes', 16, 4096)):
        integer(limits.get(field), label + '.' + field, low, high)
    present = boolean(value.get('liveMonitorPresent'), label + '.liveMonitorPresent')
    if present:
        total = integer(value.get('totalSamples'), label + '.totalSamples')
        distribution(value.get('elapsedMs'), label + '.elapsedMs', total, capacity)
        distribution(value.get('cpuMs'), label + '.cpuMs', total, capacity, cpu=True)
        require(value['cpuMs']['samples'] <= value['elapsedMs']['samples'], label + ': CPU count exceeds elapsed count')
    else:
        require(not any(field in value for field in ('totalSamples', 'elapsedMs', 'cpuMs')),
                label + ': absent live monitor contains measurements')
    # Observe the actual limits, not assumptions based on the profile name.
    return dict(profile=value['profile'], windowCapacity=capacity,
                sharedPerTickLimits={field: limits[field] for field in ('scanCells', 'pathProbes', 'machineOperations', 'structuralNodes')})


def context(value, label, emitted_bytes=None):
    require(isinstance(value, dict), f'{label}: expected context object')
    boolean(value.get('observed'), label + '.observed')
    # Equivalent escaping for the strings used by Gson's JsonElement.toString().
    if emitted_bytes is None:
        encoded = json.dumps(value, ensure_ascii=False, separators=(',', ':'), allow_nan=False)
        emitted_bytes = len(encoded.replace('\u2028', '\\u2028').replace('\u2029', '\\u2029').encode('utf-8'))
    require(emitted_bytes <= 4096, f'{label}: exceeds 4 KiB context bound')
    if not value['observed']:
        return
    for field in ('nearbySpectatorPlayers', 'nearbyNonSpectatorPlayers',
                  'spectatorPlayersInDimension', 'nonSpectatorPlayersInDimension',
                  'randomTickSpeed', 'serverTick', 'worldTime'):
        if field in value:
            integer(value[field], label + '.' + field)
    for nearby, total in (('nearbySpectatorPlayers', 'spectatorPlayersInDimension'),
                          ('nearbyNonSpectatorPlayers', 'nonSpectatorPlayersInDimension')):
        if nearby in value and total in value:
            require(value[nearby] <= value[total], label + ': nearby count exceeds dimension count')
    for field in ('resourceChunkRandomTicksMeasured', 'worldTicking', 'stockpileChunkLoaded',
                  'stockpileBlockTickTicketEligible', 'stockpileEntityTicking', 'dimensionTruncated'):
        if field in value:
            boolean(value[field], label + '.' + field)
    if 'worldTimeOfDay' in value:
        integer(value['worldTimeOfDay'], label + '.worldTimeOfDay', -(2**63))
    if 'difficulty' in value:
        require(value['difficulty'] in ('peaceful', 'easy', 'normal', 'hard'), label + ': unknown difficulty')
    if 'dimension' in value:
        require(isinstance(value['dimension'], str), label + ': expected dimension string')
        if 'dimensionTruncated' in value:
            require(len(value['dimension']) <= 256 and (not value['dimensionTruncated'] or len(value['dimension']) == 256),
                    label + ': inconsistent dimension truncation')
    if 'stockpile' in value:
        require(isinstance(value['stockpile'], dict), label + ': expected stockpile coordinates')
        for axis in ('x', 'y', 'z'):
            integer(value['stockpile'].get(axis), label + '.stockpile.' + axis, -(2**31), 2**31 - 1)
    performance_config(value.get('performance'), label + '.performance')
    if 'serverAverageTickMsAvailable' in value:
        if boolean(value['serverAverageTickMsAvailable'], label + '.serverAverageTickMsAvailable'):
            number(value.get('serverAverageTickMs'), label + '.serverAverageTickMs')
        else:
            require('serverAverageTickMs' not in value, label + ': unavailable server EWMA contains a value')
    else:
        require('serverAverageTickMs' not in value, label + ': server EWMA lacks availability flag')


class ObservedChanges:
    """Bounded details; counts continue after the detail budget is exhausted."""
    def __init__(self, scope):
        self.result = dict(scope=scope, observations=0, transitions=0, detailLimit=MAX_CHANGE_DETAILS,
                           omittedTransitionDetails=0, initial=None, last=None, details=[])

    def observe(self, value, location):
        result = self.result
        if result['observations'] == 0:
            result['initial'] = dict(at=location, value=value)
        elif value != result['last']['value']:
            result['transitions'] += 1
            if len(result['details']) < MAX_CHANGE_DETAILS:
                previous = result['last']['value']
                changed = {key: dict(before=previous.get(key), after=value.get(key))
                           for key in sorted(previous.keys() | value.keys()) if previous.get(key) != value.get(key)}
                result['details'].append(dict(at=location, changed=changed))
            else:
                result['omittedTransitionDetails'] += 1
        result['observations'] += 1
        result['last'] = dict(at=location, value=value)


def scalar_observations(scope):
    return dict(scope=scope, availableObservations=0, first=None, last=None,
                minimumObserved=None, maximumObserved=None)


def observe_scalar(result, value, location):
    point = dict(value=value, at=location)
    if result['availableObservations'] == 0:
        result['first'] = point
        result['minimumObserved'] = point
        result['maximumObserved'] = point
    if value < result['minimumObserved']['value']:
        result['minimumObserved'] = point
    if value > result['maximumObserved']['value']:
        result['maximumObserved'] = point
    result['availableObservations'] += 1
    result['last'] = point


def rolling_observations():
    return dict(scope='Only streamed rolling-window observations, including FINAL; overlapping windows are not independent samples or run-wide quantiles.',
                availableWindowReadings=0, unavailableWindowReadings=0, firstAvailableWindow=None,
                lastAvailableWindow=None, maximumObservedRollingP95=None, maximumObservedWindowMax=None)


def observe_rolling(result, value, location, total, capacity):
    if not value['available']:
        result['unavailableWindowReadings'] += 1
        return
    point = dict(at=location, totalSamples=total, windowCapacity=capacity,
                 **{key: value[key] for key in ('samples', 'p50', 'p95', 'max')})
    if result['availableWindowReadings'] == 0:
        result['firstAvailableWindow'] = point
        result['maximumObservedRollingP95'] = point
        result['maximumObservedWindowMax'] = point
    if point['p95'] > result['maximumObservedRollingP95']['p95']:
        result['maximumObservedRollingP95'] = point
    if point['max'] > result['maximumObservedWindowMax']['max']:
        result['maximumObservedWindowMax'] = point
    result['availableWindowReadings'] += 1
    result['lastAvailableWindow'] = point


class TelemetryAudit:
    """Keep one previous monitor observation and fixed-size aggregates, not all contexts."""
    def __init__(self):
        self.changes = ObservedChanges('First observed settings and sampled transitions, including metadata/final anchors; no claim about exact change times or intervening settings.')
        self.calendar = ObservedChanges('Biological config observed in snapshots only; changes between snapshots are not timed exactly.')
        self.previous_monitor = None
        self.initial_monitor = self.final_monitor = None
        self.last_stream_monitor = None
        self.counter_contiguous = True
        self.known_needs = None
        self.result = dict(
            scope='Streamed telemetry observations only; metadata/summary anchors validate settings/counters but do not duplicate stream statistics.',
            streamReadings=0, unknownObserverReadings=0, performanceFieldMissingReadings=0,
            runtimeUnobservedReadings=0, liveMonitorAbsentReadings=0, liveMonitorReadings=0,
            partialCpuWindowReadings=0, worldFrozenAtObservationReadings=0,
            colonyPausedAtObservationReadings=0, colonyPauseUnknownReadings=0,
            serverEwmaMissingReadings=0, serverEwmaUnavailableReadings=0,
            observedMonitorEpochs=0, repeatedMonitorCounterReadings=0,
            elapsedRollingMs=rolling_observations(), cpuRollingMs=rolling_observations(),
            serverTickEwmaMs=scalar_observations('Sampled cached vanilla whole-server tick EWMA in milliseconds, not FPS, tick percentiles or a whole-run maximum.'),
            heapUsedSampleBytes=scalar_observations('Used heap of the whole JVM at CSV observations, not live-controller memory, native/GPU memory, RSS or a peak process measurement.'),
            settings=self.changes.result, biologicalCalendarSnapshots=self.calendar.result)

    def needs(self, value, label):
        value = profile(value, label)
        if value is not None:
            if self.known_needs is None:
                self.known_needs = value
            require(value == self.known_needs, label + ': needs profile changed within recording; current command guard forbids this')

    def observe_snapshot(self, state, label):
        self.needs(state.get('needs'), label + '.needs')
        calendar = state['society'].get('config')
        if calendar is not None:
            require(isinstance(calendar, dict), label + ': invalid biological calendar')
            bounds = {'ticksPerMonth': (20, 1_000_000), 'gestationMonths': (1, 24),
                      'cooldownMonths': (1, 240), 'ageLimitMonths': (216, 1800)}
            for field, (low, high) in bounds.items():
                integer(calendar.get(field), label + '.calendar.' + field, low, high)
            calendar = {field: calendar[field] for field in bounds}
        self.calendar.observe(dict(config=calendar), dict(source=label, observedAtTick=state['tick']))

    def observe_context(self, value, needs, location, stream=False):
        self.needs(needs, location['source'] + '.needs')
        known = value is not None and value.get('observed') is True
        perf = value.get('performance') if known else None
        config = performance_config(perf, location['source'] + '.performance')
        monitor = perf if config is not None and perf['liveMonitorPresent'] else None
        settings = dict(needs=needs, observerContextObserved=value.get('observed') if value is not None else None,
                        performanceConfig=config, liveMonitorPresent=perf['liveMonitorPresent'] if config else None)
        for field in ('dimension', 'dimensionTruncated', 'difficulty', 'randomTickSpeed', 'worldTicking',
                      'nearbySpectatorPlayers', 'nearbyNonSpectatorPlayers', 'spectatorPlayersInDimension',
                      'nonSpectatorPlayersInDimension', 'stockpileChunkLoaded', 'stockpileBlockTickTicketEligible',
                      'stockpileEntityTicking'):
            settings[field] = value.get(field) if known else None
        anchor = value.get('stockpile') if known else None
        settings['stockpile'] = {axis: anchor[axis] for axis in ('x', 'y', 'z')} if anchor is not None else None
        self.changes.observe(settings, location)

        current = (config, {key: monitor[key] for key in ('totalSamples', 'elapsedMs', 'cpuMs')}) if monitor else None
        if current is None:
            self.counter_contiguous = False
        elif self.previous_monitor is not None and config == self.previous_monitor[0]:
            previous = self.previous_monitor[1]
            total = current[1]['totalSamples']
            require(total >= previous['totalSamples'], location['source'] + ': live monitor counter moved backwards')
            if total == previous['totalSamples']:
                require(current[1] == previous, location['source'] + ': unchanged live counter has different distributions')
                if stream:
                    self.result['repeatedMonitorCounterReadings'] += 1
        else:
            self.result['observedMonitorEpochs'] += 1
            if self.previous_monitor is not None:
                self.counter_contiguous = False
        self.previous_monitor = current
        if location['source'] == 'metadata.initialObserverContext':
            self.initial_monitor = current
        if location['source'] == 'summary.finalObserverContext':
            self.final_monitor = current
        if not stream:
            return
        self.last_stream_monitor = current
        result = self.result
        result['streamReadings'] += 1
        if not known:
            result['unknownObserverReadings'] += 1
        if not known or 'performance' not in value:
            result['performanceFieldMissingReadings'] += 1
        elif config is None:
            result['runtimeUnobservedReadings'] += 1
        elif monitor is None:
            result['liveMonitorAbsentReadings'] += 1
        else:
            result['liveMonitorReadings'] += 1
            result['partialCpuWindowReadings'] += 0 < monitor['cpuMs']['samples'] < monitor['elapsedMs']['samples']
            for field, key in (('elapsedMs', 'elapsedRollingMs'), ('cpuMs', 'cpuRollingMs')):
                observe_rolling(result[key], monitor[field], location, monitor['totalSamples'], config['windowCapacity'])
        if known and value.get('worldTicking') is False:
            result['worldFrozenAtObservationReadings'] += 1
        if location.get('colonyPausedAtObservation') is None:
            result['colonyPauseUnknownReadings'] += 1
        elif location['colonyPausedAtObservation']:
            result['colonyPausedAtObservationReadings'] += 1
        if not known or 'serverAverageTickMsAvailable' not in value:
            result['serverEwmaMissingReadings'] += 1
        elif not value['serverAverageTickMsAvailable']:
            result['serverEwmaUnavailableReadings'] += 1
        else:
            observe_scalar(result['serverTickEwmaMs'], value['serverAverageTickMs'], location)

    def finish(self):
        first, last = self.initial_monitor, self.final_monitor
        continuity = bool(self.counter_contiguous and first is not None and last is not None and first[0] == last[0])
        self.result['monitorCounter'] = dict(
            scope='Counter difference between metadata/final observations only when continuity is observed. Includes paused/unloaded controller calls; not active ticks, CPU samples, or CSV row count.',
            initialTotalSamples=first[1]['totalSamples'] if first else None,
            finalTotalSamples=last[1]['totalSamples'] if last else None,
            continuousBetweenAnchors=continuity,
            observedControllerCallDelta=last[1]['totalSamples'] - first[1]['totalSamples'] if continuity else None)
        self.result['initialWindowMayContainPreRecordingCalls'] = first[1]['totalSamples'] > 0 if first else None
        streamed = self.last_stream_monitor
        self.result['finalSummaryCounterNewerThanLastStream'] = (
            last[1]['totalSamples'] > streamed[1]['totalSamples']
            if last is not None and streamed is not None and last[0] == streamed[0] else None)
        self.result['notes'] = [
            'Quantiles describe each overlapping ring window; no run-wide percentile or average of window percentiles is computed.',
            'A window observed while unpaused may include paused/unloaded calls and calls before this recording.',
            'CPU measurements may cover fewer calls than elapsed measurements; CPU quantiles need not be comparable to elapsed quantiles.',
            'Unavailable/legacy measurements remain null, never measured zeros. Final metadata may be newer than the last streamed observation at a size stop.',
            'Settings transitions are sampled conditions; profile/difficulty changes are not silently pooled as one controlled trial.',
        ]
        return self.result


# Pinned schema 11..18 evidence contracts. Older action/task domains remain frozen.
# These validate recorded claims, never world authority or learned farming behavior.
AGENT_TOOL_USES = {'minecraft:' + tier + '_' + kind: uses
                  for tier, uses in (('wooden', 59), ('stone', 131), ('iron', 250))
                  for kind in ('pickaxe', 'axe', 'hoe')}
AGENT_PLACED_BLOCKS = {'minecraft:oak_log', 'minecraft:oak_planks', 'minecraft:crafting_table'}
AGENT_PLANT_ITEMS = {'minecraft:wheat_seeds', 'minecraft:sweet_berries', 'minecraft:oak_sapling'}


def agent_object(value, fields, label):
    require(type(value) is dict and set(value) == set(fields), label + ': missing or unexpected fields')
    return value


def agent_list(value, maximum, label):
    require(type(value) is list and len(value) <= maximum, label + ': missing or excessive list')
    return value


def agent_text(value, label, maximum=64, empty=False):
    require(type(value) is str and (empty or len(value) > 0) and len(value) <= maximum
            and not any(ord(c) < 32 or ord(c) == 127 for c in value), label + ': invalid bounded text')
    return value


def agent_resource(value, label):
    agent_text(value, label, 128)
    require(re.fullmatch(r'[a-z0-9_.-]+:[a-z0-9/._-]+', value) is not None, label + ': invalid resource identifier')
    return value


def agent_position(value, label):
    agent_object(value, ('x', 'y', 'z'), label)
    return (integer(value['x'], label + '.x', -30_000_000, 29_999_999),
            integer(value['y'], label + '.y', -2048, 2047),
            integer(value['z'], label + '.z', -30_000_000, 29_999_999))


def agent_items(value, label, maximum=64):
    require(type(value) is dict and len(value) <= maximum, label + ': invalid item map')
    for item, count in value.items():
        agent_resource(item, label + '.item')
        integer(count, label + '.' + item, 1, 2**31 - 1)


def agent_equipment(value, label):
    agent_object(value, ('known', 'remainingUses'), label)
    known = boolean(value['known'], label + '.known')
    tools = value['remainingUses']
    agent_items(tools, label + '.remainingUses', 3)
    require(known or not tools, label + ': unknown equipment cannot contain tools')
    kinds = set()
    for item, uses in tools.items():
        require(item in AGENT_TOOL_USES, label + ': unsupported tool')
        integer(uses, label + '.remainingUses.' + item, 1, AGENT_TOOL_USES[item])
        kind = item.rsplit('_', 1)[-1]
        require(kind not in kinds, label + ': duplicate tool kind')
        kinds.add(kind)


def agent_person_id(value, label):
    agent_text(value, label, 80)
    if value.startswith('resident:'):
        agent_text(value[len('resident:'):], label + '.resident', 64)
    else:
        namespace, separator, raw = value.partition(':')
        require(separator and namespace in ('player', 'mob')
                and re.fullmatch(r'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}', raw) is not None,
                label + ': expected canonical visible-person identity')
    return value


def agent_people(value, maximum, label):
    people = agent_list(value, maximum, label)
    identities = set()
    for index, person in enumerate(people):
        path = label + '[' + str(index) + ']'
        agent_object(person, ('id', 'entityTypeId', 'position', 'hurt', 'onFire'), path)
        identity = agent_person_id(person['id'], path + '.id')
        require(identity not in identities, path + ': duplicate visible person')
        identities.add(identity)
        agent_resource(person['entityTypeId'], path + '.entityTypeId')
        agent_position(person['position'], path + '.position')
        boolean(person['hurt'], path + '.hurt'); boolean(person['onFire'], path + '.onFire')
    return people


def agent_events(value, owner, tick, maximum, label):
    events = agent_list(value, maximum, label)
    previous_sequence, previous_tick = None, 0
    for index, event in enumerate(events):
        path = label + '[' + str(index) + ']'
        agent_object(event, ('witnessId', 'sequence', 'tick', 'kind', 'position', 'subjectId', 'actorId'), path)
        require(event['witnessId'] == owner, path + ': event belongs to another witness')
        sequence = integer(event['sequence'], path + '.sequence', 1, 2**63 - 2)
        integer(event['tick'], path + '.tick', previous_tick, tick)
        require(previous_sequence is None or sequence == previous_sequence + 1, path + ': unordered witness sequence')
        require(event['kind'] in ('INJURY', 'DEATH'), path + ': unknown witness event kind')
        agent_position(event['position'], path + '.position')
        agent_person_id(event['subjectId'], path + '.subjectId')
        agent_text(event['actorId'], path + '.actorId', 80, True)
        if event['actorId']:
            agent_person_id(event['actorId'], path + '.actorId')
        previous_sequence, previous_tick = sequence, event['tick']
    return events


def agent_witness(value, owner, tick, label):
    agent_object(value, ('ownerId', 'nextSequence', 'events'), label)
    require(value['ownerId'] == owner, label + ': witness owner mismatch')
    next_sequence = integer(value['nextSequence'], label + '.nextSequence', 1, 2**63 - 1)
    events = agent_events(value['events'], owner, tick, 16, label + '.events')
    require(len(events) == min(16, next_sequence - 1)
            and (not events or events[-1]['sequence'] == next_sequence - 1), label + ': witness counter mismatch')


def agent_body(value, version, label):
    fields = {'tick', 'position', 'needs', 'cargo'} | ({'equipment'} if version >= 14 else set())
    agent_object(value, fields, label)
    integer(value['tick'], label + '.tick')
    agent_position(value['position'], label + '.position')
    needs = agent_object(value['needs'], ('health', 'hunger', 'thirst', 'fatigue'), label + '.needs')
    for key, amount in needs.items():
        number(amount, label + '.needs.' + key, 0, 100)
    agent_items(value['cargo'], label + '.cargo')
    if version >= 14:
        agent_equipment(value['equipment'], label + '.equipment')
    return value


def agent_scene(value, owner, version, label):
    fields = {'body', 'blocks', 'observedBlockCount'}
    if version >= 14:
        fields |= {'localPeople', 'observedPeopleCount', 'localEvents', 'observedEventCount'}
    agent_object(value, fields, label)
    body = agent_body(value['body'], version, label + '.body')
    blocks = agent_list(value['blocks'], 8, label + '.blocks')
    count = integer(value['observedBlockCount'], label + '.observedBlockCount', 0, 64)
    require(len(blocks) == min(count, 8), label + ': retained block count mismatch')
    positions = set()
    for index, block in enumerate(blocks):
        path = label + '.blocks[' + str(index) + ']'
        agent_object(block, ('position', 'blockId', 'properties'), path)
        pos = agent_position(block['position'], path + '.position')
        require(pos not in positions, path + ': duplicate observed block')
        positions.add(pos)
        agent_resource(block['blockId'], path + '.blockId')
        require(type(block['properties']) is dict and len(block['properties']) <= 16, path + ': excessive properties')
        for key, text in block['properties'].items():
            agent_text(key, path + '.property', 64); agent_text(text, path + '.value', 64)
    if version >= 14:
        people = agent_people(value['localPeople'], 4, label + '.localPeople')
        events = agent_events(value['localEvents'], owner, body['tick'], 4, label + '.localEvents')
        for field, recorded in (('observedPeopleCount', people), ('observedEventCount', events)):
            count = integer(value[field], label + '.' + field, 0, 16)
            require(len(recorded) == min(count, 4), label + ': retained ' + field + ' mismatch')
    return body, positions


def agent_action(value, version, observed_positions, label):
    agent_object(value, ('kind', 'target', 'resourceId', 'count'), label)
    kinds = {'WAIT', 'CANCEL', 'MOVE', 'HARVEST', 'DRINK', 'EAT', 'DEPOSIT', 'REST', 'WITHDRAW', 'CRAFT', 'PLACE'}
    if version >= 14:
        kinds.add('EQUIP')
    if version >= 15:
        kinds.add('TILL')
    if version >= 18:
        kinds.add('EAT_CARRIED')
    kind = value['kind']
    require(type(kind) is str and kind in kinds, label + ': unknown action kind for schema')
    target = value['target']
    required_target = kind in {'MOVE', 'HARVEST', 'DRINK', 'EAT', 'DEPOSIT', 'WITHDRAW', 'PLACE', 'TILL'}
    if target is not None:
        require(kind not in {'WAIT', 'CANCEL', 'REST', 'EQUIP', 'EAT_CARRIED'}, label + ': unexpected target')
        require(agent_position(target, label + '.target') in observed_positions, label + ': target was not observed')
    else:
        require(not required_target, label + ': missing action target')
    count = integer(value['count'], label + '.count', 0, 64)
    if kind in {'WITHDRAW', 'CRAFT', 'PLACE', 'EQUIP', 'EAT_CARRIED'}:
        item = agent_resource(value['resourceId'], label + '.resourceId')
        require(count >= 1 if kind == 'WITHDRAW' else count == 1, label + ': invalid operation count')
        if kind == 'EQUIP':
            require(item in AGENT_TOOL_USES, label + ': unsupported equipped tool')
        if kind == 'EAT_CARRIED':
            require(item in {'minecraft:bread', 'minecraft:sweet_berries', 'minecraft:apple'},
                    label + ': unsupported carried food')
    else:
        require(value['resourceId'] == '' and count == 0, label + ': unexpected action parameters')


def agent_experience(value, resident, tick, version, label):
    agent_object(value, ('ownerId', 'episodes'), label)
    require(value['ownerId'] == resident['id'], label + ': experience owner mismatch')
    episodes = agent_list(value['episodes'], 8, label + '.episodes')
    previous = None
    for index, episode in enumerate(episodes):
        path = label + '.episodes[' + str(index) + ']'
        agent_object(episode, ('sequence', 'controllerId', 'before', 'action', 'accepted', 'after', 'result'), path)
        sequence = integer(episode['sequence'], path + '.sequence', 1, resident['agentSequence'])
        agent_controller_id(episode['controllerId'], path + '.controllerId')
        before, positions = agent_scene(episode['before'], resident['id'], version, path + '.before')
        agent_action(episode['action'], version, positions, path + '.action')
        accepted = agent_body(episode['accepted'], version, path + '.accepted')
        require(before['tick'] <= accepted['tick'] <= tick and before['needs']['health'] > 0
                and accepted['needs']['health'] > 0, path + ': invalid accepted body chronology or life')
        result, after = episode['result'], episode['after']
        require(result in ('ACCEPTED', 'COMPLETED', 'CANCELLED', 'DIED'), path + ': unknown result')
        if result == 'ACCEPTED':
            require(after is None, path + ': accepted action already has an outcome')
        else:
            agent_body(after, version, path + '.after')
            require(accepted['tick'] <= after['tick'] <= tick, path + ': invalid outcome chronology')
            if result == 'DIED':
                require(after['needs']['health'] == 0 and resident['health'] == 0, path + ': death outcome requires terminal body')
        if previous is not None:
            require(previous['sequence'] < sequence and previous['after'] is not None and previous['result'] != 'DIED'
                    and previous['after']['tick'] <= accepted['tick'], path + ': overlapping or posthumous episode')
        previous = episode
    require(not episodes or episodes[-1]['sequence'] == resident['agentSequence'], label + ': latest sequence mismatch')
    if resident['health'] == 0:
        require(not episodes or episodes[-1]['result'] != 'ACCEPTED', label + ': deceased resident has pending experience')


def agent_controller_id(value, label):
    agent_text(value, label, 96)
    require(re.fullmatch(r'[A-Za-z0-9_.:-]+', value) is not None, label + ': invalid controller identifier')


def personal_digest(value, label, empty=False):
    require(type(value) is str and (empty and value == '' or re.fullmatch(r'[0-9a-f]{64}', value) is not None),
            label + ': expected canonical digest')


def personal_contract(value, label, schema=16):
    """Shape only; unknown rule/feature/base hashes are not made executable by this audit."""
    agent_object(value, ('modelVersion', 'baseHash', 'featureHash', 'featureCount', 'ruleHash'), label)
    integer(value['modelVersion'], label + '.modelVersion', 1, 16)
    integer(value['featureCount'], label + '.featureCount', 1, 320 if schema >= 18 else 256)
    for field in ('baseHash', 'featureHash', 'ruleHash'):
        personal_digest(value[field], label + '.' + field)
    return value


def personal_controller(contract):
    return 'local-v' + str(contract['modelVersion']) + ':' + contract['baseHash']


def personal_number(value, label, bound):
    # Check magnitude before converting a potentially huge JSON integer to float.
    require(type(value) in (int, float) and -bound <= value <= bound and math.isfinite(value),
            label + ': invalid bounded finite number')
    return value


def personal_vector(value, count, label, residual=False):
    agent_list(value, 320, label)
    require(len(value) == count, label + ': vector length differs from contract')
    total = 0.0
    for index, item in enumerate(value):
        total += abs(personal_number(item, label + '[' + str(index) + ']', .15 + 1e-12 if residual else 1))
    require(not residual or total <= .15 + 1e-12, label + ': residual exceeds L1 bound')


def personal_state(value, resident, tick, label, schema=16):
    """Strict saved v1 shape and exact own episode evidence; never evaluate the reward rule."""
    if value is None:
        return
    agent_object(value, ('version', 'ownerId', 'contract', 'revision', 'lastResolvedSequence', 'updates',
                         'status', 'residual', 'pending', 'lastUpdateHash'), label)
    integer(value['version'], label + '.version', 1, 1)
    require(type(value['ownerId']) is str and value['ownerId'] == resident['id'], label + ': personal owner mismatch')
    contract = personal_contract(value['contract'], label + '.contract', schema)
    revision = integer(value['revision'], label + '.revision')
    resolved = integer(value['lastResolvedSequence'], label + '.lastResolvedSequence', 0, resident['agentSequence'])
    updates = integer(value['updates'], label + '.updates', 0, 10_000)
    require(updates <= revision and updates <= resolved, label + ': inconsistent update counters')
    status = value['status']
    require(type(status) is str and status in ('ACTIVE', 'CAPPED', 'DEAD'), label + ': unknown status')
    require(status == 'DEAD' or (status == 'CAPPED') == (updates == 10_000), label + ': cap status disagrees with count')
    dead = resident['health'] == 0
    require((status == 'DEAD') == dead, label + ': personal and physical terminal states differ')
    personal_vector(value['residual'], contract['featureCount'], label + '.residual', residual=True)
    personal_digest(value['lastUpdateHash'], label + '.lastUpdateHash', empty=True)
    episodes = resident['agentExperience']['episodes']  # Domain checked before this function.
    if episodes:
        latest = episodes[-1]
        latest_death = latest['result'] == 'DIED' or latest['after'] is not None and latest['after']['needs']['health'] == 0
        require(dead or not latest_death, label + ': living personal state has terminal memory')
        require(not dead or latest['result'] != 'ACCEPTED', label + ': dead owner retains unfinished physical episode')
    pending = value['pending']
    if pending is None:
        return
    path = label + '.pending'
    agent_object(pending, ('receipt', 'acceptedBody'), path)
    receipt = agent_object(pending['receipt'], ('ownerId', 'contract', 'expectedRevision', 'sequence',
        'observedBody', 'action', 'features', 'baseScore'), path + '.receipt')
    personal_contract(receipt['contract'], path + '.receipt.contract', schema)
    require(type(receipt['ownerId']) is str and receipt['ownerId'] == value['ownerId']
            and receipt['contract'] == contract, path + ': foreign receipt owner/contract')
    expected = integer(receipt['expectedRevision'], path + '.receipt.expectedRevision', 0, 2**63 - 2)
    sequence = integer(receipt['sequence'], path + '.receipt.sequence', 1, resident['agentSequence'])
    require(sequence > resolved and expected < revision and (dead or expected == revision - 1),
            path + ': stale or future receipt sequence/revision')
    personal_vector(receipt['features'], contract['featureCount'], path + '.receipt.features')
    personal_number(receipt['baseScore'], path + '.receipt.baseScore', 1_000_000_000)
    try:
        before = agent_body(receipt['observedBody'], 16, path + '.receipt.observedBody')
        accepted = agent_body(pending['acceptedBody'], 16, path + '.acceptedBody')
    except OverflowError as error:
        raise ValueError(path + ': unbounded body number') from error
    require(before['tick'] <= accepted['tick'] <= tick and before['needs']['health'] > 0
            and accepted['needs']['health'] > 0, path + ': invalid accepted body chronology/life')
    episode = next((item for item in episodes if item['sequence'] == sequence), None)
    require(episode is not None, path + ': exact pending personal episode missing')
    positions = {agent_position(block['position'], path + '.observedPosition') for block in episode['before']['blocks']}
    agent_action(receipt['action'], schema, positions, path + '.receipt.action')
    require(episode['controllerId'] == personal_controller(contract) and episode['action'] == receipt['action']
            and episode['before']['body'] == before and episode['accepted'] == accepted,
            path + ': receipt differs from accepted own physical evidence')
    death = episode['result'] == 'DIED' or episode['after'] is not None and episode['after']['needs']['health'] == 0
    require(dead or not death, path + ': living owner references death')
    require(not dead or episode['result'] != 'ACCEPTED', path + ': dead owner retains unfinished physical episode')


def personal_transition(before, after, label):
    """Sampled structural continuity only, not proof of the intervening update computation."""
    if before is None:
        return  # Enrollment and unobserved work may have occurred between samples.
    require(after is not None, label + ': retained personal state was erased')
    require(before['contract'] == after['contract'], label + ': life changed its recorded contract')
    for field in ('revision', 'lastResolvedSequence', 'updates'):
        require(after[field] >= before[field], label + ': personal counter moved backwards: ' + field)
    delta = after['updates'] - before['updates']
    require(delta <= after['revision'] - before['revision']
            and delta <= after['lastResolvedSequence'] - before['lastResolvedSequence'], label + ': inconsistent counter progression')
    require(delta > 0 or before['residual'] == after['residual'], label + ': parameters changed without a recorded update')
    if after['revision'] == before['revision']:
        saturated_death = before['revision'] == 2**63 - 1 and before['status'] != 'DEAD' and after['status'] == 'DEAD'
        require(before == after or saturated_death and all(before[key] == after[key] for key in before if key != 'status'),
                label + ': personal state changed without a revision')
    if before['pending'] is not None:
        prior = before['pending']['receipt']['sequence']
        if after['pending'] is not None and after['pending']['receipt']['sequence'] == prior:
            require(before['pending'] == after['pending'], label + ': accepted personal evidence was rewritten')
        else:
            require(after['lastResolvedSequence'] >= prior, label + ': pending sample disappeared without resolution')


def agent_farming_operation(state, resident, label):
    """Schema15 active-task evidence only: never infer real support, top-face visibility or growth."""
    till = resident['task'] == 'AGENT_TILL'
    target = agent_position(resident.get('target'), label + '.target')
    companion = agent_position(resident.get('destination'), label + '.destination')
    require(companion == (target[0], target[1] + (1 if till else -1), target[2]),
            label + ': farming requires exact adjacent support/air pair')
    require('recipe' in resident and resident['recipe'] is None,
            label + ': farming cannot carry recipe metadata')
    integer(resident.get('work'), label + '.work', 0, 2**31 - 1)
    integer(resident.get('stalled'), label + '.stalled', 0, 2**31 - 1)
    agent_items(resident.get('cargo'), label + '.cargo')
    require('material' in resident, label + ': farming material must be explicit')
    material = resident['material']
    if till:
        require(material is None, label + ': tilling cannot carry a material parameter')
        require(any(item.endswith('_hoe') for item in resident['tools']),
                label + ': tilling requires an equipped hoe')
    else:
        require(type(material) is str and material in AGENT_PLANT_ITEMS,
                label + ': unsupported planting material')
        require(resident['cargo'].get(material, 0) >= 1, label + ': planting requires own paid item')
    episodes = resident['agentExperience']['episodes']  # Exact shape/owner/chronology already validated.
    require(bool(episodes), label + ': farming requires accepted personal evidence')
    episode = episodes[-1]
    action = episode['action']
    require(episode['result'] == 'ACCEPTED' and resident['actionResult'] == 'ACCEPTED'
            and episode['controllerId'] == state['controllerId']
            and episode['sequence'] == resident['agentSequence'],
            label + ': farming task contradicts accepted controller/sequence/result')
    require(action['kind'] == ('TILL' if till else 'PLACE')
            and action['resourceId'] == ('' if till else material)
            and action['count'] == (0 if till else 1)
            and action['target'] == resident['target'],
            label + ': farming task contradicts accepted action')
    retained = {agent_position(cell['position'], label + '.retainedPosition')
                for cell in episode['before']['blocks']}
    require(companion in retained, label + ': farming companion was not retained from its own observation')


def spatial_memory(value, resident, tick, label):
    agent_object(value, ('version', 'ownerId', 'lastProcessedSequence', 'dead', 'cells'), label)
    integer(value['version'], label + '.version', 1, 1)
    require(value['ownerId'] == resident['id'], label + ': foreign owner')
    integer(value['lastProcessedSequence'], label + '.lastProcessedSequence', 0, resident['agentSequence'])
    dead = boolean(value['dead'], label + '.dead')
    require(dead == (resident['health'] == 0), label + ': death marker disagrees with physical life')
    positions = set()
    for index, cell in enumerate(agent_list(value['cells'], 64, label + '.cells')):
        path = label + '.cells[' + str(index) + ']'
        agent_object(cell, ('position', 'lastSeenTick', 'visitCount'), path)
        position = agent_position(cell['position'], path + '.position')
        require(position not in positions, path + ': duplicate remembered cell')
        positions.add(position)
        integer(cell['lastSeenTick'], path + '.lastSeenTick', 0, tick)
        integer(cell['visitCount'], path + '.visitCount', 1, 255)
    require(sum(cell['visitCount'] for cell in value['cells']) <= value['lastProcessedSequence'],
            label + ': more terminal observations than processed actions')


def agent_domain(state, label):
    version = state['version']
    for field, introduced in (('controller', 11), ('controllerId', 11), ('agentBlocks', 12), ('personalLearningEnabled', 16)):
        require((field in state) == (version >= introduced), label + ': ' + field + ' requires schema' + str(introduced))
    if version >= 11:
        require(state['controller'] in ('BASELINE', 'AGENT'), label + ': unknown controller')
        agent_controller_id(state['controllerId'], label + '.controllerId')
    learning_enabled, common_contract = False, None
    if version >= 16:
        learning_enabled = boolean(state['personalLearningEnabled'], label + '.personalLearningEnabled')
        require(not learning_enabled or state['controller'] == 'AGENT'
                and re.fullmatch(r'local-v(?:[1-9]|1[0-6]):[0-9a-f]{64}', state['controllerId']) is not None,
                label + ': enabled personal learning requires a recorded local AGENT identity')
    if version >= 12:
        positions = set()
        for index, block in enumerate(agent_list(state['agentBlocks'], 256, label + '.agentBlocks')):
            path = label + '.agentBlocks[' + str(index) + ']'
            agent_object(block, ('position', 'block'), path)
            pos = agent_position(block['position'], path + '.position')
            require(pos not in positions and block['block'] in AGENT_PLACED_BLOCKS, path + ': duplicate or unsupported paid block')
            positions.add(pos)
    for resident in state['residents']:
        path = label + '.' + resident['id']
        for field, introduced in (('agentSequence', 11), ('decisionSource', 11), ('actionResult', 11),
                                  ('agentCount', 12), ('agentExperience', 13), ('witnessMemory', 14), ('environmentalBurden', 14),
                                  ('personalLearning', 16), ('spatialMemory', 17)):
            require((field in resident) == (version >= introduced), path + ': ' + field + ' requires schema' + str(introduced))
        task = resident.get('task', '')
        task_version = {'AGENT_MOVE': 11, 'AGENT_WITHDRAW': 12, 'AGENT_CRAFT': 12, 'AGENT_PLACE': 12,
                        'AGENT_EQUIP': 14, 'AGENT_MINE': 14, 'AGENT_TILL': 15, 'AGENT_PLANT': 15,
                        'AGENT_EAT_CARRIED': 18}
        if isinstance(task, str) and task.startswith('AGENT_'):
            require(task in task_version and version >= task_version[task], path + ': task absent from schema')
            require(state['controller'] == 'AGENT' and resident['decisionSource'] == 'AGENT', path + ': missing agent provenance')
        if version < 11:
            continue
        require(re.fullmatch(r'resident-(?:[1-9]|[12][0-9]|3[0-2])', resident['id']) is not None, path + ': invalid resident identity')
        agent_text(task, path + '.task', 128)
        agent_equipment(dict(known=True, remainingUses=resident.get('tools')), path + '.tools')
        integer(resident['agentSequence'], path + '.agentSequence', 0, 2**63 - 2)
        require(resident['decisionSource'] in ('BASELINE', 'AGENT', 'OPERATOR'), path + ': invalid decisionSource')
        require(resident['actionResult'] in ('NONE', 'ACCEPTED', 'COMPLETED', 'CANCELLED', 'REJECTED'), path + ': invalid actionResult')
        if resident['health'] == 0:
            require(task in ('', 'IDLE') and resident['actionResult'] != 'ACCEPTED', path + ': deceased resident has active action')
        if version >= 12:
            operations = {'AGENT_WITHDRAW', 'AGENT_CRAFT', 'AGENT_PLACE', 'AGENT_EQUIP', 'AGENT_PLANT', 'AGENT_EAT_CARRIED'}
            integer(resident['agentCount'], path + '.agentCount', 1 if task in operations else 0,
                    64 if task == 'AGENT_WITHDRAW' else 1 if task in operations else 0)
        if task in task_version:
            agent_position(resident.get('target'), path + '.target')
            if task == 'AGENT_WITHDRAW':
                require(resident['target'] == state.get('stockpile'), path + ': withdrawal requires own managed stockpile')
                agent_resource(resident.get('material'), path + '.material')
            if task == 'AGENT_PLACE':
                require(resident.get('material') in AGENT_PLACED_BLOCKS, path + ': unsupported placement material')
            if task == 'AGENT_EQUIP':
                require(resident.get('material') in AGENT_TOOL_USES, path + ': unsupported equipped material')
            if task == 'AGENT_EAT_CARRIED':
                require(resident.get('material') in {'minecraft:bread', 'minecraft:sweet_berries', 'minecraft:apple'},
                        path + ': unsupported carried food')
                require(resident.get('cargo', {}).get(resident['material'], 0) >= 1,
                        path + ': active carried-food operation lacks its owned food')
            if task == 'AGENT_CRAFT':
                recipe = agent_resource(resident.get('recipe'), path + '.recipe')
                require(recipe != 'genesis:sawn_planks' and not recipe.startswith('genesis:smelt_'),
                        path + ': agent crafting cannot claim powered processing')
        if version >= 13:
            agent_experience(resident['agentExperience'], resident, state['tick'], version, path + '.agentExperience')
        if version >= 16:
            personal = resident['personalLearning']
            personal_state(personal, resident, state['tick'], path + '.personalLearning', version)
            if learning_enabled and resident['health'] > 0:
                require(personal is not None and personal_controller(personal['contract']) == state['controllerId'],
                        path + ': enabled living owner lacks matching recorded personal contract')
                require(common_contract is None or common_contract == personal['contract'],
                        path + ': enabled living owners disagree on full recorded contract')
                common_contract = personal['contract']
        if version >= 17:
            spatial_memory(resident['spatialMemory'], resident, state['tick'], path + '.spatialMemory')
        if version >= 15 and task in ('AGENT_TILL', 'AGENT_PLANT'):
            agent_farming_operation(state, resident, path)
        if version >= 18 and task == 'AGENT_EAT_CARRIED':
            agent_carried_food_operation(state, resident, path)
        if version >= 14:
            agent_witness(resident['witnessMemory'], resident['id'], state['tick'], path + '.witnessMemory')
            burden = agent_object(resident['environmentalBurden'], ('version', 'load'), path + '.environmentalBurden')
            integer(burden['version'], path + '.environmentalBurden.version', 1, 1)
            integer(burden['load'], path + '.environmentalBurden.load', 0, 24000)


def agent_carried_food_operation(state, resident, label):
    """Require the actual accepted own item; this audit never authorizes an operation."""
    material = resident['material']
    require(resident.get('destination') is None, label + ': own food cannot target a destination')
    episodes = resident['agentExperience']['episodes']
    require(bool(episodes), label + ': own food lacks accepted experience')
    episode = episodes[-1]
    require(episode['result'] == 'ACCEPTED' and resident['actionResult'] == 'ACCEPTED'
            and episode['controllerId'] == state['controllerId']
            and episode['sequence'] == resident['agentSequence'], label + ': own food acceptance mismatch')
    require(episode['action'] == dict(kind='EAT_CARRIED', target=None, resourceId=material, count=1),
            label + ': own food differs from accepted action')
    require(episode['before']['body']['cargo'].get(material, 0) >= 1
            and episode['accepted']['cargo'].get(material, 0) >= 1,
            label + ': own food was not owned when observed and accepted')


def agent_transition(previous, current, label):
    """Only compare observations actually present; missing intermediate events are not inferred."""
    if previous['version'] < 11 and current['version'] < 11:
        return
    require(previous['version'] == current['version'], label + ': agent schema changed during recording')
    old_by_id = {resident['id']: resident for resident in previous['residents']}
    for resident in current['residents']:
        old = old_by_id.get(resident['id'])
        if old is None:
            continue
        path = label + '.' + resident['id']
        require(resident['agentSequence'] >= old['agentSequence'], path + ': agent sequence moved backwards')
        if old['health'] == 0:
            require(resident['health'] == 0, path + ': permanent death was reversed')
            for field in ('agentSequence', 'agentExperience', 'witnessMemory', 'environmentalBurden', 'resourceMemory', 'personalLearning', 'spatialMemory'):
                require(old.get(field) == resident.get(field), path + ': deceased personal record changed: ' + field)
            # Estates may legitimately transfer cargo; do not freeze all inventories here.
        if current['version'] >= 13:
            prior = {episode['sequence']: episode for episode in old['agentExperience']['episodes']}
            for episode in resident['agentExperience']['episodes']:
                was = prior.get(episode['sequence'])
                if was is None:
                    continue
                for field in ('controllerId', 'before', 'action', 'accepted'):
                    require(was[field] == episode[field], path + ': accepted experience was rewritten')
                if was['result'] != 'ACCEPTED':
                    require(was == episode, path + ': confirmed experience was rewritten')
        if current['version'] >= 14:
            before, after = old['witnessMemory'], resident['witnessMemory']
            require(after['nextSequence'] >= before['nextSequence'], path + ': witness sequence moved backwards')
            prior = {event['sequence']: event for event in before['events']}
            for event in after['events']:
                require(event['sequence'] not in prior or prior[event['sequence']] == event, path + ': witnessed event was rewritten')
        if current['version'] >= 16:
            personal_transition(old['personalLearning'], resident['personalLearning'], path + '.personalLearning')
        if current['version'] >= 17:
            before, after = old['spatialMemory'], resident['spatialMemory']
            require(after['lastProcessedSequence'] >= before['lastProcessedSequence'], path + ': spatial watermark moved backwards')
            if after['lastProcessedSequence'] == before['lastProcessedSequence']:
                require(after['cells'] == before['cells'], path + ': spatial observations changed without a new terminal action')


def snapshot_metrics(state, label):
    require(isinstance(state, dict), label + ': snapshot must be an object')
    integer(state.get('version'), label + '.version', 7, 18)
    integer(state.get('tick'), label + '.tick')
    boolean(state.get('paused'), label + '.paused')
    require(state['version'] != 7 or 'needs' not in state, label + ': schema7 cannot contain a needs profile')
    needs = profile(state.get('needs'), label + '.needs')
    require(state['version'] < 8 or needs is not None, label + f': schema{state["version"]} lacks needs')
    if state['version'] >= 9:
        autonomous = boolean(state.get('autonomousDevelopment'), label + '.autonomousDevelopment')
        integer(state.get('lastDevelopmentPlanTick'), label + '.lastDevelopmentPlanTick', 0, state['tick'])
        developing = boolean(state.get('developing'), label + '.developing')
        require(not autonomous or developing, label + ': autonomous development requires an established plan')
    else:
        require('autonomousDevelopment' not in state and 'lastDevelopmentPlanTick' not in state,
                label + ': legacy snapshot contains schema9 autonomy fields')
    residents = state['residents']
    people = state['society']['people']
    require(isinstance(residents, list) and 1 <= len(residents) <= 32, label + ': population outside 1..32')
    require(isinstance(people, list), label + ': invalid biography list')
    resident_ids = [resident['id'] for resident in residents]
    people_ids = [person['id'] for person in people]
    require(len(set(resident_ids)) == len(resident_ids) and set(resident_ids) == set(people_ids)
            and len(people_ids) == len(resident_ids), label + ': resident/biography identity mismatch')
    alive = []
    living_ids = set()
    for resident in residents:
        if state['version'] >= 9:
            resource_memory(resident.get('resourceMemory'), resident['id'], state['tick'],
                            label + '.' + resident['id'] + '.resourceMemory')
        else:
            require('resourceMemory' not in resident, label + ': legacy snapshot contains schema9 personal memory')
        for field in ('health', 'hunger', 'thirst', 'fatigue'):
            number(resident[field], label + '.' + field, 0, 100)
        if resident['health'] > 0:
            alive.append(resident)
            living_ids.add(resident['id'])
    children = 0
    for person in people:
        is_alive = boolean(person['alive'], label + '.biography.alive')
        require(is_alive == (person['id'] in living_ids), label + ': biography/resident alive mismatch')
        age = integer(person['biology']['ageMonths'], label + '.ageMonths')
        children += is_alive and age < 216  # BiologicalProfile.ADULT_AGE_MONTHS.
    agent_domain(state, label)
    development_domain(state, label)
    result = dict(tick=state['tick'], alive=len(alive), registered=len(residents), children=children,
                  placed_shelter_records=len(state['built']), placed_development_records=len(state['developmentBuilt']),
                  paused=state['paused'])
    if state['version'] >= 16:
        saved = [resident['personalLearning'] for resident in residents if resident['personalLearning'] is not None]
        result.update(personalLearningEnabled=state['personalLearningEnabled'], recordedPersonalStates=len(saved),
                      recordedPendingSamples=sum(item['pending'] is not None for item in saved),
                      recordedPersonalUpdates=sum(item['updates'] for item in saved),
                      recordedDeadPersonalStates=sum(item['status'] == 'DEAD' for item in saved))
    for field in ('health', 'hunger', 'thirst', 'fatigue'):
        result['mean_' + field] = sum(resident[field] for resident in alive) / max(1, len(alive))
    require(isinstance(state['history'], list) and len(state['history']) <= 2000
            and all(isinstance(entry, str) for entry in state['history']),
            label + ': invalid history')
    for counter in ('initialItems', 'produced', 'consumed', 'crafted', 'imported', 'exported'):
        require(isinstance(state.get(counter), dict), label + ': missing ledger ' + counter)
        for key, count in state[counter].items():
            integer(count, label + '.' + counter + '.' + key)
    return result


def development_domain(state, label):
    """Check schema10 recorded construction/aid claims, never world blocks or paid provenance."""
    new_tasks = {'TAKE_MECHANICAL', 'PLACE_MECHANICAL', 'TAKE_AID_FOOD', 'FEED_ADULT'}
    registered_ids = {resident['id'] for resident in state['residents']}
    old_recipes = {'minecraft:' + item for item in ('oak_planks', 'stick', 'crafting_table', 'oak_slab',
                   'barrel', 'wooden_hoe', 'wooden_axe', 'wooden_pickaxe', 'bread', 'stone_hoe',
                   'stone_axe', 'stone_pickaxe', 'iron_hoe', 'iron_axe', 'iron_pickaxe', 'furnace')}
    old_recipes.add('genesis:sawn_planks')
    old_recipes.update('genesis:smelt_' + family + '_' + str(size)
                       for family in ('iron', 'copper', 'gold', 'stone') for size in range(1, 9))
    current = state['version'] >= 10
    require(('mechanicalPlan' in state) == current, label + ': mechanicalPlan belongs to schema10 and must be explicit')
    plan = state.get('mechanicalPlan')

    def point(value, path):
        require(isinstance(value, dict) and set(value) == {'x', 'y', 'z'}, path + ': invalid position shape')
        return (integer(value['x'], path + '.x', -(2**31), 2**31 - 1),
                integer(value['y'], path + '.y', -(2**31), 2**31 - 2),
                integer(value['z'], path + '.z', -(2**31), 2**31 - 1))

    def points(value, path, limit):
        require(isinstance(value, list) and len(value) <= limit, path + ': invalid position list')
        result = [point(value, path + '[' + str(index) + ']') for index, value in enumerate(value)]
        require(len(set(result)) == len(result), path + ': duplicate position')
        return result

    machine = shaft = None
    if plan is not None:
        path = label + '.mechanicalPlan'
        require(isinstance(plan, dict) and set(plan) == {'machine', 'shaft', 'water', 'axis', 'machinePaid', 'shaftPaid'},
                path + ': invalid plan shape')
        require(state.get('developing') is True, path + ': development must be enabled')
        machine, shaft, water = (point(plan.get(key), path + '.' + key) for key in ('machine', 'shaft', 'water'))
        require(plan['axis'] in ('X', 'Z'), path + ': expected horizontal axis')
        boolean(plan['machinePaid'], path + '.machinePaid'); boolean(plan['shaftPaid'], path + '.shaftPaid')
        dx, dz = shaft[0] - machine[0], shaft[2] - machine[2]
        require(machine[1] == shaft[1] == water[1] and abs(dx) + abs(dz) == 1
                and (dx != 0 if plan['axis'] == 'X' else dz != 0)
                and water[0] == machine[0] - dx and water[2] == machine[2] - dz,
                path + ': expected adjacent coaxial water-machine-shaft')
        require(machine == point(state.get('sawmill'), path + '.sawmill'), path + ': sawmill mismatch')
        stock = point(state.get('stockpile'), path + '.stockpile')
        protected = {stock}
        for key in ('exchangeInput', 'exchangeOutput', 'quarryCenter', 'smelter'):
            require(key in state, path + ': missing protected infrastructure field ' + key)
            if state[key] is not None:
                protected.add(point(state[key], path + '.' + key))

        def reserve_layout(layout, location, retired=False):
            protected.update(points(layout.get('shelterBlocks'), location + '.shelterBlocks', 96))
            if retired:
                protected.update(points(layout.get('retiredBlocks'), location + '.retiredBlocks', 4096))
            cells = layout.get('developmentPlan')
            require(isinstance(cells, list) and len(cells) <= 28, location + ': invalid development plan')
            for cell in cells:
                require(isinstance(cell, dict), location + ': invalid development cell')
                protected.add(point(cell.get('position'), location + '.developmentPlan.position'))
            for soil in points(layout.get('farmPlots'), location + '.farmPlots', 40):
                protected.add(soil); protected.add((soil[0], soil[1] + 1, soil[2]))

        reserve_layout(state, label, retired=True)
        require('relocation' in state, path + ': missing relocation field')
        if state['relocation'] is not None:
            moving = state['relocation']
            require(isinstance(moving, dict), path + ': invalid relocation')
            for key in ('target', 'workbench'):
                protected.add(point(moving.get(key), path + '.relocation.' + key))
            reserve_layout(moving, path + '.relocation')
        for cell in (machine, shaft, water):
            delta = [a - b for a, b in zip(cell, stock)]
            require(-30_000_000 <= cell[0] < 30_000_000 and -30_000_000 <= cell[2] < 30_000_000
                    and abs(delta[1]) <= 12 and sum(value**2 for value in delta) <= 24**2,
                    path + ': all cells must be within stock radius24/vertical12/world bounds')
            require(cell not in protected, path + ': overlaps protected infrastructure or crop cell')
    for resident in state['residents']:
        path = label + '.' + resident['id']
        task, recipe = resident.get('task'), resident.get('recipe')
        require(task is None or isinstance(task, str), path + ': invalid task type')
        require(recipe is None or isinstance(recipe, str) and recipe in old_recipes | ({'minecraft:stonecutter'} if current else set()),
                path + ': unknown recipe for schema')
        require(current or task not in new_tasks, path + ': legacy snapshot contains schema10 task')
        if task not in new_tasks:
            continue
        require(recipe is None, path + ': new task cannot carry recipe metadata')
        cargo = resident.get('cargo')
        require(isinstance(cargo, dict), path + ': cargo must be explicit object')
        for item, count in cargo.items():
            require(isinstance(item, str), path + ': invalid cargo identifier')
            integer(count, path + '.cargo.' + item, 1, 2**31 - 1)
        point(resident.get('target'), path + '.target')
        if task in ('TAKE_MECHANICAL', 'PLACE_MECHANICAL'):
            require(plan is not None, path + ': mechanical task requires plan')
            material = resident.get('material')
            require(material in ('minecraft:stonecutter', 'minecraft:oak_log'), path + ': invalid mechanical material')
            site = machine if material == 'minecraft:stonecutter' else shaft
            if task == 'TAKE_MECHANICAL':
                require(resident['target'] == state['stockpile'] and not cargo
                        and point(resident.get('destination'), path + '.destination') == site,
                        path + ': mechanical pickup requires stockpile, part destination and empty cargo')
            else:
                require(point(resident['target'], path + '.target') == site and 'destination' in resident
                        and resident['destination'] is None and cargo == {material: 1},
                        path + ': mechanical placement requires part target and exactly one paid material')
        else:
            target = resident.get('careTarget')
            # Native death may precede task cancellation. Cargo must survive the saved transient.
            require(isinstance(target, str) and target != resident['id'] and target in registered_ids,
                    path + ': aid requires another registered recipient')
            require('material' in resident and resident['material'] is None, path + ': aid cannot carry material metadata')
            require(not cargo if task == 'TAKE_AID_FOOD' else len(cargo) == 1
                    and next(iter(cargo)) in ('minecraft:bread', 'minecraft:apple', 'minecraft:sweet_berries')
                    and next(iter(cargo.values())) == 1, path + ': aid cargo is inconsistent with task')


def same_metrics(row, metrics):
    return all(math.isclose(row[key], metrics[key], rel_tol=1e-10, abs_tol=1e-8)
               if key.startswith('mean_') else row[key] == metrics[key] for key in STATE_CSV_COLUMNS)


def csv_rows(raw):
    table = csv.DictReader(io.StringIO(raw.decode('utf-8'), newline=''))
    require(table.fieldnames == COLUMNS, 'metrics.csv: unexpected header')
    rows = []
    for index, row in enumerate(table):
        require(index < MAX_ROWS and None not in row and all(value is not None for value in row.values()),
                'metrics.csv: malformed row or audit row limit exceeded')
        for key in COLUMNS:
            if key == 'paused':
                require(row[key] in ('true', 'false'), 'metrics.csv: invalid paused value')
                row[key] = row[key] == 'true'
            elif key.startswith('mean_') or key == 'elapsed_wall_seconds':
                row[key] = number(float(row[key]), 'metrics.csv.' + key, 0, 100 if key.startswith('mean_') else math.inf)
            else:
                require(re.fullmatch(r'\d+', row[key]) is not None, 'metrics.csv: invalid integer spelling')
                row[key] = integer(int(row[key]), 'metrics.csv.' + key)
        require(0 <= row['children'] <= row['alive'] <= row['registered'] <= 32, 'metrics.csv: invalid population')
        if row['alive'] == 0:
            require(all(row['mean_' + field] == 0 for field in ('health', 'hunger', 'thirst', 'fatigue')),
                    'metrics.csv: extinct mean is nonzero')
        if rows:
            require(row['tick'] >= rows[-1]['tick'] and row['elapsed_wall_seconds'] >= rows[-1]['elapsed_wall_seconds'],
                    'metrics.csv: clock moved backwards')
            require(row['registered'] >= rows[-1]['registered'], 'metrics.csv: registered lifetime population decreased')
        rows.append(row)
    return rows


def ndjson(raw, label, with_raw=False):
    require(not raw or raw.endswith(b'\n'), label + ': truncated last line')
    # The artifact bytes are bounded once at input; do not also retain split lines
    # and every parsed context. Only the current line/object is live here.
    for index, line in enumerate(io.BytesIO(raw)):
        require(index < MAX_ROWS, label + ': audit row limit exceeded')
        value = parse_json(line, label + ':' + str(index + 1))
        yield (value, line) if with_raw else value


def check_complete(raw, report):
    meta, end = (parse_json(raw[name], name) for name in ('metadata.json', 'summary.json'))
    require(meta.get('formatVersion') == end.get('formatVersion') == 1, 'Unsupported recorder format')
    require(meta.get('kind') == 'physical Minecraft observations; not a headless replay or gameplay video',
            'Unexpected evidence kind')
    first = integer(meta['firstTick'], 'metadata.firstTick')
    last = integer(end['lastTick'], 'summary.lastTick', first)
    require(end['firstTick'] == first and integer(end['activeTicks'], 'summary.activeTicks') == last - first,
            'summary: tick totals disagree')
    requested = integer(meta['requestedActiveTicks'], 'requestedActiveTicks', 1200, 72000)
    require(requested % 1200 == 0 and meta['wallTimeLimitSeconds'] == requested / 10 + 60,
            'metadata: inconsistent active/wall duration limits')
    require(meta['sampleIntervalServerTicks'] == 20 and meta['snapshotIntervalActiveTicks'] == 1200,
            'metadata: unknown sampling contract')
    integer(meta['worldSeed'], 'worldSeed', -(2**63))
    require(isinstance(meta['dimension'], str), 'metadata.dimension must be a string')
    limit = integer(meta['maxBytes'], 'maxBytes', 256 * 1024, MAX_BYTES)
    require(sum(map(len, raw.values())) <= limit, 'Recording exceeds declared byte limit')
    require(integer(end['bytesBeforeSummary'], 'bytesBeforeSummary') == sum(len(value) for name, value in raw.items() if name != 'summary.json'),
            'summary: bytesBeforeSummary disagrees with artifacts')
    elapsed = number(end['elapsedWallSeconds'], 'elapsedWallSeconds')
    outcome = end['outcome']
    require(isinstance(outcome, str) and re.fullmatch(r'[A-Z][A-Z_]{0,63}', outcome)
            and outcome != 'RUNNING', 'summary: expected terminal outcome')
    if outcome == 'DURATION_REACHED':
        require(last - first >= requested, 'DURATION_REACHED before requested active ticks')
    if outcome == 'WALL_TIME_LIMIT':
        require(elapsed >= meta['wallTimeLimitSeconds'], 'WALL_TIME_LIMIT before wall limit')
    for flag in ('finalSnapshotCaptured', 'historyCompleteSinceStart', 'pausedAtFinalObservation'):
        boolean(end[flag], 'summary.' + flag)
    telemetry = TelemetryAudit()
    report['telemetry'] = telemetry.result
    rows = csv_rows(raw['metrics.csv'])
    require(len(rows) == integer(end['samples'], 'summary.samples'), 'summary: CSV sample total mismatch')
    for index, row in enumerate(rows):
        require(first <= row['tick'] <= last and row['elapsed_wall_seconds'] <= elapsed,
                'CSV sample outside final observation window')
        observe_scalar(telemetry.result['heapUsedSampleBytes'], row['heap_sample_bytes'],
                       dict(source='metrics.csv:' + str(index + 2), observedAtTick=row['tick'],
                            elapsedWallSeconds=row['elapsed_wall_seconds'], colonyPausedAtObservation=row['paused']))
    if rows:
        require(rows[0]['tick'] == first, 'First CSV sample tick differs from start')

    names = sorted(name for name in raw if name.startswith('snapshot-'))
    require(len(names) == integer(end['snapshots'], 'summary.snapshots'), 'summary: snapshot total mismatch')
    require(names == [f'snapshot-{index:04d}.json' for index in range(len(names))], 'Snapshot sequence has gaps')
    require(not end['finalSnapshotCaptured'] or bool(names), 'Claimed final snapshot is missing')
    first_state = final_state = previous = None
    snapshot_info = []
    by_tick = {}
    for row in rows:
        by_tick.setdefault(row['tick'], []).append(row)
    for index, name in enumerate(names):
        require(len(raw[name]) <= MAX_SNAPSHOT, name + ': exceeds recorder snapshot bound')
        state = parse_json(raw[name], name)
        metrics = snapshot_metrics(state, name)
        telemetry.observe_snapshot(state, name)
        tick = metrics['tick']
        require(first <= tick <= last and state['dimension'] == meta['dimension'], name + ': tick/dimension mismatch')
        if previous:
            require(tick >= previous['tick'], name + ': snapshot clock moved backwards')
            require(state['initialItems'] == previous['initialItems'], name + ': initial ledger changed')
            for field in ('produced', 'consumed', 'crafted', 'imported', 'exported'):
                require(all(state[field].get(item, 0) >= count for item, count in previous[field].items()),
                        name + ': cumulative ledger decreased: ' + field)
            agent_transition(previous, state, name)
            old = {r['id'] for r in previous['residents']}
            require(old <= {r['id'] for r in state['residents']}, name + ': registered identity disappeared')
        is_final = index == len(names) - 1 and end['finalSnapshotCaptured']
        if index == 0:
            first_state = state
            require(tick == first, name + ': initial snapshot tick mismatch')
        # finish() force-captures state after the last CSV; same-tick damage/pause is legal.
        # All other snapshots were written immediately after an actual CSV record.
        if not is_final:
            require(any(same_metrics(row, metrics) for row in by_tick.get(tick, [])),
                    name + ': snapshot/CSV population, needs or construction mismatch')
            if index:
                require(tick - previous['tick'] >= 1200, name + ': periodic snapshot occurred too early')
        else:
            final_state = state
            require(tick == last and state['paused'] == end['pausedAtFinalObservation'],
                    'Final snapshot disagrees with summary tick/pause')
        snapshot_info.append(dict(file=name, version=state['version'], needs=state.get('needs'), **metrics))
        if state['version'] >= 11:
            snapshot_info[-1].update(controller=state['controller'], controllerId=state['controllerId'])
        previous = state
    if not names:
        require(not rows and outcome in ('SIZE_LIMIT', 'SNAPSHOT_SIZE_LIMIT'), 'Missing initial snapshot outside size stop')
    if outcome in ('EXTINCT', 'DURATION_REACHED', 'WALL_TIME_LIMIT'):
        require(bool(rows) and rows[-1]['tick'] == last, outcome + ': terminal sampling row missing')
        if final_state:
            require(same_metrics(rows[-1], snapshot_metrics(final_state, 'final')),
                    outcome + ': automatic final snapshot disagrees with terminal CSV')
    if outcome == 'EXTINCT':
        require(rows[-1]['alive'] == 0 and (final_state is None or snapshot_info[-1]['alive'] == 0),
                'EXTINCT with living residents')
    elif outcome in ('DURATION_REACHED', 'WALL_TIME_LIMIT'):
        require(rows[-1]['alive'] > 0, 'Automatic duration/wall outcome should have been EXTINCT')

    events = ndjson(raw['events.ndjson'], 'events.ndjson')
    event_tick = first
    gaps = 0
    recorded_history = deque(first_state['history'] if first_state else [], maxlen=2000)
    history_events = 0
    for event in events:
        tick = integer(event['observedAtTick'], 'event.observedAtTick', first, last)
        require(tick >= event_tick, 'Event observation clock moved backwards')
        event_tick = tick
        if event['kind'] == 'HISTORY_GAP':
            gaps += 1
            recorded_history.clear()
        else:
            require(event['kind'] == 'COLONY_HISTORY' and isinstance(event.get('entry'), str), 'Unknown/malformed event')
            history_events += 1
            recorded_history.append(event['entry'])
    require(history_events == integer(end['recordedEvents'], 'recordedEvents'), 'summary: event total mismatch')
    last_event = integer(end['lastEventSampleTick'], 'lastEventSampleTick', first, last)
    require(last_event >= event_tick, 'Summary event sample precedes recorded events')
    require(not gaps or not end['historyCompleteSinceStart'], 'History gaps hidden by completeness flag')
    if end['historyCompleteSinceStart']:
        require(last_event == last, 'Complete history did not reach final observation')
        if final_state:
            final_history = final_state['history']
            require(not final_history or list(recorded_history)[-len(final_history):] == final_history,
                    'Final history disagrees with initial history plus recorded events')

    initial_needs = profile(meta.get('initialNeeds'), 'initialNeeds')
    final_needs = profile(end.get('finalNeeds'), 'finalNeeds')
    for key, value, state in (('initialNeeds', initial_needs, first_state), ('finalNeeds', final_needs, final_state)):
        if state and (key in (meta if key == 'initialNeeds' else end) or state['version'] >= 8):
            require(value == state.get('needs'), key + ': metadata/snapshot mismatch')
    has_context = 'observer-context.ndjson' in raw
    observer_count = 0
    if has_context:
        context(meta['initialObserverContext'], 'initialObserverContext', raw_member_size(raw['metadata.json'], 'initialObserverContext'))
        context(end['finalObserverContext'], 'finalObserverContext', raw_member_size(raw['summary.json'], 'finalObserverContext'))
        telemetry.observe_context(meta['initialObserverContext'], initial_needs,
                                  dict(source='metadata.initialObserverContext', observedAtTick=first, elapsedWallSeconds=0))
        complete_context = boolean(end['observerContextSamplesComplete'], 'observerContextSamplesComplete')
        previous_tick, previous_wall = first, 0
        last_observation = None
        sample_count = 0
        for index, (observation, line) in enumerate(ndjson(raw['observer-context.ndjson'], 'observer-context.ndjson', with_raw=True)):
            observer_count += 1
            tick = integer(observation['observedAtTick'], 'observer.tick', first, last)
            wall = number(observation['elapsedWallSeconds'], 'observer.elapsedWallSeconds', 0, elapsed)
            require(tick >= previous_tick and wall >= previous_wall, 'Observer clock moved backwards')
            require(observation['phase'] in ('SAMPLE', 'FINAL'), 'Unknown observer phase')
            require(last_observation is None or last_observation['phase'] != 'FINAL', 'FINAL observer is not last')
            context(observation['context'], 'observer.context', raw_member_size(line, 'context'))
            needs = profile(observation.get('needs'), 'observer.needs')
            if first_state and first_state['version'] >= 8:
                require(needs is not None, f'Schema{first_state["version"]} observer sample lacks needs')
            elif first_state and first_state['version'] == 7:
                require(needs is None, 'Schema7 observer sample cannot contain a needs profile')
            paused = end['pausedAtFinalObservation'] if observation['phase'] == 'FINAL' else None
            if observation['phase'] == 'SAMPLE':
                if sample_count < len(rows):
                    require(tick == rows[sample_count]['tick'], 'Observer SAMPLE ticks disagree with CSV')
                    paused = rows[sample_count]['paused']
                sample_count += 1
            telemetry.observe_context(observation['context'], needs,
                                      dict(source='observer-context.ndjson:' + str(index + 1), phase=observation['phase'],
                                           observedAtTick=tick, elapsedWallSeconds=wall,
                                           serverTick=observation['context'].get('serverTick'), colonyPausedAtObservation=paused),
                                      stream=True)
            previous_tick, previous_wall = tick, wall
            last_observation = observation
        require(observer_count == integer(end['observerContextSamples'], 'observerContextSamples'),
                'summary: observer sample total mismatch')
        if last_observation is not None and last_observation['phase'] == 'FINAL':
            require(last_observation['observedAtTick'] == last and last_observation['context'] == end['finalObserverContext'],
                    'Final observer differs from summary')
            require(last_observation.get('needs') == final_needs, 'Final observer needs differ from summary')
        if complete_context:
            require(last_observation is not None and last_observation['phase'] == 'FINAL', 'Complete context lacks FINAL')
            # A size stop may successfully append context but fail before the following CSV.
            require(len(rows) <= sample_count <= len(rows) + (outcome == 'SIZE_LIMIT'),
                    'Observer SAMPLE/CSV counts disagree')
        telemetry.observe_context(end['finalObserverContext'], final_needs,
                                  dict(source='summary.finalObserverContext', observedAtTick=last, elapsedWallSeconds=elapsed))
    else:
        require(not any(key in meta for key in ('initialObserverContext',))
                and not any(key in end for key in ('finalObserverContext', 'observerContextSamples')),
                'Observer metadata present but stream is missing')
    report.update(status='CONSISTENT_RECORDED_EVIDENCE', outcome=outcome, firstTick=first, lastTick=last,
                  activeTicks=last - first, requestedActiveTicks=requested, elapsedWallSeconds=elapsed,
                  samples=len(rows), historyEvents=history_events, historyGaps=gaps,
                  historyCompleteSinceStart=end['historyCompleteSinceStart'], snapshots=snapshot_info,
                  finalSnapshotCaptured=end['finalSnapshotCaptured'], observerStreamPresent=has_context,
                  observerContextSamplesComplete=end.get('observerContextSamplesComplete'),
                  observerContextSamples=observer_count, initialNeeds=initial_needs, finalNeeds=final_needs,
                  initialObserverContext=meta.get('initialObserverContext'), finalObserverContext=end.get('finalObserverContext'))
    report['telemetry'] = telemetry.finish()
    report['sampleCoverage'] = dict(
        csvFirstTick=rows[0]['tick'] if rows else None, csvLastTick=rows[-1]['tick'] if rows else None,
        maxActiveTickGap=max((right['tick'] - left['tick'] for left, right in zip(rows, rows[1:])), default=0),
        repeatedTickSamples=sum(left['tick'] == right['tick'] for left, right in zip(rows, rows[1:])),
        pausedSamples=sum(row['paused'] for row in rows))
    if snapshot_info:
        report['initialPopulation'] = {key: snapshot_info[0][key] for key in ('alive', 'registered', 'children')}
        report['alreadyDeadAtRecordingStart'] = snapshot_info[0]['registered'] - snapshot_info[0]['alive']
    if final_state:
        report['finalPopulation'] = {key: snapshot_info[-1][key] for key in ('alive', 'registered', 'children')}
        report['recordedLedgerAtFinal'] = {key: final_state[key] for key in ('initialItems', 'produced', 'consumed', 'crafted', 'imported', 'exported')}
    report['warnings'] = []
    if not has_context:
        report['warnings'].append('Legacy recorder: observer conditions were not captured.')
    if not initial_needs:
        report['warnings'].append('Needs profile was not explicitly recorded; no profile is invented.')
    if telemetry.changes.result['transitions']:
        report['warnings'].append('Observer/settings conditions changed between observations; see telemetry.settings before comparing a controlled trial.')
    if telemetry.result['observedMonitorEpochs'] > 1:
        report['warnings'].append('Monitor continuity has gaps/configuration changes; controller counters are not summed across them.')
    if telemetry.calendar.result['transitions']:
        report['warnings'].append('Biological calendar differs between snapshots; exact change time is not established by snapshots alone.')
    if not end['finalSnapshotCaptured'] or not end['historyCompleteSinceStart'] or (has_context and not end['observerContextSamplesComplete']):
        report['warnings'].append('Recording explicitly contains incomplete evidence; consistent counters do not fill the gaps.')
    if outcome in ('STOPPED_BY_OPERATOR', 'INTERRUPTED', 'SIZE_LIMIT', 'SNAPSHOT_SIZE_LIMIT', 'WALL_TIME_LIMIT'):
        report['warnings'].append('Terminal recording does not establish that requested active duration completed.')


def audit_directory(directory):
    report = dict(auditFormatVersion=2, status='INVALID', source=str(directory), errors=[], artifacts=[],
                  scope='Consistency of closed physical-recorder artifacts only', notVerified=NOT_VERIFIED)
    try:
        directory = workspace_path(directory)
        require(directory.is_dir(), 'Recording directory is missing')
        report['source'] = str(directory)
        # Do not hash/read growing streams in an active recording and call them finalized evidence.
        if not (directory / 'summary.json').is_file():
            report.update(status='INCOMPLETE', errors=['No summary.json: recording is active or interrupted before finalization.'])
            return report
        paths = list(directory.iterdir())
        require(len(paths) <= 80, 'Audit file count bound exceeded')
        allowed = {'metadata.json', 'summary.json', 'metrics.csv', 'events.ndjson', 'observer-context.ndjson'}
        raw, stamps = {}, {}
        total = 0
        for path in sorted(paths):
            workspace_path(path)
            require(path.is_file() and (path.name in allowed or re.fullmatch(r'snapshot-\d{4}\.json', path.name)),
                    'Unexpected recording artifact: ' + path.name)
            stat = path.stat()
            total += stat.st_size
            require(total <= MAX_BYTES, 'Audit input exceeds 32 MiB')
            # Bounded read also protects against a file growing after stat().
            with path.open('rb') as stream:
                data = stream.read(min(stat.st_size + 1, MAX_BYTES + 1))
            require(len(data) == stat.st_size, 'Artifact changed during audit: ' + path.name)
            raw[path.name] = data
            stamps[path.name] = (stat.st_size, stat.st_mtime_ns)
            report['artifacts'].append(dict(path=path.name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))
        require({'metadata.json', 'summary.json', 'metrics.csv', 'events.ndjson'} <= raw.keys(), 'Required recording file missing')
        check_complete(raw, report)
        require({path.name for path in directory.iterdir()} == raw.keys(), 'Recording file list changed during audit')
        for name, stamp in stamps.items():
            stat = (directory / name).stat()
            require((stat.st_size, stat.st_mtime_ns) == stamp, 'Artifact changed during audit: ' + name)
    except (ValueError, KeyError, TypeError, OSError, UnicodeError, OverflowError, RecursionError) as error:
        report['status'] = 'INVALID'
        report['errors'].append(str(error))
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('recording', type=Path)
    parser.add_argument('--output', required=True, type=Path, help='New directory inside runs/validation; never overwritten')
    args = parser.parse_args(argv)
    source = workspace_path(args.recording)
    output = workspace_path(args.output)
    require(output.is_relative_to(ROOT / 'runs' / 'validation') and not output.is_relative_to(source),
            'Output must be outside recording and under runs/validation')
    require(not output.exists(), 'Output already exists; choose a new audit directory')
    report = audit_directory(source)
    output.mkdir(parents=True, exist_ok=False)
    script_hash = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    manifest = dict(auditScriptSha256=script_hash, source=report['source'], status=report['status'], artifacts=report['artifacts'])
    for name, value in (('audit.json', report), ('artifact-manifest.json', manifest)):
        with (output / name).open('x', encoding='utf-8', newline='\n') as stream:
            json.dump(value, stream, ensure_ascii=False, indent=2, allow_nan=False)
            stream.write('\n')
    print(json.dumps(dict(status=report['status'], outcome=report.get('outcome'), errors=report['errors'], output=str(output)), ensure_ascii=False))
    return {'CONSISTENT_RECORDED_EVIDENCE': 0, 'INVALID': 2, 'INCOMPLETE': 3}[report['status']]


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(2)
