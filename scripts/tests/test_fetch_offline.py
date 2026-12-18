import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import fetch_offline as assets


class FetchOfflineTest(unittest.TestCase):
    def test_verified_quantized_output_is_reused_without_tools_or_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / 'pho.bin'
            dest.write_bytes(b'verified fixture')
            source = {'sha256': hashlib.sha256(dest.read_bytes()).hexdigest(),
                      'quantize': {'type': 'q5_1'}}
            with patch.object(assets, 'fetch', side_effect=AssertionError('network not allowed')):
                assets.prepare_asset(source, dest, Path(tmp), None)
            self.assertEqual(b'verified fixture', dest.read_bytes())

    def test_catalog_pins_phowhisper_source_conversion_and_output(self):
        lock = json.loads(assets.LOCK.read_text(encoding='utf-8'))
        item = lock['asr/ggml-PhoWhisper-base-q5_1.bin']
        self.assertEqual('fb9388ae89e3d2dcc3a15c464f9f4c9304bcfc6fb78d00c97ad4fd0a9f899065', item['sha256'])
        self.assertEqual('q5_1', item['quantize']['type'])
        self.assertEqual('5eaee0cc9024eb9e9a99469199920c8b7f5cb9ec', item['quantize']['whisper_cpp_commit'])
        self.assertIn('/resolve/9fb39632e3d0e8af1811df22e83f7a58f51dff24/', item['quantize']['url'])


if __name__ == '__main__':
    unittest.main()
