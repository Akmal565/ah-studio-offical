import hashlib
import tempfile
import unittest
from pathlib import Path
from urdu_asr_score import align, metrics, normalize, score


class ScoringTest(unittest.TestCase):
    def test_urdu_not_erased(self):
        self.assertEqual(normalize('  آج\u00a0 AH Studio\nاردو۔ '), 'آج AH Studio اردو۔')
        self.assertNotEqual(normalize('ي ك'), normalize('ی ک'))
        self.assertEqual(metrics('حال ہے', 'خال ہے')['substitution'], 1)
        self.assertEqual(metrics('حال ہے', 'خال ہے')['wer'], .5)

    def test_every_error_and_repetition(self):
        self.assertEqual(align(['آج', 'ہم'], ['آج']), [dict(op='deletion', reference='ہم', ref_index=1)])
        self.assertEqual(metrics('ہاں', 'ہاں ہاں')['insertion'], 1)
        self.assertEqual(metrics('ہاں ہاں ہاں', 'ہاں ہاں ہاں')['wer'], 0)
        self.assertGreater(metrics('ہاں۔', 'ہاں؟')['cer'], 0)
        self.assertIsNone(metrics('', 'ہاں')['wer'])

    def test_refuses_unverified_audio(self):
        with self.assertRaises(ValueError):
            score(dict(model='tiny', conditions='test', recordings=[dict(id='unverified')]), Path('.'))

    def test_report_and_checksum(self):
        # Data here tests scorer mechanics, not speech recognition or human accuracy.
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root / 'bytes').write_bytes(b'scorer unit test only')
            r = dict(id='unit', audio='bytes', audio_sha256=hashlib.sha256(b'scorer unit test only').hexdigest(),
                     human_verified=True, reference='آج ہم', hypothesis='آج تم', language='ur', predicted_language='ur',
                     reference_segments=[dict(text='آج', start_ms=0, end_ms=500)],
                     hypothesis_segments=[dict(text='آج', start_ms=20, end_ms=520)])
            data = dict(model='test only', conditions='not an ASR measurement', recordings=[r])
            result = score(data, root)
            self.assertEqual(result['summary']['normalized']['wer'], .5)
            self.assertEqual(result['summary']['language_accuracy'], 1)
            self.assertEqual(result['recordings'][0]['segment_boundary_mae_ms'], 20)
            r['audio_sha256'] = 'bad'
            with self.assertRaises(ValueError):
                score(data, root)


if __name__ == '__main__':
    unittest.main()
