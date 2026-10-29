"""Evidence-integrity checks for the offline statistics viewer; no Minecraft runs."""
from __future__ import annotations
import hashlib
from html.parser import HTMLParser
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('physical_viewer', ROOT / 'scripts/view-physical-recording.py')
VIEW = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VIEW)


class DataParser(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.recording = False
        self.parts = []
        self.recording_elements = 0

    def handle_starttag(self, tag, attrs):
        if tag == 'script' and dict(attrs).get('id') == 'recording':
            self.recording = True
            self.recording_elements += 1

    def handle_endtag(self, tag):
        if tag == 'script':
            self.recording = False

    def handle_data(self, text):
        if self.recording:
            self.parts.append(text)


class ViewerEvidenceTests(unittest.TestCase):
    def test_json_script_closing_tag_cannot_escape_data(self):
        payload = {'label': '</script><script>wrong()</script>& @@TITLE@@ @@DATA@@', 'alive': 3}
        encoded = VIEW.safe_json(payload)
        self.assertNotIn('<', encoded)
        parser = DataParser()
        parser.feed(VIEW.page('Fixture <&> @@DATA@@', encoded))
        self.assertEqual(1, parser.recording_elements)
        self.assertEqual(payload, json.loads(''.join(parser.parts)))

    def test_nonfinite_data_is_rejected(self):
        with self.assertRaises(ValueError):
            VIEW.safe_json({'sample': float('nan')})

    def test_changed_artifact_is_not_rendered_as_the_audited_file(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'runs') as temporary:
            path = Path(temporary) / 'metrics.csv'
            original = b'tick,alive\n0,10\n'
            path.write_bytes(original)
            artifact = {'path': path.name, 'bytes': len(original), 'sha256': hashlib.sha256(original).hexdigest()}
            self.assertEqual(original, VIEW.verified_read(Path(temporary), artifact))
            path.write_bytes(b'tick,alive\n0,11\n')
            with self.assertRaisesRegex(ValueError, 'changed after audit'):
                VIEW.verified_read(Path(temporary), artifact)

    def test_unfinalized_recording_is_not_given_a_terminal_view(self):
        class Auditor:
            @staticmethod
            def audit_directory(_):
                return {'status': 'INCOMPLETE', 'errors': ['No summary.json']}
        with self.assertRaisesRegex(ValueError, 'finalized'):
            VIEW.prepare(ROOT, 'Fixture', Auditor())


if __name__ == '__main__':
    unittest.main()
