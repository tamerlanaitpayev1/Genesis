"""Synthetic artifact corruption tests. These do not run Minecraft or claim gameplay evidence."""
import copy
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('physical_audit', Path(__file__).with_name('audit-physical-experiment.py'))
audit = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(audit)


class PhysicalAuditTest(unittest.TestCase):
    def setUp(self):
        parent = audit.ROOT / 'runs' / 'validation' / 'physical-audit-unit-fixtures'
        parent.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(prefix='synthetic-', dir=parent)
        self.root = Path(self.temp.name).resolve()
        self.assertTrue(self.root.is_relative_to(audit.ROOT / 'runs'))

    def tearDown(self):
        self.temp.cleanup()

    def write(self, name, value):
        raw = value if isinstance(value, bytes) else json.dumps(value, separators=(',', ':')).encode('utf-8')
        (self.root / name).write_bytes(raw)

    def read(self, name):
        return json.loads((self.root / name).read_text(encoding='utf-8'))

    def mutate(self, name, fn):
        value = self.read(name)
        fn(value)
        self.write(name, value)
        self.recount_bytes()

    def recount_bytes(self):
        end = self.read('summary.json')
        end['bytesBeforeSummary'] = sum(path.stat().st_size for path in self.root.iterdir() if path.name != 'summary.json')
        self.write('summary.json', end)

    def state(self, tick, living=(True, True), paused=False, version=7, history=None):
        residents = [dict(id='resident-' + str(index + 1), health=100 if alive else 0,
                          hunger=10 + index, thirst=20 + index, fatigue=30 + index) for index, alive in enumerate(living)]
        people = [dict(id=resident['id'], alive=resident['health'] > 0, biology=dict(ageMonths=240)) for resident in residents]
        state = dict(version=version, tick=tick, paused=paused, dimension='minecraft:overworld',
                     residents=residents, society=dict(people=people), built=[], developmentBuilt=[],
                     history=history if history is not None else ['0: founded'], initialItems={'minecraft:bread': 4},
                     produced={}, consumed={}, crafted={}, imported={}, exported={})
        if version >= 8:
            state['needs'] = dict(version=1, profile='NATIVE_LONG')
        if version >= 9:
            state.update(autonomousDevelopment=False, lastDevelopmentPlanTick=0, developing=False)
            for resident in residents:
                resident['resourceMemory'] = dict(ownerId=resident['id'], lastTick=0, sightings=[])
        if version >= 10:
            state['mechanicalPlan'] = None
        if version >= 11:
            state.update(controller='BASELINE', controllerId='baseline')
            for resident in residents:
                resident.update(agentSequence=0, decisionSource='BASELINE', actionResult='NONE', task='IDLE', tools={})
        if version >= 12:
            state['agentBlocks'] = []
            for resident in residents: resident['agentCount'] = 0
        if version >= 13:
            for resident in residents: resident['agentExperience'] = dict(ownerId=resident['id'], episodes=[])
        if version >= 14:
            for resident in residents:
                resident['witnessMemory'] = dict(ownerId=resident['id'], nextSequence=1, events=[])
                resident['environmentalBurden'] = dict(version=1, load=0)
        if version >= 16:
            state['personalLearningEnabled'] = False
            for resident in residents: resident['personalLearning'] = None
        if version >= 17:
            for resident in residents:
                resident['spatialMemory'] = dict(version=1, ownerId=resident['id'], lastProcessedSequence=0, dead=False, cells=[])
        return state

    def test_schema17_spatial_state_is_bounded_and_owner_bound(self):
        state = self.state(20, version=17)
        audit.snapshot_metrics(state, 'fresh17')
        for mutation in (lambda s: s['residents'][0].pop('spatialMemory'),
                         lambda s: s['residents'][0]['spatialMemory'].update(ownerId='resident-2'),
                         lambda s: s['residents'][0]['spatialMemory'].update(dead=True),
                         lambda s: s['residents'][0]['spatialMemory'].update(lastProcessedSequence=1),
                         lambda s: s['residents'][0]['spatialMemory'].update(extra=0)):
            self.assert_bad_state(state, mutation)
        old = self.state(20, version=16)
        self.assert_bad_state(old, lambda s: s['residents'][0].update(spatialMemory=state['residents'][0]['spatialMemory']))

    def test_schema17_spatial_cells_reject_duplicates_future_and_coercion(self):
        state = self.state(20, version=17)
        state['residents'][0]['agentSequence'] = 1
        memory = state['residents'][0]['spatialMemory']
        memory.update(lastProcessedSequence=1, cells=[dict(position=dict(x=0, y=64, z=0), lastSeenTick=20, visitCount=1)])
        audit.snapshot_metrics(state, 'observed17')
        self.assert_bad_state(state, lambda s: s['residents'][0]['spatialMemory'].update(lastProcessedSequence=0))
        for change in (dict(lastSeenTick=21), dict(visitCount=256), dict(visitCount='1')):
            self.assert_bad_state(state, lambda s, c=change: s['residents'][0]['spatialMemory']['cells'][0].update(c))
        self.assert_bad_state(state, lambda s: s['residents'][0]['spatialMemory']['cells'].append(copy.deepcopy(memory['cells'][0])))
        self.assert_bad_state(state, lambda s: s['residents'][0]['spatialMemory'].update(cells=[copy.deepcopy(memory['cells'][0])] * 65))

    def test_schema17_spatial_changes_require_new_terminal_watermark(self):
        before = self.state(20, version=17)
        after = copy.deepcopy(before)
        after['residents'][0]['spatialMemory']['cells'] = [dict(position=dict(x=0, y=64, z=0), lastSeenTick=20, visitCount=1)]
        with self.assertRaises(ValueError): audit.agent_transition(before, after, 'invented17')

    def test_schema18_carried_food_is_explicit_and_cannot_be_injected_into_old_action_domains(self):
        action = dict(kind='EAT_CARRIED', target=None, resourceId='minecraft:sweet_berries', count=1)
        audit.agent_action(action, 18, set(), 'own-food')
        for version in (13, 14, 15, 16, 17):
            with self.subTest(version=version), self.assertRaises(ValueError):
                audit.agent_action(action, version, set(), 'old-schema')
        for change in (dict(resourceId='minecraft:coal'), dict(resourceId=''), dict(count=0), dict(count=2),
                       dict(target=dict(x=0, y=64, z=0))):
            with self.subTest(change=change), self.assertRaises(ValueError):
                audit.agent_action(dict(action, **change), 18, {(0, 64, 0)}, 'bad-own-food')

    def test_schema18_large_private_vector_does_not_expand_frozen_schema17(self):
        state = self.learning_state(enabled=False)
        state['version'] = 18
        for resident in state['residents']:
            resident['spatialMemory'] = dict(version=1, ownerId=resident['id'], lastProcessedSequence=0,
                                             dead=False, cells=[])
            resident['personalLearning']['contract'].update(modelVersion=4, featureCount=320)
            resident['personalLearning']['residual'] = [0.0] * 320
        audit.snapshot_metrics(state, 'new-vector-shape-only')
        self.assert_bad_state(state, lambda s: s.update(version=17))
        self.assert_bad_state(state, lambda s: s['residents'][0]['personalLearning']['contract'].update(featureCount=321))

    def test_schema18_active_own_food_requires_one_owned_edible_item(self):
        state = self.with_episode(version=18, pending=True)
        resident = state['residents'][0]
        resident.update(task='AGENT_EAT_CARRIED', actionResult='ACCEPTED', agentCount=1,
                        material='minecraft:sweet_berries', target=dict(x=0, y=64, z=0),
                        cargo={'minecraft:sweet_berries': 1})
        episode = self.episode(state)
        episode['action'] = dict(kind='EAT_CARRIED', target=None, resourceId='minecraft:sweet_berries', count=1)
        episode['before']['body']['cargo'] = {'minecraft:sweet_berries': 1}
        episode['accepted']['cargo'] = {'minecraft:sweet_berries': 1}
        audit.snapshot_metrics(state, 'pending-owned-food')
        self.assert_bad_state(state, lambda s: s['residents'][0].update(cargo={}))
        self.assert_bad_state(state, lambda s: s['residents'][0].update(agentCount=2))
        self.assert_bad_state(state, lambda s: s.update(version=17))
        self.assert_bad_state(state, lambda s: self.episode(s)['accepted'].update(cargo={}))
        self.assert_bad_state(state, lambda s: self.episode(s)['before']['body'].update(cargo={}))
        self.assert_bad_state(state, lambda s: self.episode(s)['action'].update(resourceId='minecraft:bread'))
        self.assert_bad_state(state, lambda s: s['residents'][0].update(destination=dict(x=0, y=64, z=0)))

    def learning_state(self, enabled=True, pending=False, completed=False):
        """Synthetic archival shapes, with declared unknown hashes, never executable model evidence."""
        state = self.with_episode(version=16, pending=not completed) if pending else self.state(20, version=16)
        contract = dict(modelVersion=2, baseHash='a' * 64, featureHash='b' * 64, featureCount=3, ruleHash='c' * 64)
        identity = audit.personal_controller(contract)
        state.update(controller='AGENT', controllerId=identity, personalLearningEnabled=enabled)
        for resident in state['residents']:
            resident['personalLearning'] = dict(version=1, ownerId=resident['id'], contract=copy.deepcopy(contract),
                revision=0, lastResolvedSequence=resident['agentSequence'], updates=0, status='ACTIVE',
                residual=[0.0] * 3, pending=None, lastUpdateHash='')
            for episode in resident['agentExperience']['episodes']: episode['controllerId'] = identity
        if pending:
            own = self.personal(state); episode = self.episode(state)
            own.update(revision=1, lastResolvedSequence=0, pending=dict(acceptedBody=copy.deepcopy(episode['accepted']),
                receipt=dict(ownerId=own['ownerId'], contract=copy.deepcopy(contract), expectedRevision=0,
                    sequence=episode['sequence'], observedBody=copy.deepcopy(episode['before']['body']),
                    action=copy.deepcopy(episode['action']), features=[1.0, 0.0, 0.5], baseScore=0.25)))
            state['residents'][0]['actionResult'] = 'COMPLETED' if completed else 'ACCEPTED'
        return state

    @staticmethod
    def personal(state):
        return state['residents'][0]['personalLearning']

    @staticmethod
    def personal_receipt(state):
        return state['residents'][0]['personalLearning']['pending']['receipt']

    def terminal_learning(self, paid=False):
        state = self.learning_state(pending=True, completed=paid)
        state['residents'][0].update(health=0, actionResult='CANCELLED')
        state['society']['people'][0]['alive'] = False
        self.personal(state).update(status='DEAD', revision=2)
        if not paid:
            episode = self.episode(state)
            episode.update(result='DIED', after=copy.deepcopy(episode['accepted']))
            episode['after']['needs']['health'] = 0
        return state

    def assert_personal_transition(self, before, after):
        audit.snapshot_metrics(before, 'before16'); audit.snapshot_metrics(after, 'after16')
        audit.agent_transition(before, after, 'transition16')

    def test_schema16_default_null_is_explicit_and_older_domains_cannot_smuggle_learning(self):
        state = self.state(20, version=16)
        self.assertEqual(0, audit.snapshot_metrics(state, 'fresh16')['recordedPersonalStates'])
        for mutation in (lambda s: s.pop('personalLearningEnabled'),
                         lambda s: s['residents'][0].pop('personalLearning'),
                         lambda s: s['residents'][0].update(personalLearning='null')):
            self.assert_bad_state(state, mutation)
        for bad in ('false', 0, 1, None, [], {}):
            self.assert_bad_state(state, lambda s, bad=bad: s.update(personalLearningEnabled=bad))
        for version in range(7, 16):
            old = self.state(20, version=version)
            for mutation in (lambda s: s.update(personalLearningEnabled=False),
                             lambda s: s['residents'][0].update(personalLearning=None)):
                with self.subTest(version=version): self.assert_bad_state(old, mutation)

    def test_schema16_archival_unknown_contracts_are_readable_without_claiming_compatibility(self):
        for enabled in (False, True):
            state = self.learning_state(enabled=enabled, pending=True)
            original = copy.deepcopy(state)
            metrics = audit.snapshot_metrics(state, 'archive16')
            self.assertEqual(original, state)
            self.assertEqual(2, metrics['recordedPersonalStates']); self.assertEqual(1, metrics['recordedPendingSamples'])
            self.assertEqual(0, metrics['recordedPersonalUpdates'])
        state = self.learning_state()
        for person in state['residents']:
            person['personalLearning']['contract'].update(modelVersion=16, featureCount=256)
            person['personalLearning']['residual'] = [0.0] * 256
        state['controllerId'] = audit.personal_controller(self.personal(state)['contract'])
        audit.snapshot_metrics(state, 'boundedFutureFamily')
        self.assertTrue(any('reward correctness' in note and 'archival' in note for note in audit.NOT_VERIFIED))

    def test_schema16_exact_nested_shapes_disallow_missing_fields_extra_authority_and_coercion(self):
        state = self.learning_state(pending=True)
        for mutation in (lambda s: self.personal(s).pop('pending'),
                         lambda s: self.personal(s).update(token='authority'),
                         lambda s: self.personal(s).update(version=2),
                         lambda s: self.personal(s).update(version=True),
                         lambda s: self.personal(s).update(ownerId='resident-2'),
                         lambda s: self.personal(s)['contract'].update(executable=True),
                         lambda s: self.personal(s)['pending'].update(extra=0),
                         lambda s: self.personal_receipt(s).pop('baseScore'),
                         lambda s: self.personal_receipt(s).update(token='forged'),
                         lambda s: self.personal_receipt(s).update(ownerId='resident-2'),
                         lambda s: self.personal_receipt(s)['contract'].update(ruleHash='d' * 64)):
            self.assert_bad_state(state, mutation)

    def test_schema16_contract_limits_are_shape_only_but_exact_and_finite(self):
        state = self.learning_state(enabled=False)
        for field, bad_values in (
                ('modelVersion', (0, 17, True, '2', 2.0, 2**63)),
                ('featureCount', (0, 257, True, '3', 3.0)),
                ('baseHash', ('a' * 63, 'A' * 64, None, 0)),
                ('featureHash', ('b' * 65, 'z' * 64, False)),
                ('ruleHash', ('', 'c' * 63, [], {}))):
            for bad in bad_values:
                with self.subTest(field=field, bad=bad):
                    self.assert_bad_state(state, lambda s, field=field, bad=bad: self.personal(s)['contract'].update({field: bad}))

    def test_schema16_enabled_living_owners_need_full_common_recorded_identity(self):
        state = self.learning_state()
        for mutation in (lambda s: s.update(controller='BASELINE'),
                         lambda s: s.update(controllerId='external:controller'),
                         lambda s: s.update(controllerId='local-v17:' + 'a' * 64),
                         lambda s: s['residents'][0].update(personalLearning=None),
                         lambda s: self.personal(s)['contract'].update(baseHash='d' * 64),
                         lambda s: self.personal(s)['contract'].update(ruleHash='d' * 64),
                         lambda s: self.personal(s)['contract'].update(featureHash='d' * 64)):
            self.assert_bad_state(state, mutation)
        disabled = copy.deepcopy(state); disabled.update(personalLearningEnabled=False, controller='BASELINE', controllerId='baseline')
        self.personal(disabled)['contract'].update(ruleHash='d' * 64)
        audit.snapshot_metrics(disabled, 'disabledDistinctContracts')
        dead = copy.deepcopy(state); dead['residents'][0]['health'] = 0; dead['society']['people'][0]['alive'] = False
        self.personal(dead).update(status='DEAD', revision=1)
        self.personal(dead)['contract'].update(ruleHash='e' * 64)
        audit.snapshot_metrics(dead, 'deadHistoricalContract')
        dead['residents'][0]['personalLearning'] = None
        audit.snapshot_metrics(dead, 'neverEnrolledDeadLife')

    def test_schema16_counters_vectors_caps_and_digests_cannot_coerce_or_overflow(self):
        state = self.learning_state(enabled=False)
        for field, bad_values in (('revision', (-1, True, 1.0, '1', 2**63)),
                                  ('lastResolvedSequence', (1, -1, True, 2**63)),
                                  ('updates', (-1, 1, 10_001, True, '0')),
                                  ('status', ('CAPPED', 'DEAD', 'HUMAN', None, [])),
                                  ('lastUpdateHash', ('z' * 64, 'c' * 63, 0, None))):
            for bad in bad_values:
                self.assert_bad_state(state, lambda s, field=field, bad=bad: self.personal(s).update({field: bad}))
        for bad in (None, [], [0, 0], [0] * 257, [.06] * 3, [.16, 0, 0], [True, 0, 0],
                    ['0', 0, 0], [None, 0, 0], [float('nan'), 0, 0], [float('inf'), 0, 0], [10**1000, 0, 0]):
            self.assert_bad_state(state, lambda s, bad=bad: self.personal(s).update(residual=bad))
        capped = copy.deepcopy(state); capped['residents'][0]['agentSequence'] = 10_000
        self.personal(capped).update(revision=10_000, lastResolvedSequence=10_000, updates=10_000, status='CAPPED')
        audit.snapshot_metrics(capped, 'boundedCap')
        self.assert_bad_state(capped, lambda s: self.personal(s).update(status='ACTIVE'))

    def test_schema16_pending_matches_its_exact_retained_body_action_and_bounded_revision(self):
        state = self.learning_state(pending=True)
        for mutation in (lambda s: self.personal_receipt(s).update(sequence=2),
                         lambda s: self.personal_receipt(s).update(sequence=True),
                         lambda s: self.personal_receipt(s).update(expectedRevision=1),
                         lambda s: self.personal_receipt(s).update(expectedRevision=2**63),
                         lambda s: self.personal_receipt(s).update(features=[0, 0]),
                         lambda s: self.personal_receipt(s).update(features=[1.01, 0, 0]),
                         lambda s: self.personal_receipt(s).update(features=[False, 0, 0]),
                         lambda s: self.personal_receipt(s).update(baseScore=float('nan')),
                         lambda s: self.personal_receipt(s).update(baseScore=10**1000),
                         lambda s: self.personal_receipt(s).update(baseScore='0'),
                         lambda s: self.personal_receipt(s)['observedBody'].update(tick=21),
                         lambda s: self.personal(s)['pending']['acceptedBody'].update(tick=21),
                         lambda s: self.personal_receipt(s)['observedBody']['needs'].update(hunger=99),
                         lambda s: self.personal_receipt(s)['observedBody']['needs'].update(health=0),
                         lambda s: self.personal(s)['pending']['acceptedBody']['needs'].update(health=0),
                         lambda s: self.personal_receipt(s)['observedBody'].pop('equipment'),
                         lambda s: self.personal_receipt(s)['action'].update(kind='REST'),
                         lambda s: self.personal_receipt(s)['action'].update(kind='AUTOMATIC_FARM'),
                         lambda s: s['residents'][0]['agentExperience'].update(episodes=[])):
            self.assert_bad_state(state, mutation)
        evicted = copy.deepcopy(state); owner = evicted['residents'][0]
        owner['agentSequence'] = 9
        old = self.episode(evicted)
        owner['agentExperience']['episodes'] = []
        for sequence in range(2, 10):
            episode = copy.deepcopy(old); episode.update(sequence=sequence, result='COMPLETED', after=copy.deepcopy(old['accepted']))
            owner['agentExperience']['episodes'].append(episode)
        with self.assertRaisesRegex(ValueError, 'exact pending personal episode missing'):
            audit.snapshot_metrics(evicted, 'evicted')

    def test_schema16_terminal_receipt_accepts_unfinished_death_and_paid_predeath_outcome(self):
        for paid in (False, True):
            dead = self.terminal_learning(paid=paid)
            self.assertEqual(1, audit.snapshot_metrics(dead, 'terminalAudit')['recordedDeadPersonalStates'])
            self.assert_bad_state(dead, lambda s: self.personal(s).update(status='ACTIVE'))
            self.assert_bad_state(dead, lambda s: s['residents'][0].update(health=1))
        alive = self.learning_state(pending=True)
        self.assert_bad_state(alive, lambda s: self.personal(s).update(status='DEAD'))
        self.assert_bad_state(alive, lambda s: s['residents'][0].update(health=0))

    def test_schema16_sampled_resolution_preserves_disabled_history_without_proving_a_gradient(self):
        before = self.learning_state(pending=True)
        excluded = copy.deepcopy(before); excluded['tick'] += 1; excluded['personalLearningEnabled'] = False
        self.personal(excluded).update(revision=2, lastResolvedSequence=1, pending=None, lastUpdateHash='d' * 64)
        self.assert_personal_transition(before, excluded)
        learned = copy.deepcopy(excluded); learned['personalLearningEnabled'] = True
        self.personal(learned).update(updates=1, residual=[-.01, 0, 0])
        self.episode(learned).update(result='COMPLETED', after=copy.deepcopy(self.episode(learned)['accepted']))
        self.assert_personal_transition(before, learned)
        # This audit deliberately does not recompute the reward, signature or residual update.
        self.assertNotEqual(self.personal(before)['residual'], self.personal(learned)['residual'])

    def test_schema16_sampled_state_cannot_reset_contract_counters_or_unresolved_evidence(self):
        before = self.learning_state(enabled=False)
        for mutation in (lambda s: s['residents'][0].update(personalLearning=None),
                         lambda s: self.personal(s)['contract'].update(ruleHash='e' * 64),
                         lambda s: self.personal(s).update(residual=[.01, 0, 0], revision=1),
                         lambda s: self.personal(s).update(lastUpdateHash='f' * 64)):
            after = copy.deepcopy(before); mutation(after)
            with self.assertRaises(ValueError): self.assert_personal_transition(before, after)
        pending = self.learning_state(pending=True)
        after = copy.deepcopy(pending); self.personal(after).update(pending=None, revision=2)
        with self.assertRaisesRegex(ValueError, 'pending sample disappeared'):
            self.assert_personal_transition(pending, after)
        after = self.terminal_learning(); self.personal_receipt(after)['features'][1] = .25
        with self.assertRaisesRegex(ValueError, 'personal evidence was rewritten'):
            self.assert_personal_transition(pending, after)
        old = self.learning_state(enabled=False); old['residents'][0]['agentSequence'] = 2
        self.personal(old).update(revision=2, lastResolvedSequence=2, updates=1, residual=[.01, 0, 0])
        for mutation in (lambda s: self.personal(s).update(revision=1),
                         lambda s: self.personal(s).update(lastResolvedSequence=1),
                         lambda s: self.personal(s).update(updates=0),
                         lambda s: self.personal(s).update(updates=2)):
            after = copy.deepcopy(old); mutation(after)
            with self.assertRaises(ValueError): self.assert_personal_transition(old, after)

    def test_schema16_dead_state_freezes_but_saturated_revision_can_become_terminal_once(self):
        dead = self.terminal_learning(paid=True)
        after = copy.deepcopy(dead); after['tick'] += 1
        self.assert_personal_transition(dead, after)
        self.personal(after).update(revision=3)
        with self.assertRaisesRegex(ValueError, 'deceased personal record'):
            self.assert_personal_transition(dead, after)
        before = self.learning_state(); self.personal(before)['revision'] = 2**63 - 1
        after = copy.deepcopy(before); after['residents'][0]['health'] = 0; after['society']['people'][0]['alive'] = False
        self.personal(after)['status'] = 'DEAD'
        self.assert_personal_transition(before, after)

    def test_schema16_complete_recording_audit_is_read_only_and_reports_only_saved_claims(self):
        first = self.learning_state(pending=True, completed=True)
        final = copy.deepcopy(first); final['tick'] += 1200
        self.fixture(first=first, sampled=final, final=final)
        original = {path.name: path.read_bytes() for path in self.root.iterdir()}
        report = self.assert_consistent()
        self.assertEqual(16, report['snapshots'][0]['version'])
        self.assertEqual(1, report['snapshots'][0]['recordedPendingSamples'])
        self.assertTrue(any('reward correctness' in note for note in report['notVerified']))
        self.assertEqual(original, {path.name: path.read_bytes() for path in self.root.iterdir()})

    def test_schema16_snapshot_learning_aggregates_do_not_replace_any_csv_comparison(self):
        state = self.learning_state(pending=True, completed=True)
        metrics = audit.snapshot_metrics(state, 'synthetic16')
        raw = (','.join(audit.COLUMNS) + '\n' + self.csv_row(state, 0)).encode()
        row = audit.csv_rows(raw)[0]
        self.assertTrue(audit.same_metrics(row, metrics))
        self.assertIn('recordedPendingSamples', metrics)
        self.assertNotIn('recordedPendingSamples', row)
        for field in audit.STATE_CSV_COLUMNS:
            with self.subTest(field=field):
                broken = dict(row)
                broken[field] = not row[field] if field == 'paused' else row[field] + 1
                self.assertFalse(audit.same_metrics(broken, metrics))

    @staticmethod
    def local_event(owner='resident-1', sequence=1, tick=1):
        return dict(witnessId=owner, sequence=sequence, tick=tick, kind='INJURY',
                    position=dict(x=1, y=64, z=0), subjectId='resident:resident-2', actorId='')

    def with_episode(self, version=14, tick=20, pending=False):
        state = self.state(tick, version=version)
        resident = state['residents'][0]
        resident.update(agentSequence=1, decisionSource='AGENT', actionResult='COMPLETED')
        state.update(controller='AGENT', controllerId='local:synthetic-only')
        body = dict(tick=1, position=dict(x=0, y=64, z=0),
                    needs=dict(health=100, hunger=20, thirst=15, fatigue=0), cargo={})
        if version >= 14:
            body['equipment'] = dict(known=False, remainingUses={})
        scene = dict(body=copy.deepcopy(body), blocks=[], observedBlockCount=0)
        if version >= 14:
            scene.update(localPeople=[], observedPeopleCount=0, localEvents=[], observedEventCount=0)
        accepted = copy.deepcopy(body); accepted['tick'] = 2
        after = copy.deepcopy(body); after['tick'] = 3
        resident['agentExperience']['episodes'] = [dict(sequence=1, controllerId='local:synthetic-only', before=scene,
            action=dict(kind='WAIT', target=None, resourceId='', count=0), accepted=accepted,
            after=None if pending else after, result='ACCEPTED' if pending else 'COMPLETED')]
        return state

    @staticmethod
    def episode(state):
        return state['residents'][0]['agentExperience']['episodes'][0]

    def assert_bad_state(self, original, mutation, fragment=None):
        state = copy.deepcopy(original); mutation(state)
        with self.assertRaises(ValueError) as failure:
            audit.snapshot_metrics(state, 'synthetic')
        if fragment:
            self.assertIn(fragment, str(failure.exception))

    def farming_state(self, till=True, material='minecraft:wheat_seeds', completed=False):
        state = self.with_episode(version=15, pending=True)
        resident = state['residents'][0]
        soil, air = dict(x=2, y=63, z=0), dict(x=2, y=64, z=0)
        resident.update(task='AGENT_TILL' if till else 'AGENT_PLANT', actionResult='ACCEPTED',
                        agentCount=0 if till else 1, target=copy.deepcopy(soil if till else air),
                        destination=copy.deepcopy(air if till else soil), material=None if till else material,
                        recipe=None, work=5, stalled=0, cargo={} if till else {material: 1},
                        tools={'minecraft:wooden_hoe': 5} if till else {})
        state['initialItems']['minecraft:wooden_hoe' if till else material] = 1
        episode = self.episode(state)
        dirt = dict(position=soil, blockId='minecraft:dirt' if till else 'minecraft:farmland', properties={})
        empty = dict(position=air, blockId='minecraft:air', properties={})
        episode['before'].update(blocks=[dirt, empty] if till else [empty, dirt], observedBlockCount=2)
        episode['action'].update(kind='TILL' if till else 'PLACE', target=copy.deepcopy(resident['target']),
                                 resourceId='' if till else material, count=0 if till else 1)
        for body in (episode['before']['body'], episode['accepted']):
            body['cargo'] = copy.deepcopy(resident['cargo'])
            body['equipment'] = dict(known=True, remainingUses=copy.deepcopy(resident['tools']))
        if completed:
            resident.update(task='IDLE', actionResult='COMPLETED', agentCount=0, target=None, destination=None,
                            material=None, work=0, stalled=0)
            episode.update(result='COMPLETED', after=copy.deepcopy(episode['accepted']))
            episode['after']['tick'] = 3
        return state

    def test_schema15_complete_recording_is_claim_consistency_not_physical_farming_evidence(self):
        self.fixture(first=self.state(0, version=15))
        report = self.assert_consistent()
        self.assertEqual(15, report['snapshots'][0]['version'])
        self.assertIn('No Minecraft execution', report['notVerified'][0])
        self.assertTrue(any('growth' in note for note in report['notVerified']))

    def test_schema15_valid_till_and_all_three_plant_payloads_keep_exact_recorded_inputs(self):
        cases = [self.farming_state()] + [self.farming_state(till=False, material=item)
                                          for item in audit.AGENT_PLANT_ITEMS]
        for state in cases:
            with self.subTest(task=state['residents'][0]['task'], item=state['residents'][0]['material']):
                original = copy.deepcopy(state)
                self.assertEqual(2, audit.snapshot_metrics(state, 'synthetic15')['alive'])
                self.assertEqual(original, state)

    def test_schema15_farming_pair_is_required_bounded_and_retained_in_accepted_scene(self):
        for till in (True, False):
            state = self.farming_state(till=till)
            for change in (
                    lambda s: s['residents'][0].pop('destination'),
                    lambda s: s['residents'][0].update(destination=None),
                    lambda s: s['residents'][0]['destination'].update(x=3),
                    lambda s: s['residents'][0]['destination'].update(y=2048),
                    lambda s: s['residents'][0]['destination'].update(y=True),
                    lambda s: self.episode(s)['before'].update(blocks=self.episode(s)['before']['blocks'][:1], observedBlockCount=1),
                    lambda s: s['residents'][0]['agentExperience'].update(episodes=[])):
                with self.subTest(till=till, change=change): self.assert_bad_state(state, change)

    def test_schema15_farming_inputs_are_own_exact_and_not_recipe_or_material_coercions(self):
        till = self.farming_state()
        for change in (lambda s: s['residents'][0].update(tools={}),
                       lambda s: s['residents'][0].update(tools={'minecraft:wooden_pickaxe': 5}),
                       lambda s: s['residents'][0].update(material='minecraft:wooden_hoe'),
                       lambda s: s['residents'][0].update(agentCount=1)):
            self.assert_bad_state(till, change)
        plant = self.farming_state(till=False)
        for change in (lambda s: s['residents'][0].update(cargo={}),
                       lambda s: s['residents'][0]['cargo'].update({'minecraft:wheat_seeds': True}),
                       lambda s: s['residents'][0]['cargo'].update({'minecraft:wheat_seeds': 0}),
                       lambda s: s['residents'][0].update(material='minecraft:diamond'),
                       lambda s: s['residents'][0].update(material=None),
                       lambda s: s['residents'][0].update(agentCount=0),
                       lambda s: s['residents'][0].update(agentCount=2)):
            self.assert_bad_state(plant, change)
        for state in (till, plant):
            for change in (lambda s: s['residents'][0].pop('material'),
                           lambda s: s['residents'][0].pop('recipe'),
                           lambda s: s['residents'][0].update(recipe='minecraft:oak_planks'),
                           lambda s: s['residents'][0].update(work=-1),
                           lambda s: s['residents'][0].update(work='5'),
                           lambda s: s['residents'][0].update(stalled=2**31)):
                self.assert_bad_state(state, change)

    def test_schema15_active_farming_cannot_claim_another_controller_action_or_confirmed_episode(self):
        for till in (True, False):
            state = self.farming_state(till=till)
            for change in (
                    lambda s: s.update(controller='BASELINE'),
                    lambda s: s['residents'][0].update(decisionSource='OPERATOR'),
                    lambda s: s['residents'][0].update(actionResult='COMPLETED'),
                    lambda s: self.episode(s).update(controllerId='other:controller'),
                    lambda s: self.episode(s).update(result='COMPLETED', after=copy.deepcopy(self.episode(s)['accepted'])),
                    lambda s: self.episode(s)['action'].update(target=copy.deepcopy(s['residents'][0]['destination']))):
                self.assert_bad_state(state, change)
        self.assert_bad_state(self.farming_state(till=False),
                              lambda s: self.episode(s)['action'].update(resourceId='minecraft:oak_sapling'))

    def test_schema15_till_history_requires_target_and_zero_resource_parameters(self):
        state = self.farming_state(completed=True)
        audit.snapshot_metrics(state, 'synthetic15')
        for change in (lambda s: self.episode(s)['action'].update(target=None),
                       lambda s: self.episode(s)['action'].update(resourceId='minecraft:wooden_hoe'),
                       lambda s: self.episode(s)['action'].update(count=1),
                       lambda s: self.episode(s)['action'].update(count=False),
                       lambda s: self.episode(s)['action'].update(kind='AUTOMATIC_FARM')):
            self.assert_bad_state(state, change)

    def test_historical14_rejects15_till_even_as_completed_history_and_both_new_tasks(self):
        completed = self.farming_state(completed=True)
        self.assert_bad_state(completed, lambda s: s.update(version=14), 'unknown action kind')
        for till in (True, False):
            self.assert_bad_state(self.farming_state(till=till), lambda s: s.update(version=14), 'task absent from schema')
        # The old twelve-action contract still accepts its prior EQUIP shape, unchanged and without migration.
        old = self.with_episode(version=14)
        self.episode(old)['action'].update(kind='EQUIP', target=None, resourceId='minecraft:wooden_hoe', count=1)
        original = copy.deepcopy(old)
        audit.snapshot_metrics(old, 'old14'); self.assertEqual(original, old)

    def test_schema15_keeps14_equipment_witness_and_exposure_shapes_without_new_fields(self):
        current = self.with_episode(version=15)
        for change in (lambda s: self.episode(s)['accepted'].pop('equipment'),
                       lambda s: self.episode(s)['before'].pop('localEvents'),
                       lambda s: s['residents'][0].pop('witnessMemory'),
                       lambda s: s['residents'][0]['witnessMemory'].update(ownerId='resident-2'),
                       lambda s: s['residents'][0]['environmentalBurden'].update(load='0')):
            self.assert_bad_state(current, change)
        self.assert_bad_state(current, lambda s: s.update(version=2**31 - 1), 'version')

    def test_completed15_farming_recording_checks_immutable_accepted_pair_across_samples(self):
        first = self.farming_state()
        final = copy.deepcopy(first); final['tick'] += 1200
        final['residents'][0].update(task='IDLE', actionResult='COMPLETED', target=None, destination=None, work=0)
        episode = self.episode(final); episode.update(result='COMPLETED', after=copy.deepcopy(episode['accepted']))
        episode['after']['tick'] = final['tick']
        self.fixture(first=first, sampled=final, final=final)
        self.assert_consistent()
        self.mutate('snapshot-0001.json', lambda s: self.episode(s)['before']['blocks'][1].update(blockId='minecraft:stone'))
        self.assert_invalid('accepted experience was rewritten')

    def test_schema11_to14_complete_recordings_keep_controller_provenance_and_unknown_measurements(self):
        for version in (11, 12, 13, 14):
            with self.subTest(version=version):
                self.fixture(first=self.state(0, version=version))
                report = self.assert_consistent()
                self.assertEqual(version, report['snapshots'][0]['version'])
                self.assertEqual('BASELINE', report['snapshots'][0]['controller'])
                self.assertEqual('baseline', report['snapshots'][0]['controllerId'])
                self.assertIn('No Minecraft execution', report['notVerified'][0])

    def test_new_fields_are_required_at_introduction_and_rejected_in_earlier_schemas(self):
        for field, introduced, where in (
                ('controller', 11, 'state'), ('controllerId', 11, 'state'), ('agentBlocks', 12, 'state'),
                ('agentSequence', 11, 'resident'), ('decisionSource', 11, 'resident'), ('actionResult', 11, 'resident'),
                ('agentCount', 12, 'resident'), ('agentExperience', 13, 'resident'),
                ('witnessMemory', 14, 'resident'), ('environmentalBurden', 14, 'resident')):
            with self.subTest(field=field):
                current = self.state(0, version=introduced)
                target = current if where == 'state' else current['residents'][0]
                extra = target.pop(field)
                with self.assertRaisesRegex(ValueError, field): audit.snapshot_metrics(current, 'synthetic')
                old = self.state(0, version=introduced - 1)
                (old if where == 'state' else old['residents'][0])[field] = extra
                with self.assertRaisesRegex(ValueError, field): audit.snapshot_metrics(old, 'synthetic')

    def test_controller_identity_provenance_action_count_and_new_task_version_are_explicit(self):
        current = self.state(0, version=14)
        for change in (lambda s: s.update(controller='SCRIPTED_AI'), lambda s: s.update(controllerId='local\nadmin'),
                       lambda s: s['residents'][0].update(agentSequence=True),
                       lambda s: s['residents'][0].update(agentSequence=2**63 - 1),
                       lambda s: s['residents'][0].update(decisionSource='MODEL_GUESSED'),
                       lambda s: s['residents'][0].update(actionResult='SUCCESS'),
                       lambda s: s['residents'][0].update(agentCount=1),
                       lambda s: s['residents'][0].update(task='AGENT_MINE')):
            self.assert_bad_state(current, change)
        for version, task in ((10, 'AGENT_MOVE'), (11, 'AGENT_PLACE'), (13, 'AGENT_EQUIP'), (13, 'AGENT_MINE')):
            self.assert_bad_state(self.state(0, version=version), lambda s: s['residents'][0].update(task=task))

    def test_recorded_paid_blocks_are_bounded_unique_and_do_not_grant_physical_proof(self):
        state = self.state(0, version=12)
        state['agentBlocks'] = [dict(position=dict(x=i, y=64, z=0), block='minecraft:oak_planks') for i in range(256)]
        audit.snapshot_metrics(state, 'synthetic')
        self.assert_bad_state(state, lambda s: s['agentBlocks'].append(copy.deepcopy(s['agentBlocks'][0])))
        self.assert_bad_state(state, lambda s: s['agentBlocks'][0].update(block='minecraft:diamond_block'))
        self.assert_bad_state(state, lambda s: s['agentBlocks'][0]['position'].update(x=30_000_000))
        self.assert_bad_state(state, lambda s: s['agentBlocks'][1].update(position=dict(x=0, y=64, z=0)))

    def test_schema13_old_episode_shape_has_no_invented_equipment_or_witness_facts(self):
        state = self.with_episode(version=13)
        original = copy.deepcopy(state)
        audit.snapshot_metrics(state, 'synthetic')
        self.assertEqual(original, state)
        self.assertNotIn('equipment', self.episode(state)['before']['body'])
        self.assert_bad_state(state, lambda s: self.episode(s)['accepted'].update(equipment=dict(known=False, remainingUses={})))
        self.assert_bad_state(state, lambda s: self.episode(s)['before'].update(localEvents=[]))
        self.assert_bad_state(state, lambda s: self.episode(s)['action'].update(kind='EQUIP', resourceId='minecraft:wooden_axe', count=1))
        current = self.with_episode(version=14)
        self.assert_bad_state(current, lambda s: self.episode(s)['accepted'].pop('equipment'))
        self.assert_bad_state(current, lambda s: self.episode(s)['before'].pop('localEvents'))

    def test_personal_history_rejects_owner_future_unobserved_target_and_authority_smuggling(self):
        state = self.with_episode()
        for change in (lambda s: s['residents'][0]['agentExperience'].update(ownerId='resident-2'),
                       lambda s: self.episode(s).update(sequence=2),
                       lambda s: self.episode(s)['accepted'].update(tick=21),
                       lambda s: self.episode(s)['accepted']['needs'].update(health=0),
                       lambda s: self.episode(s)['before']['body']['needs'].update(health='100'),
                       lambda s: self.episode(s)['action'].update(kind='MOVE', target=dict(x=1, y=64, z=0)),
                       lambda s: self.episode(s)['action'].update(token='stolen-observation'),
                       lambda s: self.episode(s).update(result='DIED'),
                       lambda s: self.episode(s).update(result='ACCEPTED'),
                       lambda s: self.episode(s)['before'].update(observedBlockCount=1)):
            self.assert_bad_state(state, change)

    def test_eight_episodes_are_bounded_ordered_and_a_death_cannot_start_another_action(self):
        state = self.with_episode(tick=30)
        template = self.episode(state); episodes = []
        for index in range(8):
            episode = copy.deepcopy(template); episode['sequence'] = index + 1
            episode['before']['body']['tick'] = index * 3
            episode['accepted']['tick'] = index * 3 + 1; episode['after']['tick'] = index * 3 + 2
            episodes.append(episode)
        resident = state['residents'][0]; resident['agentSequence'] = 8
        resident['agentExperience']['episodes'] = episodes
        audit.snapshot_metrics(state, 'synthetic')
        self.assert_bad_state(state, lambda s: s['residents'][0]['agentExperience']['episodes'].append(copy.deepcopy(episodes[-1])))
        self.assert_bad_state(state, lambda s: s['residents'][0]['agentExperience']['episodes'][1].update(sequence=1))
        self.assert_bad_state(state, lambda s: s['residents'][0]['agentExperience']['episodes'][0].update(after=None, result='ACCEPTED'))
        terminal = self.with_episode()
        terminal['residents'][0]['health'] = 0; terminal['society']['people'][0]['alive'] = False
        terminal['residents'][0]['actionResult'] = 'CANCELLED'
        self.episode(terminal)['result'] = 'DIED'; self.episode(terminal)['after']['needs']['health'] = 0
        audit.snapshot_metrics(terminal, 'synthetic')
        later = copy.deepcopy(self.episode(terminal)); later.update(sequence=2, result='COMPLETED')
        later['before']['body']['tick'] = 4; later['accepted']['tick'] = 4; later['after']['tick'] = 5
        terminal['residents'][0]['agentSequence'] = 2
        terminal['residents'][0]['agentExperience']['episodes'].append(later)
        with self.assertRaisesRegex(ValueError, 'posthumous'): audit.snapshot_metrics(terminal, 'synthetic')

    def test_equipment_is_own_known_data_and_honors_exact_supported_durability(self):
        state = self.with_episode()
        equipment = self.episode(state)['before']['body']['equipment']
        equipment.update(known=True, remainingUses={'minecraft:wooden_axe': 59, 'minecraft:stone_hoe': 131, 'minecraft:iron_pickaxe': 250})
        audit.snapshot_metrics(state, 'synthetic')
        for change in (lambda e: e.update(known=False), lambda e: e.update(known='true'),
                       lambda e: e['remainingUses'].update({'minecraft:wooden_axe': 60}),
                       lambda e: e['remainingUses'].update({'minecraft:stone_hoe': 0}),
                       lambda e: e['remainingUses'].update({'minecraft:iron_pickaxe': 2.5}),
                       lambda e: e['remainingUses'].update({'minecraft:diamond_axe': 1}),
                       lambda e: e.update(remainingUses={'minecraft:wooden_axe': 1, 'minecraft:stone_axe': 1}),
                       lambda e: e.update(remoteInventory={})):
            self.assert_bad_state(state, lambda s, change=change: change(self.episode(s)['before']['body']['equipment']))

    def test_witness_history_is_local_exact_and_cannot_contain_an_unseen_actor_or_private_health(self):
        state = self.with_episode()
        memory = state['residents'][0]['witnessMemory']; memory.update(nextSequence=2, events=[self.local_event()])
        scene = self.episode(state)['before']
        scene.update(localEvents=[self.local_event()], observedEventCount=1,
            localPeople=[dict(id='resident:resident-2', entityTypeId='genesis:resident', position=dict(x=1, y=64, z=0), hurt=True, onFire=False)],
            observedPeopleCount=1)
        audit.snapshot_metrics(state, 'synthetic')
        for change in (lambda s: s['residents'][0]['witnessMemory'].update(ownerId='resident-2'),
                       lambda s: s['residents'][0]['witnessMemory'].update(nextSequence=3),
                       lambda s: s['residents'][0]['witnessMemory']['events'][0].update(tick=21),
                       lambda s: self.episode(s)['before']['localEvents'][0].update(witnessId='resident-2'),
                       lambda s: self.episode(s)['before']['localEvents'][0].update(actorId=None),
                       lambda s: self.episode(s)['before']['localEvents'][0].update(actorId='player:fake'),
                       lambda s: self.episode(s)['before']['localPeople'][0].update(health=5),
                       lambda s: self.episode(s)['before']['localPeople'][0].update(hurt='true'),
                       lambda s: self.episode(s)['before'].update(observedPeopleCount=0)):
            self.assert_bad_state(state, change)

    def test_witness_ring_and_retained_scene_counts_respect_their_separate_bounds(self):
        state = self.with_episode(tick=100)
        memory = state['residents'][0]['witnessMemory']
        memory.update(nextSequence=21, events=[self.local_event(sequence=i, tick=1) for i in range(5, 21)])
        scene = self.episode(state)['before']
        scene.update(localEvents=[self.local_event(sequence=i, tick=1) for i in range(17, 21)], observedEventCount=16)
        audit.snapshot_metrics(state, 'synthetic')
        self.assert_bad_state(state, lambda s: s['residents'][0]['witnessMemory']['events'].append(self.local_event(sequence=21)))
        self.assert_bad_state(state, lambda s: self.episode(s)['before']['localEvents'].append(self.local_event(sequence=21)))
        self.assert_bad_state(state, lambda s: self.episode(s)['before'].update(observedEventCount=17))

    def test_burden_is_strict_bounded_persisted_data_without_implied_real_medical_exposure(self):
        state = self.state(0, version=14)
        for load in (0, 1200, 3600, 24000):
            state['residents'][0]['environmentalBurden']['load'] = load
            audit.snapshot_metrics(state, 'synthetic')
        for load in (-1, 24001, 0.5, '0', False, None):
            self.assert_bad_state(state, lambda s: s['residents'][0]['environmentalBurden'].update(load=load))
        self.assert_bad_state(state, lambda s: s['residents'][0]['environmentalBurden'].update(version=2))
        self.assert_bad_state(state, lambda s: s['residents'][0]['environmentalBurden'].update(diagnosis='radiation'))

    def test_schema11_and_later_terminal_identity_cannot_resurrect_between_recorded_samples(self):
        for version in (11, 12, 13, 14):
            first = self.state(0, living=(False, True), version=version)
            final = self.state(1200, version=version)
            self.fixture(first=first, sampled=final, final=final)
            self.assert_invalid('permanent death')

    def test_dead_memory_and_burden_freeze_but_estate_inventory_may_transfer(self):
        first = self.state(0, living=(False, True), version=14)
        first['residents'][0]['cargo'] = {'minecraft:bread': 1}
        final = copy.deepcopy(first); final['tick'] = 1200; final['residents'][0]['cargo'] = {}
        self.fixture(first=first, sampled=final, final=final)
        self.assert_consistent()
        final['residents'][0]['environmentalBurden']['load'] = 1
        self.fixture(first=first, sampled=final, final=final)
        self.assert_invalid('deceased personal record')

    def test_confirmed_experience_and_witness_facts_cannot_be_rewritten_between_samples(self):
        first = self.with_episode(tick=20)
        final = copy.deepcopy(first); final['tick'] = 1220
        final['residents'][0]['agentExperience']['episodes'][0]['after']['needs']['hunger'] = 21
        self.fixture(first=first, sampled=final, final=final)
        self.assert_invalid('confirmed experience was rewritten')
        first = self.state(0, version=14)
        first['residents'][0]['witnessMemory'].update(nextSequence=2, events=[self.local_event(tick=0)])
        final = copy.deepcopy(first); final['tick'] = 1200
        final['residents'][0]['witnessMemory']['events'][0]['subjectId'] = 'resident:resident-3'
        self.fixture(first=first, sampled=final, final=final)
        self.assert_invalid('witnessed event was rewritten')

    def test_current_audit_is_read_only_and_same_tick_pending_completion_is_valid(self):
        first = self.with_episode(tick=20, pending=True)
        final = copy.deepcopy(first)
        self.episode(final).update(result='COMPLETED', after=copy.deepcopy(self.episode(final)['accepted']))
        self.episode(final)['after']['tick'] = 20
        final['paused'] = True
        self.fixture(first=first, sampled=first, final=final, outcome='STOPPED_BY_OPERATOR')
        original = {path.name: path.read_bytes() for path in self.root.iterdir()}
        self.assert_consistent()
        self.assertEqual(original, {path.name: path.read_bytes() for path in self.root.iterdir()})


    def mechanical_state(self, tick=0, axis='X'):
        state = self.state(tick, version=10)
        state.update(developing=True, stockpile=dict(x=0, y=64, z=0), sawmill=dict(x=6, y=64, z=0),
                     exchangeInput=None, exchangeOutput=None, quarryCenter=None, smelter=None,
                     shelterBlocks=[], retiredBlocks=[], developmentPlan=[], farmPlots=[], relocation=None)
        state['mechanicalPlan'] = dict(machine=copy.deepcopy(state['sawmill']),
            shaft=dict(x=7 if axis == 'X' else 6, y=64, z=0 if axis == 'X' else 1),
            water=dict(x=5 if axis == 'X' else 6, y=64, z=0 if axis == 'X' else -1),
            axis=axis, machinePaid=False, shaftPaid=False)
        return state

    def test_schema10_defaults_preserve_earlier_audits_and_require_explicit_plan(self):
        for version in (7, 8, 9, 10):
            with self.subTest(version=version):
                self.fixture(first=self.state(0, version=version))
                self.assertEqual(version, self.assert_consistent()['snapshots'][0]['version'])
        self.fixture(first=self.state(0, version=10))
        self.mutate('snapshot-0000.json', lambda state: state.pop('mechanicalPlan'))
        self.assert_invalid('mechanicalPlan')
        self.fixture(first=self.state(0, version=10))
        self.mutate('snapshot-0000.json', lambda state: state.update(version=2**31 - 1))
        self.assert_invalid('version')

    def test_legacy_schema_cannot_smuggle_paid_plan_new_tasks_or_recipe_but_keeps_stone_smelting(self):
        for version in (7, 8, 9):
            for mutation in (lambda s: s.update(mechanicalPlan=None),
                             *(lambda s, task=task: s['residents'][0].update(task=task)
                               for task in ('TAKE_MECHANICAL', 'PLACE_MECHANICAL', 'TAKE_AID_FOOD', 'FEED_ADULT')),
                             lambda s: s['residents'][0].update(recipe='minecraft:stonecutter')):
                state = self.state(0, version=version); mutation(state)
                with self.assertRaises(ValueError): audit.snapshot_metrics(state, 'synthetic')
            state = self.state(0, version=version)
            state['residents'][0]['recipe'] = 'genesis:smelt_stone_8'
            audit.snapshot_metrics(state, 'synthetic')
        state = self.state(0, version=10); state['residents'][0]['recipe'] = 'minecraft:stonecutter'
        audit.snapshot_metrics(state, 'synthetic')

    def test_mechanical_plan_geometry_paid_flags_world_bounds_and_reserved_cells(self):
        for axis in ('X', 'Z'):
            for machine_paid in (False, True):
                for shaft_paid in (False, True):
                    state = self.mechanical_state(axis=axis)
                    state['mechanicalPlan'].update(machinePaid=machine_paid, shaftPaid=shaft_paid)
                    audit.snapshot_metrics(state, 'synthetic')
        mutations = [lambda s: s['mechanicalPlan'].pop('water'),
                     lambda s: s['mechanicalPlan'].update(machinePaid='false'),
                     lambda s: s['mechanicalPlan'].update(shaftPaid=0),
                     lambda s: s['mechanicalPlan'].update(axis='Z'),
                     lambda s: s['mechanicalPlan'].update(unrecognized=1),
                     lambda s: s['mechanicalPlan']['water'].update(y=65),
                     lambda s: s['mechanicalPlan']['shaft'].update(x=8),
                     lambda s: s['mechanicalPlan']['water'].update(x=7),
                     lambda s: s.update(developing=False),
                     lambda s: s['sawmill'].update(z=1),
                     lambda s: s['stockpile'].update(x=-20),
                     lambda s: s['stockpile'].update(y=51),
                     lambda s: s.update(smelter=dict(x=5, y=64, z=0)),
                     lambda s: s.update(exchangeInput=dict(x=7, y=64, z=0)),
                     lambda s: s['farmPlots'].append(dict(x=5, y=63, z=0)),
                     lambda s: s['retiredBlocks'].append(dict(x=7, y=64, z=0)),
                     lambda s: s['shelterBlocks'].append(dict(x=5, y=64, z=0)),
                     lambda s: s['developmentPlan'].append(dict(position=dict(x=5, y=64, z=0))),
                     lambda s: s.update(relocation=dict(target=dict(x=5, y=64, z=0), workbench=dict(x=8, y=64, z=0),
                                                         shelterBlocks=[], developmentPlan=[], farmPlots=[]))]
        for index, mutation in enumerate(mutations):
            with self.subTest(mutation=index):
                state = self.mechanical_state(); mutation(state)
                with self.assertRaises(ValueError): audit.snapshot_metrics(state, 'synthetic')
        state = self.mechanical_state()
        for key in ('stockpile', 'sawmill'):
            state[key]['x'] += 29_999_995
        for key in ('machine', 'shaft', 'water'):
            state['mechanicalPlan'][key]['x'] += 29_999_995
        with self.assertRaises(ValueError): audit.snapshot_metrics(state, 'synthetic')

    def test_mechanical_pickup_and_interrupted_placement_preserve_exact_part_and_cargo(self):
        for material, part in (('minecraft:stonecutter', 'machine'), ('minecraft:oak_log', 'shaft')):
            take = self.mechanical_state(); worker = take['residents'][0]
            worker.update(task='TAKE_MECHANICAL', material=material, recipe=None, cargo={},
                          target=copy.deepcopy(take['stockpile']), destination=copy.deepcopy(take['mechanicalPlan'][part]))
            audit.snapshot_metrics(take, 'synthetic')
            place = copy.deepcopy(take); worker = place['residents'][0]
            worker.update(task='PLACE_MECHANICAL', target=copy.deepcopy(worker['destination']), destination=None, cargo={material: 1})
            audit.snapshot_metrics(place, 'synthetic')
            for mutation in (lambda s: s.update(mechanicalPlan=None),
                             lambda s: s['residents'][0]['cargo'].update({material: 2}),
                             lambda s: s['residents'][0]['cargo'].update({material: True}),
                             lambda s: s['residents'][0]['cargo'].update({'minecraft:stick': 1}),
                             lambda s: s['residents'][0].update(material='minecraft:stone'),
                             lambda s: s['residents'][0].update(destination=copy.deepcopy(s['mechanicalPlan'][part])),
                             lambda s: s['residents'][0]['target'].update(z=9)):
                broken = copy.deepcopy(place); mutation(broken)
                with self.assertRaises(ValueError): audit.snapshot_metrics(broken, 'synthetic')
            worker = take['residents'][0]; worker['cargo'] = {material: 1}
            with self.assertRaises(ValueError): audit.snapshot_metrics(take, 'synthetic')

    def test_adult_aid_requires_other_and_preserves_exact_edible_cargo_after_recipient_death(self):
        for edible in ('minecraft:bread', 'minecraft:apple', 'minecraft:sweet_berries'):
            take = self.state(0, version=10)
            take['residents'][0].update(task='TAKE_AID_FOOD', careTarget='resident-2', cargo={}, material=None,
                                       recipe=None, target=dict(x=0, y=64, z=0), destination=None)
            audit.snapshot_metrics(take, 'synthetic')
            feed = copy.deepcopy(take); feed['residents'][0].update(task='FEED_ADULT', cargo={edible: 1})
            audit.snapshot_metrics(feed, 'synthetic')
            dead = copy.deepcopy(feed)
            dead['residents'][1]['health'] = 0; dead['society']['people'][1]['alive'] = False
            self.assertEqual(1, audit.snapshot_metrics(dead, 'synthetic')['alive'])
            self.assertEqual({edible: 1}, dead['residents'][0]['cargo'])
            for mutation in (lambda s: s['residents'][0].update(careTarget=None),
                             lambda s: s['residents'][0].update(careTarget='resident-1'),
                             lambda s: s['residents'][0].update(careTarget='resident-3'),
                             lambda s: s['residents'][0].update(material=edible),
                             lambda s: s['residents'][0].update(cargo={}),
                             lambda s: s['residents'][0].update(cargo={edible: 2}),
                             lambda s: s['residents'][0].update(cargo={edible: True}),
                             lambda s: s['residents'][0].update(cargo={'minecraft:stone': 1})):
                broken = copy.deepcopy(feed); mutation(broken)
                with self.assertRaises(ValueError): audit.snapshot_metrics(broken, 'synthetic')
            take['residents'][0]['cargo'] = {edible: 1}
            with self.assertRaises(ValueError): audit.snapshot_metrics(take, 'synthetic')

    def csv_row(self, state, elapsed):
        living = [resident for resident in state['residents'] if resident['health'] > 0]
        means = [sum(resident[field] for resident in living) / max(1, len(living))
                 for field in ('health', 'hunger', 'thirst', 'fatigue')]
        values = [state['tick'], elapsed, len(living), len(state['residents']), 0, *means,
                  len(state['built']), len(state['developmentBuilt']), str(state['paused']).lower(), 100000]
        return ','.join(map(str, values)) + '\n'

    def fixture(self, *, first=None, sampled=None, final=None, outcome='DURATION_REACHED', contexts=True, gap=False):
        first = first or self.state(0)
        sampled = sampled or self.state(1200, version=first['version'])
        final = final or copy.deepcopy(sampled)
        observer = dict(observed=False, scope='Synthetic unknown observer; not Minecraft evidence')
        meta = dict(formatVersion=1, kind='physical Minecraft observations; not a headless replay or gameplay video',
                    worldSeed=123, dimension='minecraft:overworld', firstTick=first['tick'], requestedActiveTicks=1200,
                    wallTimeLimitSeconds=180, maxBytes=33554432, sampleIntervalServerTicks=20,
                    snapshotIntervalActiveTicks=1200)
        summary = dict(formatVersion=1, outcome=outcome, firstTick=first['tick'], lastTick=final['tick'],
                       activeTicks=final['tick'] - first['tick'], elapsedWallSeconds=60,
                       samples=2, recordedEvents=0, historyCompleteSinceStart=not gap,
                       lastEventSampleTick=final['tick'], snapshots=2, finalSnapshotCaptured=True,
                       pausedAtFinalObservation=final['paused'], bytesBeforeSummary=0)
        if first['version'] >= 8:
            meta['initialNeeds'] = first['needs']
            summary['finalNeeds'] = final['needs']
        self.write('snapshot-0000.json', first)
        # The final forced state can legitimately be at the same tick with new damage/pause.
        self.write('snapshot-0001.json', final)
        self.write('metrics.csv', (','.join(audit.COLUMNS) + '\n' + self.csv_row(first, 0) + self.csv_row(sampled, 59)).encode())
        events = []
        if gap:
            events.append(dict(kind='HISTORY_GAP', observedAtTick=final['tick']))
            new_history = final['history']
        else:
            new_history = final['history'][len(first['history']):]
        events.extend(dict(kind='COLONY_HISTORY', observedAtTick=final['tick'], entry=entry) for entry in new_history)
        summary['recordedEvents'] = len(new_history)
        self.write('events.ndjson', ''.join(json.dumps(event) + '\n' for event in events).encode())
        if contexts:
            meta['initialObserverContext'] = observer
            summary.update(finalObserverContext=observer, observerContextSamples=3, observerContextSamplesComplete=True)
            observations = []
            for state, elapsed, phase in ((first, 0, 'SAMPLE'), (sampled, 58, 'SAMPLE'), (final, 60, 'FINAL')):
                value = dict(observedAtTick=state['tick'], elapsedWallSeconds=elapsed, phase=phase, context=observer)
                if state['version'] >= 8:
                    value['needs'] = state['needs']
                observations.append(value)
            self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        self.write('metadata.json', meta)
        self.write('summary.json', summary)
        self.recount_bytes()

    def assert_consistent(self):
        result = audit.audit_directory(self.root)
        self.assertEqual('CONSISTENT_RECORDED_EVIDENCE', result['status'], result['errors'])
        return result

    def assert_invalid(self, fragment):
        result = audit.audit_directory(self.root)
        self.assertEqual('INVALID', result['status'], result)
        self.assertTrue(any(fragment in error for error in result['errors']), result['errors'])

    def test_legacy_unknown_observer_and_missing_context_are_distinct_valid_evidence(self):
        self.fixture()
        result = self.assert_consistent()
        self.assertFalse(result['initialObserverContext']['observed'])
        self.assertIsNone(result['initialNeeds'])
        self.assertEqual(7, len(result['artifacts']))
        self.assertTrue(all(len(item['sha256']) == 64 for item in result['artifacts']))
        (self.root / 'observer-context.ndjson').unlink()
        self.mutate('metadata.json', lambda state: state.pop('initialObserverContext'))
        self.mutate('summary.json', lambda state: [state.pop(key) for key in ('finalObserverContext', 'observerContextSamples', 'observerContextSamplesComplete')])
        self.assertFalse(self.assert_consistent()['observerStreamPresent'])

    def test_short_extinction_reports_deaths_before_recording_separately(self):
        first = self.state(6710, (False,) * 9 + (True,), paused=True)
        final = self.state(6727, (False,) * 10)
        self.fixture(first=first, sampled=final, final=final, outcome='EXTINCT')
        result = self.assert_consistent()
        self.assertEqual(9, result['alreadyDeadAtRecordingStart'])
        self.assertEqual(17, result['activeTicks'])
        self.assertEqual(0, result['finalPopulation']['alive'])

    def test_deaths_can_raise_living_only_mean_health_without_resurrection(self):
        first = self.state(0)
        first['residents'][0]['health'] = 1
        final = self.state(1200, (False, True))
        self.fixture(first=first, sampled=final, final=final)
        result = self.assert_consistent()
        self.assertEqual(50.5, result['snapshots'][0]['mean_health'])
        self.assertEqual(100, result['snapshots'][-1]['mean_health'])
        self.assertEqual(1, result['finalPopulation']['alive'])

    def test_force_final_same_tick_death_and_pause_need_not_equal_last_csv(self):
        first = self.state(5)
        sampled = self.state(25)
        final = self.state(25, (False, True), paused=True, history=['0: founded', '25: external death'])
        self.fixture(first=first, sampled=sampled, final=final, outcome='STOPPED_BY_OPERATOR')
        result = self.assert_consistent()
        self.assertEqual(1, result['finalPopulation']['alive'])
        self.assertEqual(1, result['historyEvents'])

    def test_tampered_summary_counts_and_totals_are_detected_even_with_recounted_bytes(self):
        for field in ('samples', 'snapshots', 'recordedEvents', 'activeTicks'):
            with self.subTest(field=field):
                self.fixture()
                self.mutate('summary.json', lambda state: state.__setitem__(field, state[field] + 1))
                result = audit.audit_directory(self.root)
                self.assertEqual('INVALID', result['status'], result)

    def test_periodic_snapshot_and_csv_population_or_needs_mismatch_is_rejected(self):
        self.fixture()
        self.mutate('snapshot-0000.json', lambda state: state['residents'][0].__setitem__('hunger', 99))
        self.assert_invalid('snapshot/CSV')

    def test_automatic_extinction_and_duration_cannot_use_force_final_excuse(self):
        self.fixture()
        self.mutate('snapshot-0001.json', lambda state: state['residents'][0].__setitem__('hunger', 99))
        self.assert_invalid('automatic final snapshot')
        self.fixture(outcome='EXTINCT')
        self.assert_invalid('EXTINCT with living')
        self.fixture(sampled=self.state(20), outcome='DURATION_REACHED')
        self.assert_invalid('DURATION_REACHED before')

    def test_snapshot_biography_and_lifetime_identity_are_checked(self):
        self.fixture()
        self.mutate('snapshot-0001.json', lambda state: state['society']['people'][0].__setitem__('alive', False))
        self.assert_invalid('alive mismatch')

    def test_duplicate_events_are_not_deduplicated_and_hidden_gap_is_rejected(self):
        final = self.state(1200, history=['0: founded', '1200: ate', '1200: ate'])
        self.fixture(final=final)
        self.assertEqual(2, self.assert_consistent()['historyEvents'])
        self.fixture(final=self.state(1200, history=['1200: lost rolling history']), gap=True)
        self.assertEqual(1, self.assert_consistent()['historyGaps'])
        self.mutate('summary.json', lambda state: state.__setitem__('historyCompleteSinceStart', True))
        self.assert_invalid('History gaps hidden')

    def test_tampered_history_entry_is_detected_independently_of_byte_totals(self):
        final = self.state(1200, history=['0: founded', '1200: deposited 4 logs'])
        self.fixture(final=final)
        data = (self.root / 'events.ndjson').read_bytes().replace(b'deposited 4 logs', b'deposited 8 logs')
        self.write('events.ndjson', data)
        self.recount_bytes()
        self.assert_invalid('Final history disagrees')

    def test_schema8_needs_are_checked_against_metadata_and_final_context(self):
        self.fixture(first=self.state(0, version=8))
        self.assertEqual('NATIVE_LONG', self.assert_consistent()['initialNeeds']['profile'])
        self.mutate('metadata.json', lambda state: state['initialNeeds'].__setitem__('profile', 'LEGACY'))
        self.assert_invalid('initialNeeds: metadata/snapshot mismatch')
        self.fixture(first=self.state(0, version=8))
        self.mutate('snapshot-0001.json', lambda state: state.pop('needs'))
        self.assert_invalid('schema8 lacks needs')

    def test_schema9_migrated_defaults_and_personal_sightings_preserve_legacy_audits(self):
        for version in (7, 8, 9):
            with self.subTest(version=version):
                self.fixture(first=self.state(0, version=version))
                self.assertEqual(version, self.assert_consistent()['snapshots'][0]['version'])
        first, final = self.state(0, version=9), self.state(1200, version=9)
        final['residents'][0]['resourceMemory'] = self.memory()
        final.update(developing=True, autonomousDevelopment=True, lastDevelopmentPlanTick=1100)
        self.fixture(first=first, sampled=final, final=final)
        self.assertEqual('NATIVE_LONG', self.assert_consistent()['finalNeeds']['profile'])
        self.assertEqual(0, first['residents'][0]['resourceMemory']['lastTick'])
        self.assertFalse(first['autonomousDevelopment'])

    def test_schema9_requires_matching_needs_in_metadata_and_every_observer_sample(self):
        self.fixture(first=self.state(0, version=9))
        self.mutate('metadata.json', lambda state: state.pop('initialNeeds'))
        self.assert_invalid('initialNeeds: metadata/snapshot mismatch')
        self.fixture(first=self.state(0, version=9))
        self.mutate('snapshot-0001.json', lambda state: state.pop('needs'))
        self.assert_invalid('schema9 lacks needs')
        self.fixture(first=self.state(0, version=9))
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        observations[1].pop('needs')
        self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        self.recount_bytes()
        self.assert_invalid('Schema9 observer sample lacks needs')

    def test_schema9_autonomy_is_explicit_bounded_and_requires_a_development_plan(self):
        mutations = [lambda state: state.pop('autonomousDevelopment'),
                     lambda state: state.__setitem__('autonomousDevelopment', 1),
                     lambda state: state.__setitem__('autonomousDevelopment', True),
                     lambda state: state.pop('lastDevelopmentPlanTick'),
                     lambda state: state.__setitem__('lastDevelopmentPlanTick', 1201),
                     lambda state: state.__setitem__('lastDevelopmentPlanTick', -1),
                     lambda state: state.__setitem__('lastDevelopmentPlanTick', '0'),
                     lambda state: state.__setitem__('developing', 'false')]
        for mutation in mutations:
            with self.subTest(mutation=mutations.index(mutation)):
                self.fixture(first=self.state(0, version=9))
                self.mutate('snapshot-0001.json', mutation)
                self.assertEqual('INVALID', audit.audit_directory(self.root)['status'])

    @staticmethod
    def memory():
        return dict(ownerId='resident-1', lastTick=20, sightings=[dict(
            kind='WHEAT', cell=dict(x=2, y=64, z=0), observedFrom=dict(x=0, y=64, z=0),
            observedAt=20, present=True, blockedUntil=0, successes=0, failures=0,
            lastSuccessAt=-1, lastFailureAt=-1, consecutiveFailures=0)])

    def test_schema9_memory_rejects_corruption_owner_future_and_duplicate_or_unordered_evidence(self):
        def sight(value): return value['sightings'][0]
        mutations = [lambda value: value.pop('ownerId'),
                     lambda value: value.__setitem__('ownerId', 'resident-2'),
                     lambda value: value.__setitem__('lastTick', 1201),
                     lambda value: value.__setitem__('lastTick', True),
                     lambda value: value.__setitem__('unknown', 0),
                     lambda value: value.__setitem__('sightings', [copy.deepcopy(sight(value))] * 65),
                     lambda value: value['sightings'].append(copy.deepcopy(sight(value))),
                     lambda value: sight(value).__setitem__('kind', 'UNKNOWN'),
                     lambda value: sight(value).__setitem__('present', 'true'),
                     lambda value: sight(value).__setitem__('observedAt', 21),
                     lambda value: sight(value).__setitem__('observedAt', -2),
                     lambda value: sight(value).__setitem__('observedFrom', None),
                     lambda value: sight(value)['observedFrom'].__setitem__('x', -7),
                     lambda value: sight(value)['cell'].__setitem__('x', 30_000_000),
                     lambda value: sight(value)['cell'].__setitem__('y', 2**31 - 1),
                     lambda value: sight(value)['cell'].__setitem__('z', 0.5),
                     lambda value: sight(value)['cell'].__setitem__('unknown', 0),
                     lambda value: sight(value).__setitem__('successes', 1),
                     lambda value: sight(value).__setitem__('failures', 1),
                     lambda value: sight(value).__setitem__('blockedUntil', 220),
                     lambda value: sight(value).__setitem__('consecutiveFailures', 7),
                     lambda value: sight(value).pop('lastSuccessAt')]
        for index, mutation in enumerate(mutations):
            with self.subTest(case=index):
                self.fixture(first=self.state(0, version=9))
                value = self.memory(); mutation(value)
                self.mutate('snapshot-0001.json', lambda state: state['residents'][0].__setitem__('resourceMemory', value))
                self.assert_invalid('resourceMemory')
        unordered = self.memory()
        earlier = copy.deepcopy(unordered['sightings'][0]); earlier.update(kind='WATER', observedAt=19)
        unordered['sightings'].append(earlier)
        with self.assertRaisesRegex(ValueError, 'unordered memory'):
            audit.resource_memory(unordered, 'resident-1', 1200, 'memory')

    def test_route_only_memory_and_saturated_cooldowns_match_java_model(self):
        value = self.memory()
        sight = value['sightings'][0]
        sight.update(observedFrom=None, observedAt=-1, present=False, failures=1, lastFailureAt=20,
                     consecutiveFailures=1, blockedUntil=220)
        audit.resource_memory(value, 'resident-1', 20, 'route-only')
        value['lastTick'] = 2**63 - 1
        sight.update(lastFailureAt=2**63 - 2, blockedUntil=2**63 - 1)
        audit.resource_memory(value, 'resident-1', 2**63 - 1, 'saturated')
        sight['blockedUntil'] -= 1
        with self.assertRaisesRegex(ValueError, 'route cooldown'):
            audit.resource_memory(value, 'resident-1', 2**63 - 1, 'saturated')
        value = self.memory()
        sight = value['sightings'][0]
        sight.update(failures=1, lastFailureAt=20, consecutiveFailures=1, blockedUntil=221)
        with self.assertRaisesRegex(ValueError, 'route cooldown'):
            audit.resource_memory(value, 'resident-1', 20, 'wrong-duration')

    def test_old_schema_cannot_smuggle_schema9_autonomy_or_personal_memory(self):
        for version in (7, 8):
            for field in ('autonomousDevelopment', 'lastDevelopmentPlanTick', 'resourceMemory'):
                with self.subTest(version=version, field=field):
                    self.fixture(first=self.state(0, version=version))
                    if field == 'resourceMemory':
                        self.mutate('snapshot-0001.json', lambda state: state['residents'][0].update(resourceMemory=self.memory()))
                    else:
                        self.mutate('snapshot-0001.json', lambda state: state.__setitem__(field, False if field == 'autonomousDevelopment' else 0))
                    self.assert_invalid('legacy snapshot contains schema9')

    def test_context_size_and_nearby_population_bounds(self):
        self.fixture()
        self.mutate('metadata.json', lambda state: state['initialObserverContext'].__setitem__('text', 'x' * 4096))
        self.assert_invalid('4 KiB')
        self.fixture()
        self.mutate('metadata.json', lambda state: state['initialObserverContext'].update(observed=True,
                    nearbyNonSpectatorPlayers=2, nonSpectatorPlayersInDimension=1))
        self.assert_invalid('nearby count exceeds')

    def test_monotonicity_truncated_stream_and_duplicate_json_keys_are_rejected(self):
        self.fixture(first=self.state(10), sampled=self.state(1210))
        raw = (self.root / 'metrics.csv').read_bytes().replace(b'1210,59,', b'9,59,')
        self.write('metrics.csv', raw)
        self.recount_bytes()
        self.assert_invalid('clock moved backwards')
        self.fixture()
        self.write('observer-context.ndjson', (self.root / 'observer-context.ndjson').read_bytes().rstrip())
        self.recount_bytes()
        self.assert_invalid('truncated last line')
        self.fixture()
        self.write('metadata.json', (self.root / 'metadata.json').read_bytes().replace(b'"firstTick":0', b'"firstTick":0,"firstTick":1'))
        self.recount_bytes()
        self.assert_invalid('Duplicate JSON key')

    def test_live_run_is_incomplete_without_parsing_growing_or_malformed_streams(self):
        self.write('metrics.csv', b'half-written-live-data')
        result = audit.audit_directory(self.root)
        self.assertEqual('INCOMPLETE', result['status'])
        self.assertEqual([], result['artifacts'])

    def test_read_only_audit_preserves_all_source_bytes(self):
        self.fixture()
        before = {path.name: path.read_bytes() for path in self.root.iterdir()}
        self.assert_consistent()
        self.assertEqual(before, {path.name: path.read_bytes() for path in self.root.iterdir()})

    def test_size_stop_may_have_one_context_without_csv_and_no_final_snapshot(self):
        self.fixture(outcome='SIZE_LIMIT')
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        extra = copy.deepcopy(observations[-1])
        extra['phase'] = 'SAMPLE'
        observations.insert(-1, extra)
        self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        self.mutate('summary.json', lambda state: state.update(observerContextSamples=4, finalSnapshotCaptured=False))
        result = self.assert_consistent()
        self.assertFalse(result['finalSnapshotCaptured'])
        self.assertNotIn('finalPopulation', result)
        self.assertTrue(result['warnings'])

    def test_initial_snapshot_size_limit_can_have_no_csv_samples_or_snapshots(self):
        self.fixture(outcome='SNAPSHOT_SIZE_LIMIT')
        (self.root / 'snapshot-0000.json').unlink()
        (self.root / 'snapshot-0001.json').unlink()
        self.write('metrics.csv', (','.join(audit.COLUMNS) + '\n').encode())
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        final = observations[-1]
        final['observedAtTick'] = 0
        self.write('observer-context.ndjson', (json.dumps(final) + '\n').encode())
        self.mutate('summary.json', lambda state: state.update(samples=0, snapshots=0, lastTick=0, activeTicks=0,
                    lastEventSampleTick=0, finalSnapshotCaptured=False, observerContextSamples=1))
        result = self.assert_consistent()
        self.assertNotIn('initialPopulation', result)
        self.assertEqual([], result['snapshots'])

    def test_incomplete_context_cannot_hide_an_inconsistent_final_context_that_was_written(self):
        self.fixture(outcome='SIZE_LIMIT')
        self.mutate('summary.json', lambda state: state.update(observerContextSamplesComplete=False,
                    finalObserverContext={'observed': False, 'scope': 'Different final context'}))
        self.assert_invalid('Final observer differs')

    def test_periodic_and_force_final_duplicate_tick_are_valid_but_counter_rollback_is_not(self):
        self.fixture()
        final = self.read('snapshot-0001.json')
        self.write('snapshot-0002.json', final)
        self.mutate('summary.json', lambda state: state.update(snapshots=3))
        self.assert_consistent()
        self.mutate('snapshot-0001.json', lambda state: state['produced'].update({'minecraft:oak_log': 4}))
        self.assert_invalid('cumulative ledger decreased')

    def measured_context(self, total=1000, capacity=256, cpu_samples=None):
        samples = min(total, capacity)
        cpu_samples = min(samples, 128) if cpu_samples is None else cpu_samples
        def window(count, high):
            if not count:
                return dict(samples=0, available=False)
            return dict(samples=count, available=True, p50=high if count == 1 else high / 5,
                        p95=high if count < 20 else high / 2, max=high)
        return dict(observed=True, dimension='minecraft:overworld', dimensionTruncated=False,
                    worldTicking=True, worldTime=1000, worldTimeOfDay=1000, difficulty='peaceful',
                    randomTickSpeed=3, nearbyNonSpectatorPlayers=1, nonSpectatorPlayersInDimension=1,
                    serverAverageTickMsAvailable=True, serverAverageTickMs=12,
                    performance=dict(observed=True, profile='low', windowCapacity=capacity,
                        sharedPerTickLimits=dict(scanCells=1024, pathProbes=4, machineOperations=4, structuralNodes=64),
                        liveMonitorPresent=True, totalSamples=total, elapsedMs=window(samples, 10), cpuMs=window(cpu_samples, 1)))

    def replace_contexts(self, values, initial=None, final=None):
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        self.assertEqual(len(observations), len(values))
        for observation, value in zip(observations, values):
            observation['context'] = value
        self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        meta = self.read('metadata.json'); meta['initialObserverContext'] = initial if initial is not None else values[0]
        summary = self.read('summary.json'); summary['finalObserverContext'] = final if final is not None else values[-1]
        self.write('metadata.json', meta); self.write('summary.json', summary)
        self.recount_bytes()

    def test_rolling_windows_are_reported_as_windows_and_high_initial_counter_is_not_active_ticks(self):
        self.fixture()
        first = self.measured_context(1000)
        first['performance']['elapsedMs'].update(p50=2, p95=100, max=999)
        later = self.measured_context(1020)
        later['serverAverageTickMs'] = 20
        self.replace_contexts([first, later, later])
        telemetry = self.assert_consistent()['telemetry']
        self.assertEqual(20, telemetry['monitorCounter']['observedControllerCallDelta'])
        self.assertTrue(telemetry['initialWindowMayContainPreRecordingCalls'])
        elapsed = telemetry['elapsedRollingMs']
        self.assertEqual(3, elapsed['availableWindowReadings'])
        self.assertEqual(999, elapsed['maximumObservedWindowMax']['max'])
        self.assertEqual(100, elapsed['maximumObservedRollingP95']['p95'])
        self.assertEqual(10, elapsed['lastAvailableWindow']['max'])
        self.assertEqual(1000, elapsed['maximumObservedWindowMax']['totalSamples'])
        self.assertNotIn('p95', telemetry)
        self.assertEqual(20, telemetry['serverTickEwmaMs']['maximumObserved']['value'])
        self.assertEqual(2, telemetry['heapUsedSampleBytes']['availableObservations'])
        self.assertEqual(100000, telemetry['heapUsedSampleBytes']['maximumObserved']['value'])

    def test_loaded_chunk_and_entity_tick_eligibility_remain_separate_observed_values(self):
        self.fixture()
        first, later = self.measured_context(1000), self.measured_context(1020)
        first.update(stockpileChunkLoaded=True, stockpileBlockTickTicketEligible=False, stockpileEntityTicking=False)
        later.update(stockpileChunkLoaded=True, stockpileBlockTickTicketEligible=True, stockpileEntityTicking=True)
        self.replace_contexts([first, later, later])
        settings = self.assert_consistent()['telemetry']['settings']
        self.assertTrue(settings['initial']['value']['stockpileChunkLoaded'])
        self.assertIs(False, settings['initial']['value']['stockpileEntityTicking'])
        self.assertIs(False, settings['initial']['value']['stockpileBlockTickTicketEligible'])
        self.assertEqual({'before': False, 'after': True}, settings['details'][0]['changed']['stockpileEntityTicking'])
        self.assertNotIn('stockpileChunkLoaded', settings['details'][0]['changed'])

    def test_legacy_entity_tick_absence_stays_unknown_and_differs_from_observed_false(self):
        self.fixture()
        old, later = self.measured_context(1000), self.measured_context(1020)
        old.update(stockpileChunkLoaded=True, stockpileBlockTickTicketEligible=True)
        later.update(stockpileChunkLoaded=True, stockpileBlockTickTicketEligible=True, stockpileEntityTicking=False)
        self.replace_contexts([old, later, later])
        settings = self.assert_consistent()['telemetry']['settings']
        self.assertIsNone(settings['initial']['value']['stockpileEntityTicking'])
        self.assertIs(False, settings['last']['value']['stockpileEntityTicking'])
        self.assertEqual({'before': None, 'after': False}, settings['details'][0]['changed']['stockpileEntityTicking'])
        # This is evidence validation, not a claim that advancing CSV ticks under this condition is correct game behavior.

    def test_entity_tick_eligibility_rejects_non_boolean_measurements(self):
        for bad in ('false', 0, 1, None):
            with self.subTest(value=bad):
                self.fixture()
                value = self.measured_context()
                value['stockpileEntityTicking'] = bad
                self.replace_contexts([value, value, value])
                self.assert_invalid('stockpileEntityTicking')

    def test_frozen_same_counter_windows_are_valid_repeated_observations_not_new_controller_calls(self):
        state = self.state(15, paused=True)
        self.fixture(first=state, sampled=state, final=state, outcome='STOPPED_BY_OPERATOR')
        value = self.measured_context()
        value['worldTicking'] = False
        self.replace_contexts([value, value, value])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(0, result['monitorCounter']['observedControllerCallDelta'])
        self.assertEqual(3, result['repeatedMonitorCounterReadings'])
        self.assertEqual(3, result['worldFrozenAtObservationReadings'])
        self.assertEqual(3, result['colonyPausedAtObservationReadings'])

    def test_runtime_absence_monitor_absence_and_empty_window_do_not_invent_zero_quantiles(self):
        for kind in ('missing', 'unobserved', 'no-monitor', 'empty'):
            with self.subTest(kind=kind):
                self.fixture()
                value = self.measured_context(0)
                if kind == 'missing': value.pop('performance')
                elif kind == 'unobserved': value['performance'] = {'observed': False}
                elif kind == 'no-monitor':
                    value['performance']['liveMonitorPresent'] = False
                    for field in ('totalSamples', 'elapsedMs', 'cpuMs'): value['performance'].pop(field)
                self.replace_contexts([value, value, value])
                result = self.assert_consistent()['telemetry']
                self.assertIsNone(result['elapsedRollingMs']['lastAvailableWindow'])
                self.assertIsNone(result['cpuRollingMs']['maximumObservedWindowMax'])
                field = {'missing': 'performanceFieldMissingReadings', 'unobserved': 'runtimeUnobservedReadings',
                         'no-monitor': 'liveMonitorAbsentReadings', 'empty': 'liveMonitorReadings'}[kind]
                self.assertEqual(3, result[field])

    def test_partial_cpu_can_have_higher_percentiles_than_elapsed_without_being_whole_window(self):
        self.fixture()
        value = self.measured_context(cpu_samples=1)
        value['performance']['elapsedMs'].update(p50=.1, p95=.2, max=10)
        value['performance']['cpuMs'].update(p50=8, p95=8, max=8)
        self.replace_contexts([value, value, value])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(3, result['partialCpuWindowReadings'])
        self.assertEqual(1, result['cpuRollingMs']['lastAvailableWindow']['samples'])
        self.assertEqual(8, result['cpuRollingMs']['lastAvailableWindow']['p95'])

    def test_cpu_unavailable_is_null_and_fabricated_percentiles_are_rejected(self):
        self.fixture()
        value = self.measured_context(cpu_samples=0)
        self.replace_contexts([value, value, value])
        result = self.assert_consistent()['telemetry']
        self.assertIsNone(result['cpuRollingMs']['lastAvailableWindow'])
        self.assertEqual(3, result['cpuRollingMs']['unavailableWindowReadings'])
        self.assertEqual(0, result['partialCpuWindowReadings'])
        value['performance']['cpuMs']['p50'] = 0
        self.replace_contexts([value, value, value])
        self.assert_invalid('unavailable distribution invented')

    def test_impossible_distribution_counts_availability_order_and_small_quantiles_are_rejected(self):
        mutations = [
            ('window count', lambda p: p['elapsedMs'].update(samples=255)),
            ('samples/available', lambda p: p['elapsedMs'].update(available=False)),
            ('expected p50', lambda p: p['elapsedMs'].update(p50=9, p95=5)),
            ('invalid finite', lambda p: p['elapsedMs'].update(max=-1)),
            ('invalid integer', lambda p: p['cpuMs'].update(samples=257)),
            ('small-window p95', lambda p: p['cpuMs'].update(samples=1, p50=.2, p95=.5, max=1)),
            ('one-sample quantiles', lambda p: p['cpuMs'].update(samples=1, p50=.2, p95=1, max=1)),
        ]
        for fragment, mutate in mutations:
            with self.subTest(fragment=fragment):
                self.fixture()
                value = self.measured_context()
                mutate(value['performance'])
                self.replace_contexts([value, value, value])
                self.assert_invalid(fragment)

    def test_nonfinite_telemetry_and_unavailable_server_value_are_rejected(self):
        for invalid in (float('nan'), float('inf')):
            self.fixture()
            value = self.measured_context()
            value['performance']['elapsedMs']['max'] = invalid
            self.replace_contexts([value, value, value])
            self.assert_invalid('invalid JSON')
        self.fixture()
        value = self.measured_context()
        value['serverAverageTickMsAvailable'] = False
        self.replace_contexts([value, value, value])
        self.assert_invalid('unavailable server EWMA')

    def test_actual_caps_are_not_guessed_from_profile_and_long_max_durations_are_bounded(self):
        self.fixture()
        value = self.measured_context(total=2**63 - 1, capacity=64)
        for field in ('elapsedMs', 'cpuMs'):
            value['performance'][field].update(p50=audit.MAX_DURATION_MS, p95=audit.MAX_DURATION_MS, max=audit.MAX_DURATION_MS)
        value['performance']['sharedPerTickLimits']['scanCells'] = 65536
        self.replace_contexts([value, value, value])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(64, result['elapsedRollingMs']['lastAvailableWindow']['windowCapacity'])
        self.assertEqual(65536, result['settings']['initial']['value']['performanceConfig']['sharedPerTickLimits']['scanCells'])

    def test_counter_regression_or_changed_distribution_without_new_call_is_rejected(self):
        self.fixture()
        first, later = self.measured_context(1000), self.measured_context(999)
        self.replace_contexts([first, later, later])
        self.assert_invalid('counter moved backwards')
        self.fixture()
        later = copy.deepcopy(first)
        later['performance']['elapsedMs']['p95'] += 1
        self.replace_contexts([first, later, later])
        self.assert_invalid('unchanged live counter')

    def test_config_change_or_unobserved_gap_prevents_summing_counters_across_epochs(self):
        self.fixture()
        first, changed = self.measured_context(1000), self.measured_context(10, capacity=32)
        changed['performance']['profile'] = 'custom'
        self.replace_contexts([first, changed, changed])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(2, result['observedMonitorEpochs'])
        self.assertIsNone(result['monitorCounter']['observedControllerCallDelta'])
        self.assertEqual(1, result['settings']['transitions'])
        self.fixture()
        unknown = self.measured_context(); unknown['performance'] = {'observed': False}
        after_gap = self.measured_context(10)
        self.replace_contexts([first, unknown, after_gap])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(2, result['observedMonitorEpochs'])
        self.assertIsNone(result['monitorCounter']['observedControllerCallDelta'])

    def test_needs_change_inside_schema8_recording_cannot_be_hidden_between_matching_endpoints(self):
        self.fixture(first=self.state(0, version=8))
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        observations[1]['needs']['profile'] = 'LEGACY'
        self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        self.recount_bytes()
        self.assert_invalid('needs profile changed within recording')

    def test_legacy_schema7_cannot_be_relabelled_with_an_injected_needs_profile(self):
        self.fixture()
        result = self.assert_consistent()
        self.assertIsNone(result['initialNeeds'])
        self.assertIsNone(result['telemetry']['settings']['initial']['value']['needs'])
        self.mutate('snapshot-0000.json', lambda state: state.update(needs={'version': 1, 'profile': 'LEGACY'}))
        self.assert_invalid('schema7 cannot contain')
        self.fixture()
        observations = [json.loads(line) for line in (self.root / 'observer-context.ndjson').read_text().splitlines()]
        observations[1]['needs'] = {'version': 1, 'profile': 'NATIVE_LONG'}
        self.write('observer-context.ndjson', ''.join(json.dumps(value) + '\n' for value in observations).encode())
        self.recount_bytes()
        self.assert_invalid('Schema7 observer sample cannot contain')

    def test_day_clock_reset_and_difficulty_changes_are_observed_without_inventing_exact_intervention(self):
        self.fixture()
        first, later = self.measured_context(1000), self.measured_context(1020)
        first.update(difficulty='normal', worldTimeOfDay=24000)
        later.update(difficulty='peaceful', worldTime=1020, worldTimeOfDay=1000)
        self.replace_contexts([first, later, later])
        result = self.assert_consistent()['telemetry']
        self.assertEqual(1, result['settings']['transitions'])
        self.assertEqual({'before': 'normal', 'after': 'peaceful'}, result['settings']['details'][0]['changed']['difficulty'])
        self.assertNotIn('worldTimeOfDay', result['settings']['details'][0]['changed'])

    def test_same_tick_transition_details_are_bounded_but_omitted_count_is_exact(self):
        telemetry = audit.TelemetryAudit()
        for index in range(130):
            value = {'observed': True, 'difficulty': 'normal' if index % 2 else 'peaceful'}
            telemetry.observe_context(value, None, {'source': 'synthetic:' + str(index), 'observedAtTick': 5}, stream=True)
        result = telemetry.finish()['settings']
        self.assertEqual(129, result['transitions'])
        self.assertEqual(64, len(result['details']))
        self.assertEqual(65, result['omittedTransitionDetails'])
        self.assertEqual('synthetic:129', result['last']['at']['source'])

    def test_stream_parser_is_lazy_and_exact_raw_context_budget_ignores_nested_lookalike_keys(self):
        values = audit.ndjson(b'{}\n{"bad":NaN}\n', 'synthetic.ndjson')
        self.assertEqual({}, next(values))
        with self.assertRaisesRegex(ValueError, 'invalid JSON'):
            next(values)
        base = '{"observed":false,"n":1.0E10,"padding":""}'
        context_text = base[:-2] + 'x' * (4096 - len(base)) + base[-2:]
        raw = ('{"nested":{"context":{"ignored":"' + 'y' * 5000 + '"}},"context":' + context_text + '}').encode()
        parsed = audit.parse_json(raw, 'raw-size')
        emitted = audit.raw_member_size(raw, 'context')
        self.assertEqual(4096, emitted)
        self.assertGreater(len(json.dumps(parsed['context'], separators=(',', ':'))), 4096)
        audit.context(parsed['context'], 'exact emitted size', emitted)
        with self.assertRaisesRegex(ValueError, '4 KiB'):
            audit.context(parsed['context'], 'oversized emitted size', emitted + 1)

    def test_biological_calendar_changes_are_snapshot_observations_separate_from_needs(self):
        self.fixture(first=self.state(0, version=8))
        normal = dict(ticksPerMonth=1200, gestationMonths=9, cooldownMonths=36, ageLimitMonths=1200)
        accelerated = dict(normal, ticksPerMonth=20)
        self.mutate('snapshot-0000.json', lambda state: state['society'].update(config=normal))
        self.mutate('snapshot-0001.json', lambda state: state['society'].update(config=accelerated))
        result = self.assert_consistent()['telemetry']
        self.assertEqual(1, result['biologicalCalendarSnapshots']['transitions'])
        self.assertEqual(20, result['biologicalCalendarSnapshots']['last']['value']['config']['ticksPerMonth'])
        self.assertEqual('NATIVE_LONG', result['settings']['initial']['value']['needs']['profile'])

    def test_size_stop_summary_anchor_can_be_newer_without_becoming_a_streamed_window(self):
        self.fixture(outcome='SIZE_LIMIT')
        first, sampled, final = self.measured_context(1000), self.measured_context(1020), self.measured_context(1030)
        final['performance']['elapsedMs'].update(p50=2, p95=99, max=100)
        self.replace_contexts([first, sampled, final])
        lines = (self.root / 'observer-context.ndjson').read_bytes().splitlines(keepends=True)
        self.write('observer-context.ndjson', b''.join(lines[:2]))
        self.mutate('summary.json', lambda state: state.update(observerContextSamples=2, observerContextSamplesComplete=False))
        result = self.assert_consistent()['telemetry']
        self.assertEqual(2, result['streamReadings'])
        self.assertEqual(1020, result['elapsedRollingMs']['lastAvailableWindow']['totalSamples'])
        self.assertEqual(10, result['elapsedRollingMs']['maximumObservedWindowMax']['max'])
        self.assertTrue(result['finalSummaryCounterNewerThanLastStream'])
        self.assertEqual(30, result['monitorCounter']['observedControllerCallDelta'])

    def test_observer_stream_row_limit_is_enforced_lazily(self):
        original = audit.MAX_ROWS
        try:
            audit.MAX_ROWS = 3
            values = audit.ndjson(b'{}\n' * 4, 'synthetic-limit.ndjson')
            for _ in range(3): self.assertEqual({}, next(values))
            with self.assertRaisesRegex(ValueError, 'row limit'):
                next(values)
        finally:
            audit.MAX_ROWS = original


if __name__ == '__main__':
    unittest.main(verbosity=2)
