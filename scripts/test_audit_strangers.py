"""Synthetic schema fixtures for read-only audit checks; no simulation is run."""
import copy
import importlib.util
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('audit_strangers', Path(__file__).with_name('audit-strangers.py'))
audit = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(audit)


class SocialAblationAuditTest(unittest.TestCase):
    def resident(self):
        return {'memory': {'entries': []}, 'knowledge': {'claims': []},
                'relationships': {'relationships': {}},
                'beliefs': {'beliefs': {topic: {'positiveEvidence': 0.0, 'negativeEvidence': 0.0, 'updatedAt': 0}
                                       for topic in ('COOPERATION', 'EXCHANGE_BENEFIT')}},
                'knownPatches': [{'patchId': 0}], 'decisionTrace': {'entries': [{'action': 'EXPLORE'}]}}

    def test_actual_empty_belief_schema_passes_and_keeps_local_map_and_observer_trace(self):
        resident = self.resident()
        before = copy.deepcopy(resident)
        self.assertTrue(audit.has_no_social_experience(resident))
        self.assertEqual(before, resident, 'Audit must not mutate parsed state')

    def test_positive_negative_or_updated_evidence_does_not_pass_as_neutral(self):
        for field in ('positiveEvidence', 'negativeEvidence', 'updatedAt'):
            with self.subTest(field=field):
                resident = self.resident()
                resident['beliefs']['beliefs']['COOPERATION'][field] = 1
                self.assertFalse(audit.has_no_social_experience(resident))

    def test_missing_required_topic_is_not_an_empty_baseline(self):
        resident = self.resident()
        resident['beliefs']['beliefs'].pop('EXCHANGE_BENEFIT')
        self.assertFalse(audit.has_no_social_experience(resident))
        resident['beliefs']['beliefs'].clear()
        self.assertFalse(audit.has_no_social_experience(resident))

    def test_memories_knowledge_and_relationships_remain_forbidden_in_ablation(self):
        for outer, inner in (('memory', 'entries'), ('knowledge', 'claims'), ('relationships', 'relationships')):
            with self.subTest(field=outer):
                resident = self.resident()
                resident[outer][inner] = {'fixture': 'retained experience'}
                self.assertFalse(audit.has_no_social_experience(resident))


class MatrixAuditTest(unittest.TestCase):
    def test_schema_seven_requires_explicit_policy_and_every_snapshot_must_agree(self):
        for policy in ('LEGACY_WANTED_ONLY', 'KNOWN_RESERVE_V1'):
            manifest = {'checkpoint_schema': '7', 'foraging_policy': policy}
            declared = audit.declared_foraging_policy(manifest)
            self.assertEqual(policy, declared)
            state = {'foragingPolicy': policy}
            before = copy.deepcopy(state)
            audit.check_foraging_policy(state, declared, 'fixture')
            self.assertEqual(before, state)
            for wrong in ({}, {'foragingPolicy': None}, {'foragingPolicy': 'UNKNOWN'},
                          {'foragingPolicy': 'KNOWN_RESERVE_V1' if policy == 'LEGACY_WANTED_ONLY' else 'LEGACY_WANTED_ONLY'}):
                with self.subTest(wrong=wrong), self.assertRaises(ValueError):
                    audit.check_foraging_policy(wrong, declared, 'fixture')
        for invalid in ({'checkpoint_schema': '7'}, {'checkpoint_schema': '7', 'foraging_policy': 'UNKNOWN'},
                        {'checkpoint_schema': '7', 'foraging_policy': None}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                audit.declared_foraging_policy(invalid)

    def test_old_audits_do_not_invent_missing_policy_provenance(self):
        self.assertIsNone(audit.declared_foraging_policy({'checkpoint_schema': '6'}))
        audit.check_foraging_policy({}, None, 'old fixture')
        with self.assertRaises(ValueError):
            audit.check_foraging_policy({'foragingPolicy': 'LEGACY_WANTED_ONLY'}, None, 'old fixture')
        with self.assertRaises(ValueError):
            audit.declared_foraging_policy({'checkpoint_schema': '6', 'foraging_policy': 'LEGACY_WANTED_ONLY'})

    def manifest(self, version='v4', seeds='1,2,3,4', ticks='3000'):
        return dict(experiment='ten-strangers-social-laboratory-' + version, seeds=seeds,
                    ticks_per_scenario=ticks, population='10', conditions='ABUNDANT,SCARCE', memory_modes='on,off')

    def test_v4_expands_all_declared_pairs_and_accepts_signed_seeds(self):
        v4, seeds, ticks, cases = audit.contract(self.manifest(seeds='-2,0,4'))
        self.assertTrue(v4)
        self.assertEqual([-2, 0, 4], seeds)
        self.assertEqual(3000, ticks)
        self.assertEqual(12, len(cases))
        self.assertEqual((-2, 'SCARCE', False), cases['seed--2-scarce-memory-off'])

    def test_v3_retains_missing_initial_snapshot_contract(self):
        v4, seeds, ticks, cases = audit.contract(self.manifest('v3', '1', '1000'))
        self.assertFalse(v4)
        self.assertEqual(4, len(cases))

    def test_rejects_duplicate_unbounded_and_missing_conditions(self):
        for kwargs in ({'seeds': '1,1'}, {'seeds': str(2**63)}, {'seeds': ','.join(map(str, range(9)))},
                       {'ticks': '0'}, {'ticks': '10001'}, {'seeds': '1,2,3,4,5', 'ticks': '10000'}):
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                audit.contract(self.manifest(**kwargs))
        manifest = self.manifest()
        manifest['conditions'] = 'ABUNDANT'
        with self.assertRaises(ValueError):
            audit.contract(manifest)

    def initial(self):
        resident = SocialAblationAuditTest().resident()
        neutral = dict(sourceId=-1, independence=.5, confidence=.5, dependency=0., perceivedThreat=0.,
                       socialSupport=.5, authorityTrust=.5, resistance=.5)
        resident.update(inventory={'food': 0, 'water': 0}, knownPatches=[], decisionTrace={'entries': []},
                        lastAction='UNASSIGNED', nextSocialTick=0, hunger=.2, thirst=.2, fatigue=.1, health=1.,
                        autonomy=neutral, lastDecision=dict(contextAtDecision=copy.deepcopy(neutral), choice='NONE',
                        reason='NONE', proposalId=-1, counterpartId=-1, tick=0, economicallyWilling=False))
        return dict(tick=0, nextEventId=1, nextInteractionId=1, events=[], metrics={'gifts': 0}, residents=[resident])

    def test_actual_initial_neutrality_is_checked_without_mutation(self):
        state = self.initial()
        before = copy.deepcopy(state)
        audit.check_initial(state, 'fixture')
        self.assertEqual(before, state)

    def test_rejects_prefilled_stock_experience_and_pressure_at_zero(self):
        for change in ('stock', 'memory', 'pressure', 'trace', 'tick'):
            with self.subTest(change=change):
                state = self.initial(); resident = state['residents'][0]
                if change == 'stock': resident['inventory']['food'] = 1
                if change == 'memory': resident['memory']['entries'] = ['synthetic evidence']
                if change == 'pressure': resident['autonomy']['perceivedThreat'] = .1
                if change == 'trace': resident['decisionTrace']['entries'] = ['synthetic decision']
                if change == 'tick': state['tick'] = 1
                with self.assertRaises(ValueError):
                    audit.check_initial(state, 'fixture')

    def test_html_checks_real_local_targets_anchors_and_rejects_escape(self):
        with tempfile.TemporaryDirectory(prefix='stranger-audit-unit-', dir=audit.readiness.ROOT / 'runs/validation') as temp:
            root = Path(temp)
            (root / 'snapshot.json').write_text('{}', encoding='utf-8')
            (root / 'observer.html').write_text('<p id="initial">real target</p>', encoding='utf-8')
            index = root / 'experiment.html'
            index.write_text('<a href="snapshot.json">snapshot</a><a href="observer.html#initial">view</a>', encoding='utf-8')
            result = audit.inspect_links(root, ['experiment.html', 'observer.html'])
            self.assertEqual(2, result['links_checked'])
            for link in ('missing.json', 'observer.html#missing', '../outside.json', 'https://example.invalid/'):
                with self.subTest(link=link):
                    index.write_text('<a href="' + link + '">bad</a>', encoding='utf-8')
                    with self.assertRaises(ValueError):
                        audit.inspect_links(root, ['experiment.html', 'observer.html'])


if __name__ == '__main__':
    unittest.main(verbosity=2)
