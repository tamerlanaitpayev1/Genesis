"""Read existing SocialExperiment artifacts; never advance or modify a simulation."""
from __future__ import annotations
import argparse
from collections import Counter
import csv
from html.parser import HTMLParser
import json
from pathlib import Path
import sys
from urllib.parse import unquote, urlsplit

import readiness


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_properties(path):
    return dict(line.split('=', 1) for line in path.read_text(encoding='utf-8').splitlines() if '=' in line)


def rows(path):
    with path.open(encoding='utf-8', newline='') as stream:
        return list(csv.DictReader(stream))


def has_no_social_experience(resident: dict) -> bool:
    # BeliefSystem.empty() contains every required topic with zero evidence; an
    # empty JSON object would not be a valid BeliefSystem snapshot at all.
    beliefs = resident['beliefs']['beliefs']
    neutral_beliefs = (set(beliefs) == {'COOPERATION', 'EXCHANGE_BENEFIT'}
                       and all(value['positiveEvidence'] == 0 and value['negativeEvidence'] == 0
                               and value['updatedAt'] == 0 for value in beliefs.values()))
    return (not resident['memory']['entries'] and not resident['knowledge']['claims']
            and not resident['relationships']['relationships'] and neutral_beliefs)


def contract(manifest):
    version = manifest.get('experiment')
    require(version in ('ten-strangers-social-laboratory-v3', 'ten-strangers-social-laboratory-v4'),
            'Unsupported social experiment version')
    seeds = [int(value) for value in manifest['seeds'].split(',')]
    ticks = int(manifest['ticks_per_scenario'])
    require(1 <= len(seeds) <= 8 and len(set(seeds)) == len(seeds)
            and all(-(2**63) <= seed < 2**63 for seed in seeds), 'Invalid declared seeds')
    require(1 <= ticks <= 10000 and ticks * len(seeds) * 4 <= 160000, 'Invalid declared tick budget')
    require(manifest.get('population') == '10' and manifest.get('conditions') == 'ABUNDANT,SCARCE'
            and manifest.get('memory_modes') == 'on,off', 'Expected ten adults and four paired conditions')
    expected = {f'seed-{seed}-{condition}-memory-{mode}': (seed, condition.upper(), mode == 'on')
                for seed in seeds for condition in ('abundant', 'scarce') for mode in ('on', 'off')}
    return version.endswith('-v4'), seeds, ticks, expected


def declared_foraging_policy(manifest):
    if int(manifest['checkpoint_schema']) >= 7:
        policy = manifest.get('foraging_policy')
        require(policy in ('LEGACY_WANTED_ONLY', 'KNOWN_RESERVE_V1'), 'Missing or unknown declared foraging policy')
        return policy
    require('foraging_policy' not in manifest, 'Legacy snapshots cannot verify a newly declared foraging policy')
    return None


def check_foraging_policy(state, declared, name):
    if declared is None:
        require('foragingPolicy' not in state, name + ': legacy snapshot contains undeclared policy')
    else:
        require(state.get('foragingPolicy') == declared, name + ': foraging policy differs from manifest')


def check_initial(state, name):
    require(state['tick'] == 0 and state['nextEventId'] == state['nextInteractionId'] == 1
            and not state['events'] and all(value == 0 for value in state['metrics'].values()), name + ': nonneutral initial timeline')
    neutral = dict(sourceId=-1, independence=.5, confidence=.5, dependency=0., perceivedThreat=0.,
                   socialSupport=.5, authorityTrust=.5, resistance=.5)
    for resident in state['residents']:
        require(has_no_social_experience(resident) and resident['inventory'] == {'food': 0, 'water': 0}
                and not resident['knownPatches'] and not resident['decisionTrace']['entries']
                and resident['lastAction'] == 'UNASSIGNED' and resident['nextSocialTick'] == 0,
                name + ': initial personal state already has possessions or experience')
        require((resident['hunger'], resident['thirst'], resident['fatigue'], resident['health']) == (.2, .2, .1, 1.),
                name + ': unexpected initial bodily needs')
        decision = resident['lastDecision']
        require(resident['autonomy'] == neutral and decision['contextAtDecision'] == neutral
                and decision['choice'] == decision['reason'] == 'NONE'
                and decision['proposalId'] == decision['counterpartId'] == -1
                and decision['tick'] == 0 and not decision['economicallyWilling'], name + ': initial pressure or decision')


class Links(HTMLParser):
    def __init__(self):
        super().__init__()
        self.links, self.ids = [], set()

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if 'id' in attrs:
            self.ids.add(attrs['id'])
        for key in ('href', 'src'):
            if key in attrs:
                self.links.append(attrs[key])


def inspect_links(directory, pages):
    parsed = {}
    for page in pages:
        parser = Links()
        parser.feed((directory / page).read_text(encoding='utf-8'))
        parsed[page] = parser
    count = 0
    for page, parser in parsed.items():
        for link in parser.links:
            uri = urlsplit(link)
            require(not uri.scheme and not uri.netloc, page + ': nonlocal link ' + link)
            target = (directory / (unquote(uri.path) or page)).resolve()
            require(target.is_relative_to(directory.resolve()) and target.is_file(), page + ': missing or escaping link ' + link)
            if uri.fragment:
                relative = target.relative_to(directory.resolve()).as_posix()
                require(relative in parsed and unquote(uri.fragment) in parsed[relative].ids, page + ': missing anchor ' + link)
            count += 1
    return {'pages': pages, 'links_checked': count, 'status': 'PASS'}


def audit(directory: Path, runtime: Path) -> dict:
    _, runtime_data = readiness.verify_runtime(runtime)
    manifest = read_properties(directory / 'manifest.properties')
    require(manifest.get('status') == 'complete', 'SocialExperiment did not complete')
    v4, seeds, ticks, expected = contract(manifest)
    foraging_policy = declared_foraging_policy(manifest)
    for flag in ('neural_network', 'llm', 'reinforcement_learning', 'minecraft_integration'):
        require(manifest.get(flag) == 'false', 'Unexpected ' + flag)
    require(manifest.get('conservation_verified') == 'true' and manifest.get('resume_equivalent') == 'true',
            'Experiment did not report successful conservation and disk replay')
    metrics = rows(directory / 'metrics.csv')
    events = rows(directory / 'events.csv')
    profiles = rows(directory / 'profiles.csv')
    require(len(metrics) == len(expected) and {row['scenario'] for row in metrics} == set(expected), 'Missing, duplicate or extra paired case')
    require({row['scenario'] for row in events}.issubset(expected), 'Unknown event scenario')
    require(len(profiles) == 10 * len(expected) and {row['scenario'] for row in profiles} == set(expected), 'Unknown or missing profile scenario')
    report = {'format': 'genesis-ten-stranger-artifact-audit-v2', 'integrity': 'PASS',
              'scope': 'Read-only artifact audit; no new simulation or independent replay performed by this Python script',
              'disk_replay_evidence': ('SocialExperiment reads actual initial and midpoint files and compares resumed final state with uninterrupted execution before status=complete' if v4 else 'SocialExperiment verifies its real midpoint file against uninterrupted execution before writing status=complete'),
              'initialization_evidence': ('Actual tick-zero files independently inspected for neutral adults, empty inventories and experience' if v4 else 'v3 source contract only; CLI did not export initial snapshots and final states do not prove initial neutrality'),
              'runtime_manifest_sha256': readiness.digest(runtime),
              'factory_source_sha256': runtime_data['source_sha256']['simulation-core/src/main/java/dev/genesis/core/social/SocialSimulation.java'],
              'audit_script_sha256': readiness.digest(Path(__file__).resolve()),
              'neural_network': False, 'llm': False, 'minecraft_integration': False,
              'foraging_policy': foraging_policy or 'NOT_EXPLICITLY_RECORDED',
              'declared_seeds': seeds, 'ticks_per_scenario': ticks, 'scenarios': [], 'paired_comparisons': []}
    states = {}
    event_sets = {}
    if v4:
        require(manifest.get('initial_snapshot') == 'actual-state-written-and-read-before-first-step'
                and manifest.get('replay_path') == 'initial-file-to-midpoint-file-to-final-exact-state-comparison', 'Missing v4 disk provenance')
    for metric in metrics:
        name = metric['scenario']
        seed, condition, memory = expected[name]
        abundant = condition == 'ABUNDANT'
        require(int(metric['seed']) == seed and metric['condition'] == condition
                and metric['memory'] == str(memory).lower() and int(metric['ticks']) == ticks
                and int(metric['population']) == 10, name + ': metrics identity mismatch')
        if foraging_policy is not None:
            require(metric.get('foraging_policy') == foraging_policy, name + ': metrics policy mismatch')
        role = ('BASELINE' if abundant else 'RESOURCE_STRESS') if memory else ('MEMORY_ABLATION_CONTROL' if abundant else 'RESOURCE_STRESS_WITH_MEMORY_ABLATION_CONTROL')
        suffixes = ('initial', 'checkpoint', 'final') if v4 else ('checkpoint', 'final')
        documents = [json.loads((directory / f'{name}-{suffix}.json').read_text(encoding='utf-8')) for suffix in suffixes]
        snapshots = [document['state'] for document in documents]
        checkpoint, final = snapshots[-2:]
        states[name] = snapshots
        if v4:
            check_initial(snapshots[0], name)
        require(checkpoint['tick'] == ticks // 2 and final['tick'] == ticks, name + ': wrong checkpoint or final tick')
        for document, state in zip(documents, snapshots):
            check_foraging_policy(state, foraging_policy, name)
            require(document['schemaVersion'] == state['schemaVersion'] == int(manifest['checkpoint_schema']), name + ': schema mismatch')
            require(state['seed'] == seed and state['condition'] == condition and state['memoryEnabled'] == memory, name + ': wrong identity')
            require(len(state['residents']) == 10 and [r['id'] for r in state['residents']] == list(range(10)), name + ': population or IDs changed')
            require(state['lifecycle']['config']['ticksPerMonth'] == 0 and not state['lifecycle']['plans']
                    and not state['lifecycle']['families'], name + ': lifecycle or families are enabled')
            require(state['dynamics']['config']['regime'] == 'DISABLED' and not state['dynamics']['config']['autonomousFamilies'],
                    name + ': dynamic resources or autonomous family decisions enabled')
            require(all(resident['biology']['ageMonths'] >= 216 and not resident.get('careObservations', []) for resident in state['residents']),
                    name + ': child or dependent observations in adults-only baseline')
            for resource in ('food', 'water'):
                ledger = state['ledger']
                held = sum(resident['inventory'][resource] for resident in state['residents'])
                patch = sum(value['remaining'] for value in state['patches'] if value['resource'] == resource.upper())
                require(ledger['initial' + resource.capitalize()] == (640 if abundant else 80), name + ': initial stock mismatch')
                require(ledger['initial' + resource.capitalize()] == patch + held + ledger[resource + 'Consumed'], name + ': resource balance mismatch')
                require(ledger[resource + 'Harvested'] == held + ledger[resource + 'Consumed'], name + ': harvested balance mismatch')
            if not memory:
                require(all(has_no_social_experience(resident) for resident in state['residents']), name + ': social memory ablation failed')
        require(all([resident['biology'] for resident in state['residents']] == [resident['biology'] for resident in final['residents']] for state in snapshots),
                name + ': biology aged or changed between checkpoint and final state')
        require(metric['conservation_verified'] == metric['resume_equivalent'] == 'true', name + ': metrics do not confirm checks')
        alive = sum(resident['health'] > 0 for resident in final['residents'])
        require(int(metric['alive']) == alive, name + ': alive metric mismatch')
        scenario_events = [event for event in events if event['scenario'] == name]
        event_sets[name] = [{key: value for key, value in event.items() if key != 'scenario'} for event in scenario_events]
        require([int(event['event_id']) for event in scenario_events] == list(range(1, final['nextEventId'])), name + ': event gap or duplicate')
        require(all(0 < int(event['tick']) <= ticks for event in scenario_events), name + ': event tick out of range')
        require([int(e['tick']) for e in scenario_events] == sorted(int(e['tick']) for e in scenario_events), name + ': event time reversal')
        normalized_events = [dict(id=int(e['event_id']), tick=int(e['tick']), kind=e['kind'],
                                 actor=int(e['actor']), target=int(e['target']), food=int(e['food']), water=int(e['water']),
                                 witnesses=[int(value) for value in e['witnesses'].split('|') if value]) for e in scenario_events]
        for state in snapshots:
            prefix = [event for event in normalized_events if event['tick'] <= state['tick']]
            require(state['nextEventId'] == len(prefix) + 1 and state['events'] == prefix[-256:],
                    name + ': snapshot event tail differs from complete CSV')
        counts = Counter(event['kind'] for event in scenario_events)
        for column, kind in (('gathers', 'GATHER'), ('consumptions', 'CONSUME'), ('requests', 'REQUEST'),
                             ('trades', 'TRADE'), ('gifts', 'GIFT'), ('refusals', 'REFUSAL'), ('pressured_transfers', 'PRESSURED_TRANSFER')):
            require(int(metric[column]) == counts[kind], name + ': event metric mismatch ' + column)
        for column, field in (('moves', 'moves'), ('gathers', 'gathers'), ('consumptions', 'consumptions'),
                              ('requests', 'requests'), ('offers', 'offers'), ('trades', 'trades'), ('gifts', 'gifts'),
                              ('refusals', 'refusals'), ('invalid_actions', 'invalidActions'), ('pressured_transfers', 'pressuredTransfers')):
            require(int(metric[column]) == final['metrics'][field], name + ': final counter mismatch ' + column)
        scenario_profiles = [profile for profile in profiles if profile['scenario'] == name]
        require(len(scenario_profiles) == 10 and {int(p['resident']) for p in scenario_profiles} == set(range(10))
                and all(profile['adult'] == 'true' for profile in scenario_profiles), name + ': profiles do not contain ten adults')
        report['scenarios'].append({'scenario': name, 'role': role, 'alive': alive, 'registered': 10, 'children': 0,
                                   'families': 0, 'tick': ticks, 'disk_checkpoint_tick': checkpoint['tick'],
                                   'outcome': 'EXTINCT' if alive == 0 else 'SURVIVED_OBSERVATION_WINDOW',
                                   'gifts': int(metric['gifts']), 'trades': int(metric['trades']), 'refusals': int(metric['refusals']),
                                   'events': len(scenario_events), 'event_counts': dict(Counter(event['kind'] for event in scenario_events)),
                                   'schema': final['schemaVersion'],
                                   'foraging_policy': foraging_policy or 'NOT_EXPLICITLY_RECORDED'})
    for seed in seeds:
        for condition in ('abundant', 'scarce'):
            on, off = (f'seed-{seed}-{condition}-memory-{mode}' for mode in ('on', 'off'))
            if v4:
                require({k: v for k, v in states[on][0].items() if k != 'memoryEnabled'}
                        == {k: v for k, v in states[off][0].items() if k != 'memoryEnabled'}, on + ': paired initialization differs')
            left, right = states[on][-1], states[off][-1]
            physical = ('id', 'position', 'hunger', 'thirst', 'fatigue', 'health', 'inventory', 'lastAction', 'knownPatches')
            report['paired_comparisons'].append({'seed': seed, 'condition': condition.upper(),
                'events_equal': event_sets[on] == event_sets[off],
                'metrics_equal': left['metrics'] == right['metrics'],
                'physical_state_equal': [{k: r[k] for k in physical} for r in left['residents']]
                                       == [{k: r[k] for k in physical} for r in right['residents']],
                'random_state_equal': left['randomState'] == right['randomState'],
                'initial_pair_equal_except_memory_flag': True if v4 else None})
    pages = ['experiment.html', 'initial-observer.html', 'observer.html'] if v4 else ['observer.html']
    report['html_links'] = inspect_links(directory, pages)
    artifacts = [path for path in directory.iterdir() if path.is_file() and (path.suffix in ('.csv', '.html')
                 or path.name.endswith(('-initial.json', '-checkpoint.json', '-final.json')) or path.name == 'manifest.properties')]
    report['artifacts_sha256'] = {path.name: readiness.digest(path) for path in sorted(artifacts)}
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--runtime-manifest', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    try:
        directory = readiness.contained(readiness.ROOT / args.input)
        runtime = readiness.contained(readiness.ROOT / args.runtime_manifest)
        report_path = readiness.contained(readiness.ROOT / args.report, readiness.ROOT / 'runs')
        result = audit(directory, runtime)
        report_path.parent.mkdir(parents=True, exist_ok=True)
        with report_path.open('x', encoding='utf-8') as stream:
            json.dump(result, stream, ensure_ascii=False, indent=2)
            stream.write('\n')
        print(json.dumps({'integrity': result['integrity'], 'scenarios': result['scenarios']}, ensure_ascii=False))
        return 0
    except (ValueError, KeyError, OSError) as error:
        print('Artifact audit failed: ' + str(error), file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
