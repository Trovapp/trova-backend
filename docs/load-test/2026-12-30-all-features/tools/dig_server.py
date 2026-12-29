"""서버 표본에서 시간 구간별 자원 요약(입장 칸, DB 연결, CPU, 힙, GC, API별 DB 왕복). 사용: dig_server.py <서버 결과 폴더> [--uris=a,b] <이름:시작:끝>..."""
import gzip, json, sys

def load(d):
    return [json.loads(l) for l in gzip.open(d + '/server-samples.jsonl.gz', 'rt', encoding='utf-8')]

def g(s, k):
    return s.get('app', {}).get(k)

H = 'pool="HikariPool-1"'
def summarize(S, a, b, uris=None):
    w = [s for s in S if a <= s['t'] <= b and s.get('app')]
    if len(w) < 2:
        return {'samples': len(w)}
    f, l = w[0], w[-1]
    def mx(k): return max((g(s, k) or 0) for s in w)
    def mean(k):
        v = [g(s, k) for s in w if g(s, k) is not None]
        return sum(v) / len(v) if v else None
    def d(k): return (g(l, k) or 0) - (g(f, k) or 0)
    heap = max(sum(v for kk, v in s['app'].items() if kk.startswith('jvm_memory_used_bytes{area="heap"')) for s in w) / 2**20
    gcp = sum(d(k) for k in l['app'] if k.startswith('jvm_gc_pause_seconds_sum'))
    acq_n = d(f'hikaricp_connections_acquire_seconds_count{{{H}}}')
    acq_s = d(f'hikaricp_connections_acquire_seconds_sum{{{H}}}')
    use_n = d(f'hikaricp_connections_usage_seconds_count{{{H}}}')
    use_s = d(f'hikaricp_connections_usage_seconds_sum{{{H}}}')
    dock = []
    for s in w:
        c = s.get('containers', {}).get('app-1', {}).get('cpu')
        if c: dock.append(float(c.rstrip('%')))
    dbc = []
    for s in w:
        c = s.get('containers', {}).get('db-1', {}).get('cpu')
        if c: dbc.append(float(c.rstrip('%')))
    out = {
        'samples': len(w), 'secs': round(l['t'] - f['t']),
        'app_cpu_pct_mean': round(sum(dock) / len(dock)) if dock else None,
        'app_cpu_pct_p90': sorted(dock)[int(len(dock) * .9)] if dock else None,
        'db_cpu_pct_mean': round(sum(dbc) / len(dbc)) if dbc else None,
        'hikari_max': mx(f'hikaricp_connections_max{{{H}}}'),
        'hikari_active_max': mx(f'hikaricp_connections_active{{{H}}}'),
        'hikari_active_mean': round(mean(f'hikaricp_connections_active{{{H}}}') or 0, 1),
        'hikari_pending_max': mx(f'hikaricp_connections_pending{{{H}}}'),
        'hikari_pending_mean': round(mean(f'hikaricp_connections_pending{{{H}}}') or 0, 1),
        'hikari_acquire_ms_mean': round(acq_s / acq_n * 1000, 1) if acq_n else None,
        'hikari_usage_ms_mean': round(use_s / use_n * 1000, 1) if use_n else None,
        'hikari_timeouts': d(f'hikaricp_connections_timeout_total{{{H}}}'),
        'adm_active_max': mx('trova_admission_active{application="trova-backend"}'),
        'adm_active_mean': round(mean('trova_admission_active{application="trova-backend"}') or 0, 1),
        'adm_waiting_max': mx('trova_admission_waiting{application="trova-backend"}'),
        'adm_waiting_mean': round(mean('trova_admission_waiting{application="trova-backend"}') or 0, 1),
        'adm_rejected': {r: d(f'trova_admission_rejected_total{{reason="{r}"}}') for r in ('queue_full', 'wait_timeout')},
        'heavy_rejected': {k.split('{')[1][:-1]: d(k) for k in l['app'] if k.startswith('trova_heavy_rejected_total') and d(k)},
        'heap_max_mib': round(heap), 'gc_pause_s': round(gcp, 2),
        'threads_live_max': mx('jvm_threads_live_threads{application="trova-backend"}'),
    }
    if uris:
        q = {}
        for u in uris:
            cn = sum(d(k) for k in l['app'] if k.startswith('trova_db_queries_per_request_count') and f'uri="{u}"' in k)
            sm = sum(d(k) for k in l['app'] if k.startswith('trova_db_queries_per_request_sum') and f'uri="{u}"' in k)
            hn = sum(d(k) for k in l['app'] if k.startswith('http_server_requests_seconds_count') and f'uri="{u}"' in k)
            hs = sum(d(k) for k in l['app'] if k.startswith('http_server_requests_seconds_sum') and f'uri="{u}"' in k)
            q[u] = {'db_q_per_req': round(sm / cn, 1) if cn else None, 'n': hn, 'server_ms_mean': round(hs / hn * 1000) if hn else None}
        out['uris'] = q
    return out

if __name__ == '__main__':
    S = load(sys.argv[1])
    uris = None
    args = sys.argv[2:]
    if args and args[0].startswith('--uris='):
        uris = args[0][7:].split(',')
        args = args[1:]
    for spec in args:
        n, a, b = spec.split(':')
        print(n, json.dumps(summarize(S, float(a), float(b), uris), ensure_ascii=False))
