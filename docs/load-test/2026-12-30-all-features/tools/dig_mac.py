"""맥 요청 CSV 요약: 성공만 p95, 거절 비율, 단계별. NOSSE=1이면 SSE 줄을 뺀다. 사용: dig_mac.py <csv.gz> [--by api|f] [--from s] [--to s] [--stages 10:150,...]"""
import csv, gzip, sys, json, os
NOSSE = os.environ.get('NOSSE') == '1'
from datetime import datetime
from collections import defaultdict

def pct(v, p):
    if not v: return None
    v = sorted(v); return round(v[min(len(v) - 1, int(len(v) * p))])

def rows(path):
    for r in csv.DictReader(gzip.open(path, 'rt', encoding='utf-8')):
        if r['prep'] == '1' or (NOSSE and '[sse]' in r['api']): continue
        r['t'] = datetime.fromisoformat(r['ts']).timestamp()
        r['ms'] = float(r['ms']); r['st'] = int(r['st'] or 0); r['att'] = int(r['att'] or 1)
        yield r

def summ(rs):
    first = [r for r in rs if r['att'] == 1]
    ok = [r['ms'] for r in rs if 200 <= r['st'] < 400]
    allms = [r['ms'] for r in first]
    c = defaultdict(int)
    for r in first: c[r['st']] += 1
    n = len(first)
    return {'n_first': n, 'p95_all_first': pct(allms, .95), 'p50_ok': pct(ok, .5), 'p95_ok': pct(ok, .95),
            'rej503_pct': round(100 * c[503] / n, 1) if n else None, 'r429_pct': round(100 * c[429] / n, 1) if n else None,
            'c409': c[409], 'retries': len(rs) - n,
            'final_ok_pct': None, 'codes': dict(sorted(c.items()))}

if __name__ == '__main__':
    a = sys.argv[1:]; path = a.pop(0)
    by = None; stages = None; t0 = None; frm = to = None
    while a:
        k = a.pop(0)
        if k == '--by': by = a.pop(0)
        elif k == '--stages': stages = [tuple(map(int, s.split(':'))) for s in a.pop(0).split(',')]
        elif k == '--from': frm = float(a.pop(0))
        elif k == '--to': to = float(a.pop(0))
    R = list(rows(path))
    if frm is not None: R = [r for r in R if frm <= r['t'] <= (to or 1e20)]
    if stages:
        t0 = min(r['t'] for r in R); s = t0
        for users, secs in stages:
            w = [r for r in R if s + 10 <= r['t'] < s + 10 + secs]
            print(f'stage {users}', json.dumps(summ(w)))
            s += 10 + secs
        sys.exit()
    if by:
        g = defaultdict(list)
        for r in R: g[r[by]].append(r)
        for k in sorted(g, key=lambda k: -len(g[k])): print(k, json.dumps(summ(g[k])))
    else:
        print(json.dumps(summ(R)))
