"""Read thread and Binder/object counters from verified retention evidence; no leak inference."""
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
LABELS = {'local_binders': 'Local Binders', 'proxy_binders': 'Proxy Binders',
          'app_contexts': 'AppContexts', 'view_roots': 'ViewRootImpl',
          'parcels': 'Parcel count', 'death_recipients': 'Death Recipients'}


def counters(stat, mem):
    parsed = v['raw_stat'](stat)
    fields = stat[stat.rfind(')')+1:].split()
    threads = int(fields[17])  # Linux proc stat field 20.
    require(threads > 0, 'invalid thread count')
    result = {'threads': threads}
    v['mem_values'](mem, parsed['pid'])
    for key, label in LABELS.items():
        matches = re.findall(r'\b'+re.escape(label)+r':[ \t]*(\d+)\b', mem)
        require(len(matches) == 1, 'missing or ambiguous '+label)
        result[key] = int(matches[0])
    return result


def inspect(path, digest, source, prior_source):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, 'archive digest mismatch')
    with zipfile.ZipFile(path) as z:
        require(len(z.namelist()) == len(set(z.namelist())) and z.testzip() is None, 'archive integrity')
        read = lambda name: z.read(name).decode('utf-8')
        verified = v['reconcile'](read, source, digest, prior_source=prior_source)
        samples = [counters(read(f'retention-{i:02d}-stat.txt'), read(f'retention-{i:02d}-meminfo.txt'))
                   for i in range(16)]
    series = {}
    for key in samples[0]:
        values = [row[key] for row in samples]
        late = values[3::3]
        series[key] = dict(idle=values[0], playing=values[1::3], close_3s=values[2::3],
                           close_15s=late, last_minus_first_close=late[-1]-late[0],
                           last_minus_idle=late[-1]-values[0])
    return dict(source=source, apk_sha256=verified['apk_sha256'], archive_sha256=digest,
                sample_count=16, series=series,
                limits='Raw process/object counts, not retained-object ownership or causal leak attribution.')


class Checks(unittest.TestCase):
    def test_counts_and_rejections(self):
        _, data = v['Checks']().fixture()
        stat = data['retention-00-stat.txt']
        end = stat.rfind(')')
        fields = stat[end+1:].split(); fields[17] = '41'
        stat = stat[:end+1]+' '+' '.join(fields)
        mem = data['retention-00-meminfo.txt']+'\n'+'\n'.join(label+': 7' for label in LABELS.values())
        self.assertEqual(counters(stat, mem), dict(threads=41, **{k:7 for k in LABELS}))
        for invalid in (mem.replace('Local Binders: 7',''), mem+'\nLocal Binders: 8'):
            with self.assertRaises(ValueError): counters(stat, invalid)
        fields[17] = '0'
        with self.assertRaises(ValueError): counters(stat[:end+1]+' '+' '.join(fields), mem)


if __name__ == '__main__':
    if sys.argv[1:] == ['--self-test']:
        unittest.main(argv=[sys.argv[0]], verbosity=2)
    elif len(sys.argv) == 5:
        print(json.dumps(inspect(Path(sys.argv[1]), sys.argv[2], sys.argv[3], sys.argv[4]), indent=2))
    else:
        raise SystemExit('Expected ZIP, SHA256, source SHA and prior baseline source SHA, or --self-test')
