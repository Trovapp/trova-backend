"""운영 Grafana Cloud(Prometheus)에서 측정 구간의 지표를 읽어 CSV로 남긴다. 읽기만 한다.

키는 ~/.trova-grafana.env에서 읽고 출력하거나 저장하지 않는다. 화면 캡처가 아니라 같은 지표의 원본 숫자다.
실행: python3 grafana_export.py <meta.json이 있는 폴더> [...]   → 폴더마다 grafana.csv
"""
import base64, csv, json, sys, time, urllib.parse, urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

J = 'job="trova-prod"'
R = '[2m]'
Q = {
    'steal_pct': f'100*sum(rate(host_cpu_time_seconds_total{{{J},mode="steal"}}{R}))/2',
    'rps_2xx': f'sum(rate(http_server_requests_seconds_count{{{J},uri!~"/actuator.*",status=~"2.."}}{R}))',
    'rps_503': f'sum(rate(http_server_requests_seconds_count{{{J},uri!~"/actuator.*",status="503"}}{R})) or vector(0)',
    'p95_s': f'histogram_quantile(0.95,sum by (le)(rate(http_server_requests_seconds_bucket{{{J},uri!~"/actuator.*|.*/stream.*|.*/events.*"}}{R})))',
    'db_active': f'sum(hikaricp_connections_active{{{J}}})',
    'db_pending': f'sum(hikaricp_connections_pending{{{J}}})',
    'admission_active': f'max(trova_admission_active{{{J}}})',
    'admission_waiting': f'max(trova_admission_waiting{{{J}}})',
    'gc_pause_pct': f'100*sum(rate(jvm_gc_pause_seconds_sum{{{J}}}{R}))',
    'heap_used_mib': f'sum(jvm_memory_used_bytes{{{J},area="heap"}})/1048576',
    'mem_available_mib': f'min(host_memory_available_bytes{{{J}}})/1048576',
}
KST = timezone(timedelta(hours=9))


def main():
    env = dict(l.strip().split('=', 1) for l in (Path.home() / '.trova-grafana.env').read_text().splitlines() if '=' in l and not l.startswith('#'))
    env = {k.strip(): v.strip().strip('"\'') for k, v in env.items()}
    auth = 'Basic ' + base64.b64encode(f"{env['GRAFANA_PROM_USER']}:{env['GRAFANA_TOKEN']}".encode()).decode()
    for folder in map(Path, sys.argv[1:]):
        meta = json.loads((folder / 'meta.json').read_text())
        start, end = int(meta['stages'][0]['t0']) - 120, int(meta['stages'][-1]['t1']) + 180
        if time.time() < end:
            sys.exit(f'{folder.name}: 지표가 다 모이려면 {end - int(time.time())}초 더 기다려야 함')
        cols = {}
        for name, q in Q.items():
            url = env['GRAFANA_PROM_URL'].rstrip('/') + '/api/v1/query_range?' + urllib.parse.urlencode({'query': q, 'start': start, 'end': end, 'step': 30})
            with urllib.request.urlopen(urllib.request.Request(url, headers={'Authorization': auth}), timeout=30) as r:
                res = json.load(r)['data']['result']
            cols[name] = {int(float(t)): v for t, v in (res[0]['values'] if res else [])}
        with open(folder / 'grafana.csv', 'w', newline='') as f:
            w = csv.writer(f)
            w.writerow(['kst', 'users'] + list(Q))
            for t in range(start, end + 1, 30):
                u = next((s['users'] for s in meta['stages'] if s['t0'] <= t <= s['t_flow_end']), 0)
                w.writerow([datetime.fromtimestamp(t, KST).strftime('%H:%M:%S'), u] + [('%.3f' % float(cols[n][t]) if t in cols[n] else '') for n in Q])
        print(folder.name, 'grafana.csv', {n: len(c) for n, c in cols.items()})


if __name__ == '__main__':
    main()
