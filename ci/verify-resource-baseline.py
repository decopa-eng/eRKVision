"""Offline reconciliation of one exact resource evidence ZIP. No performance claim."""
import hashlib
import json
import math
import re
import statistics
import sys
import unittest
import zipfile
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def raw_stat(raw):
    begin, end = raw.find('('), raw.rfind(')')
    require(0 < begin < end, 'invalid proc stat comm')
    f = raw[end+1:].split()
    require(len(f) >= 22, 'short proc stat')
    values = dict(pid=int(raw[:begin]), user_ticks=int(f[11]),
                  kernel_ticks=int(f[12]), start_ticks=int(f[19]), rss_pages=int(f[21]))
    require(values['pid'] > 0 and min(values.values()) >= 0, 'invalid proc values')
    return values


def reconcile(read, source, archive_sha256):
    r = json.loads(read('resource-baseline.json'))
    p = json.loads(read('phone-runtime.json'))
    package = json.loads(read('packaging.json'))
    require(r['schema_version'] == 1, 'unknown resource schema')
    require(re.fullmatch('[0-9a-f]{40}', source) is not None, 'invalid source')
    require(r['source'] == p['source'] == package['source'] == source, 'source mismatch')
    rows = [x for x in package['packages'] if x['target'] == 'phone' and x['abi'] == 'x86_64']
    require(len(rows) == 1, 'ambiguous phone package')
    apk = r['apk_sha256']
    require(re.fullmatch('[0-9a-f]{64}', apk) is not None and
            apk == p['apk_sha256'] == rows[0]['apk_sha256'] == read('installed-apk.sha256').split()[0], 'APK mismatch')
    require(r['installed_file_digest_verified'] is True and p['installed_file_digest_verified'] is True,
            'installed digest not verified')
    require(re.fullmatch('[0-9a-f]{64}', r['fixture_sha256']) is not None, 'invalid fixture digest')
    require(read('resource-baseline.txt').splitlines().count('PASS bounded synthetic phone resource samples and CPU intervals') == 1,
            'missing measurement marker')
    require(r['platform'] == 'API35 x86_64 emulator', 'platform mismatch')
    hz, page = r['clock_ticks_per_second'], r['page_size']
    require(type(hz) is int and hz > 0 and type(page) is int and page >= 1024 and page % 1024 == 0,
            'invalid clock/page configuration')
    samples = r['samples']
    require([s['phase'] for s in samples] == ['idle'] + ['playing']*4 + ['after_close'], 'wrong phases')
    require(len({(s['pid'], s['start_ticks']) for s in samples}) == 1, 'process changed')
    for i, s in enumerate(samples):
        stat = raw_stat(read(f'resource-{i:02d}-stat.txt'))
        require(all(type(s[k]) is int and s[k] == v for k, v in stat.items()), 'stat mismatch')
        pss = re.findall(r'(?m)^\s*TOTAL PSS:\s*(\d+)\b', read(f'resource-{i:02d}-meminfo.txt'))
        require(len(pss) == 1 and type(s['pss_kib']) is int and s['pss_kib'] == int(pss[0]), 'PSS mismatch')
        require(type(s['rss_kib']) is int and s['rss_kib'] == stat['rss_pages']*page//1024, 'RSS mismatch')
        require(type(s['stat_probe_ns']) is int and s['stat_probe_ns'] > 0 and
                type(s['monotonic_ns']) is int and s['monotonic_ns'] > 0, 'invalid probe timing')
    cpu = []
    for a, b in zip(samples, samples[1:]):
        ns = b['monotonic_ns'] - a['monotonic_ns']
        u, k = b['user_ticks']-a['user_ticks'], b['kernel_ticks']-a['kernel_ticks']
        require(ns > 0 and u >= 0 and k >= 0, 'nonmonotonic process counters')
        if a['phase'] == b['phase'] == 'playing':
            cpu.append((u+k)*100.0*1_000_000_000/(hz*ns))
    reported = r['playing_interval_cpu_percent_one_core']
    require(len(reported) == len(cpu) == 3 and all(type(y) in (int,float) and math.isfinite(y) and
            math.isclose(x,y,rel_tol=1e-9,abs_tol=1e-9) for x,y in zip(cpu,reported)), 'CPU mismatch')
    elapsed = r['picker_to_first_frame_ui_ms']
    require(type(elapsed) is int and elapsed > 0, 'invalid UI elapsed time')
    return dict(schema_version=1, source=source, apk_sha256=apk, archive_sha256=archive_sha256,
                fixture_sha256=r['fixture_sha256'], platform=r['platform'], sample_count=6,
                idle_pss_kib=samples[0]['pss_kib'], playing_pss_median_kib=statistics.median(s['pss_kib'] for s in samples[1:5]),
                playing_rss_median_kib=statistics.median(s['rss_kib'] for s in samples[1:5]),
                after_close_pss_kib=samples[-1]['pss_kib'], cpu_percent_one_core=cpu,
                cpu_median_percent_one_core=statistics.median(cpu), picker_to_first_frame_ui_ms=elapsed,
                limits='Raw counters reconciled; host timing and device clock/page-size metadata not independently measured. Single synthetic debug emulator run, not physical performance or improvement evidence.')


def verify(path, expected_sha256, source):
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    require(digest == expected_sha256, 'archive digest mismatch')
    with zipfile.ZipFile(path) as z:
        require(len(z.namelist()) == len(set(z.namelist())) and z.testzip() is None, 'duplicate or corrupt archive entries')
        return reconcile(lambda name: z.read(name).decode('utf-8'), source, digest)


class Checks(unittest.TestCase):
    def fixture(self):
        source, apk = 'a'*40, 'b'*64
        data = {'installed-apk.sha256': apk+'  installed.apk',
                'resource-baseline.txt': 'PASS bounded synthetic phone resource samples and CPU intervals\n'}
        common = dict(source=source, apk_sha256=apk, installed_file_digest_verified=True)
        data['phone-runtime.json'] = json.dumps(common)
        data['packaging.json'] = json.dumps(dict(source=source, packages=[dict(target='phone', abi='x86_64', apk_sha256=apk)]))
        samples = []
        for i, phase in enumerate(['idle']+['playing']*4+['after_close']):
            f = ['S']+['0']*21
            for k,v in ((11,10*i),(12,5*i),(19,99),(21,100+i)):
                f[k] = str(v)
            raw = '7 (name ) with space) '+' '.join(f)
            data[f'resource-{i:02d}-stat.txt'] = raw
            data[f'resource-{i:02d}-meminfo.txt'] = f'TOTAL PSS: {200+i} TOTAL RSS: 999\n'
            samples.append(dict(raw_stat(raw),phase=phase,pss_kib=200+i,rss_kib=(100+i)*4,
                                stat_probe_ns=100,monotonic_ns=(i+1)*1_000_000_000))
        data['resource-baseline.json'] = json.dumps(dict(common,schema_version=1,fixture_sha256='c'*64,
            platform='API35 x86_64 emulator',clock_ticks_per_second=100,page_size=4096,samples=samples,
            playing_interval_cpu_percent_one_core=[15.0]*3,picker_to_first_frame_ui_ms=123))
        return source,data

    def test_exact_reconciliation(self):
        source,data = self.fixture()
        r = reconcile(data.__getitem__,source,'d'*64)
        self.assertEqual(r['playing_pss_median_kib'],202.5)
        self.assertEqual(r['cpu_percent_one_core'],[15.0]*3)

    def test_reject_mutated_values(self):
        for key,value in [('source','e'*40),('playing_interval_cpu_percent_one_core',[15,15,16]),('page_size',16384)]:
            source,data = self.fixture()
            r = json.loads(data['resource-baseline.json']); r[key] = value
            data['resource-baseline.json'] = json.dumps(r)
            with self.assertRaises(ValueError):
                reconcile(data.__getitem__,source,'d'*64)

    def test_reject_mismatched_raw_and_missing_marker(self):
        for key,value in [('resource-02-meminfo.txt','TOTAL PSS: 999'),('resource-baseline.txt',''),('installed-apk.sha256','e'*64)]:
            source,data = self.fixture(); data[key] = value
            with self.assertRaises(ValueError):
                reconcile(data.__getitem__,source,'d'*64)


if __name__ == '__main__':
    if sys.argv[1:] == ['--self-test']:
        unittest.main(argv=[sys.argv[0]],verbosity=2)
    elif len(sys.argv) == 4:
        print(json.dumps(verify(Path(sys.argv[1]),sys.argv[2],sys.argv[3]),indent=2))
    else:
        raise SystemExit('Expected evidence ZIP, expected SHA256, source SHA, or --self-test')
