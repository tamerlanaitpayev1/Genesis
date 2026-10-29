"""Small synthetic unit fixtures for the runner; these are not simulation results."""
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from contextlib import redirect_stderr
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('genesis_readiness', Path(__file__).with_name('readiness.py'))
readiness = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(readiness)


class ReadinessTest(unittest.TestCase):
    def setUp(self):
        temporary_root = readiness.ROOT / 'runs/readiness-unit-tests'
        temporary_root.mkdir(parents=True, exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(dir=temporary_root)
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)

    def fixture(self, extinct=False):
        final_tick = 25 if extinct else 100
        alive = 0 if extinct else 10
        residents = [{'health': 0 if extinct else 1, 'inventory': {'food': int(i == 0), 'water': int(i == 0)}} for i in range(10)]
        state = {'tick': final_tick, 'nextEventId': 2, 'residents': residents,
                 'patches': [{'resource': 'FOOD', 'remaining': 8}, {'resource': 'WATER', 'remaining': 9}],
                 'ledger': {'initialFood': 10, 'initialWater': 10, 'foodHarvested': 2, 'waterHarvested': 1, 'foodConsumed': 1, 'waterConsumed': 0},
                 'dynamics': {'foodGenerated': 0, 'waterGenerated': 0, 'foodLost': 0, 'waterLost': 0},
                 'lifecycle': {'plans': [], 'deaths': [{} for _ in range(10 - alive)]}}
        readiness.write_json(self.directory / 'snapshot.json', {'schemaVersion': 6, 'state': state})
        summary = {'status': 'EXTINCT' if extinct else 'COMPLETED', 'seed': '1', 'regime': 'NORMAL',
                   'start_tick': 0, 'requested_additional_steps': 100, 'tick': final_tick,
                   'conservation_verified': True, 'event_log_contiguous_verified': True,
                   'minecraft_integration': False, 'neural_network': False,
                   'disk_replay_checked_steps': final_tick, 'disk_replay_checks': 1,
                   'snapshot_sha256': readiness.digest(self.directory / 'snapshot.json'),
                   'registered': 10, 'alive': alive, 'births': 0, 'deaths': 10 - alive,
                   'event_log_first_id_inclusive': 1, 'event_log_next_id_exclusive': 2, 'event_log_start_tick_exclusive': 0,
                   'event_log_rows': 1, 'step_p95_ms': 1, 'observed_checkpoint_heap_bytes': 100,
                   'population_capacity_reached': False, 'plan_capacity_reached': False}
        readiness.write_json(self.directory / 'summary.json', summary)
        (self.directory / 'metrics.csv').write_text(f'tick,registered,alive\n0,10,10\n{final_tick},10,{alive}\n', encoding='utf-8')
        (self.directory / 'events.csv').write_text('event_id,tick,kind\n1,1,CONSUME\n', encoding='utf-8')
        for name in ('run.json', 'decision-trace.csv', 'observer.html'):
            (self.directory / name).write_text('synthetic unit fixture', encoding='utf-8')
        return summary, state

    def inspect(self):
        return readiness.inspect_trial(self.directory, 1, 'NORMAL', 100)

    def test_survival_and_extinction_are_distinct_from_integrity(self):
        self.fixture()
        result = self.inspect()
        self.assertEqual('PASS', result['integrity'])
        self.assertEqual('SURVIVED_OBSERVATION_WINDOW', result['outcome'])
        self.assertEqual(6, result['snapshot_schema'])
        self.fixture(extinct=True)
        result = self.inspect()
        self.assertEqual('PASS', result['integrity'])
        self.assertEqual('EXTINCT', result['outcome'])
        self.assertEqual(25, result['disk_replay_checked_steps'])

    def test_missing_disk_replay_is_not_a_pass(self):
        summary, _ = self.fixture()
        summary['disk_replay_checked_steps'] -= 1
        readiness.write_json(self.directory / 'summary.json', summary)
        with self.assertRaisesRegex(ValueError, 'disk replay'):
            self.inspect()

    def test_resource_duplicate_is_rejected_even_with_matching_hash(self):
        summary, state = self.fixture()
        state['residents'][0]['inventory']['food'] += 1
        readiness.write_json(self.directory / 'snapshot.json', {'schemaVersion': 6, 'state': state})
        summary['snapshot_sha256'] = readiness.digest(self.directory / 'snapshot.json')
        readiness.write_json(self.directory / 'summary.json', summary)
        with self.assertRaisesRegex(ValueError, 'food balance'):
            self.inspect()

    def test_duplicate_events_are_rejected(self):
        self.fixture()
        with (self.directory / 'events.csv').open('a', encoding='utf-8') as stream:
            stream.write('1,2,CONSUME\n')
        with self.assertRaisesRegex(ValueError, 'gap, duplicate'):
            self.inspect()

    def test_snapshot_hash_must_match(self):
        self.fixture()
        with (self.directory / 'snapshot.json').open('a', encoding='utf-8') as stream:
            stream.write(' ')
        with self.assertRaisesRegex(ValueError, 'Snapshot hash'):
            self.inspect()

    def test_input_bounds_and_output_containment(self):
        for arguments in (['--seeds', '1,1'], ['--seeds', str(2**63)], ['--ticks', '50000', '--seeds', '1,2,3'],
                          ['--ticks', '0'], ['--timeout-seconds', '4000'], ['--out', '../outside'], ['--out', 'runs']):
            with self.subTest(arguments=arguments), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                readiness.options(arguments)

    def test_existing_results_are_not_overwritten(self):
        preserved = self.directory / 'readiness.json'
        preserved.write_text('original experiment', encoding='utf-8')
        with redirect_stderr(io.StringIO()):
            self.assertEqual(2, readiness.main(['--out', str(self.directory)]))
        self.assertEqual('original experiment', preserved.read_text(encoding='utf-8'))

    def test_manifest_detects_changed_sources_and_extra_runtime_files(self):
        source = self.directory / 'simulation-core/src/main/java/Fixture.java'
        source.parent.mkdir(parents=True)
        source.write_text('synthetic source', encoding='utf-8')
        classes = self.directory / 'build/classes'
        classes.mkdir(parents=True)
        compiled = classes / 'Fixture.class'
        compiled.write_bytes(b'synthetic unit fixture; never executed')
        manifest = {'format': 'genesis-readiness-runtime-v1', 'classpath': ['build/classes'],
                    'source_sha256': {'simulation-core/src/main/java/Fixture.java': readiness.digest(source)},
                    'runtime_sha256': {'build/classes/Fixture.class': readiness.digest(compiled)}}
        destination = self.directory / 'runtime.json'
        readiness.write_json(destination, manifest)
        with patch.object(readiness, 'ROOT', self.directory):
            readiness.verify_runtime(destination)
            source.write_text('changed', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'changed since compilation'):
                readiness.verify_runtime(destination)
            source.write_text('synthetic source', encoding='utf-8')
            (classes / 'Unexpected.class').write_bytes(b'new')
            with self.assertRaisesRegex(ValueError, 'file inventory changed'):
                readiness.verify_runtime(destination)


if __name__ == '__main__':
    unittest.main(verbosity=2)
