"""Reconcile Android App Summary PSS categories without attributing object ownership."""
import hashlib
import json
import re
import runpy
import sys
import unittest
import zipfile
from pathlib import Path

v = runpy.run_path(str(Path(__file__).with_name('verify-resource-retention.py')))
require = v['require']
CATEGORIES = ('Java Heap', 'Native Heap', 'Code', 'Stack', 'Graphics', 'Private Other', 'System')


def summary(raw):
    blocks = re.findall(r'(?ms)^\s*App Summary\s*$\n(.*?)^\s*Objects\s*$', raw)
    require(len(blocks) == 1, 'ambiguous App Summary')
    result = {}
    for label in (*CATEGORIES, 'TOTAL PSS'):
        matches = re.findall(r'(?m)^[ \t]*'+re.escape(label)+r':[ \t]*(\d+)\b', blocks[0])
        require(len(matches) == 1, 'missing/duplicate '+label)
        result[label] = int(matches[0])
    require(sum(result[k] for k in CATEGORIES) == result['TOTAL PSS'], 'PSS category sum mismatch')
    return result


def inspect(path, digest, source, prior_source):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, 'archive digest')
    with zipfile.ZipFile(path) as z:
        require(len(z.namelist()) == len(set(z.namelist())) and z.testzip() is None, 'archive integrity')
        read = lambda name: z.read(name).decode('utf-8')
        verified = v['reconcile'](read, source, digest, prior_source=prior_source)
        samples = [summary(read(f'retention-{i:02d}-meminfo.txt')) for i in range(16)]
        recorded = json.loads(read('resource-retention.json'))['samples']
        require(all(a['TOTAL PSS'] == b['pss_kib'] for a,b in zip(samples, recorded)), 'recorded PSS mismatch')
    series = {}
    for k in (*CATEGORIES, 'TOTAL PSS'):
        values = [s[k] for s in samples]
        late = values[3::3]
        series[k] = dict(idle=values[0], playing=values[1::3], close_3s=values[2::3], close_15s=late,
                         last_minus_first_close=late[-1]-late[0], last_minus_idle=late[-1]-values[0])
    return dict(source=source, apk_sha256=verified['apk_sha256'], archive_sha256=digest, sample_count=16,
                units='KiB', series=series, limits='Android accounting categories, not object ownership, allocation provenance or leak diagnosis.')


class Checks(unittest.TestCase):
    def test_exact_sum_and_rejections(self):
        raw = 'App Summary\n'+'\n'.join(k+': 1' for k in CATEGORIES)+'\nTOTAL PSS: 7\nObjects\n'
        self.assertEqual(summary(raw)['TOTAL PSS'], 7)
        for invalid in (raw.replace('System: 1', ''), raw.replace('System: 1', 'System: 1\nSystem: 1'),
                        raw.replace('TOTAL PSS: 7', 'TOTAL PSS: 8'), raw+raw):
            with self.assertRaises(ValueError): summary(invalid)


if __name__ == '__main__':
    if sys.argv[1:] == ['--self-test']:
        unittest.main(argv=[sys.argv[0]], verbosity=2)
    elif len(sys.argv) == 5:
        print(json.dumps(inspect(Path(sys.argv[1]), sys.argv[2], sys.argv[3], sys.argv[4]), indent=2))
    else:
        raise SystemExit('Expected ZIP, SHA256, source SHA and prior baseline source SHA, or --self-test')
