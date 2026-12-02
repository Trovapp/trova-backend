"""운영 Grafana Cloud(Prometheus)에서 최근 7일 지표를 읽어 raw/prod/grafana-7d.json.gz·csv로 저장한다.

json은 6만 줄이 넘어 리뷰 diff를 가리므로 gzip으로 저장한다(`gzip -dc grafana-7d.json.gz`로 읽음).

- 읽기 전용(GET query/query_range). 키는 ~/.trova-grafana.env에서 읽고 출력·저장하지 않는다.
- 실행: /private/tmp/trova-534-report-venv/bin/python docs/memory-diet/00-baseline/reproduce/prod_grafana_7d.py
"""
import base64
import csv
import gzip
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE.parent / "raw" / "prod"
ENV = Path.home() / ".trova-grafana.env"

J = 'job="trova-prod"'
NA = 'uri!~"/actuator.*"'
STEP = 900  # 15분
DAYS = 7

RANGE = {
    "heap_used_mib": f"sum(jvm_memory_used_bytes{{{J},area=\"heap\"}})/1048576",
    "heap_committed_mib": f"sum(jvm_memory_committed_bytes{{{J},area=\"heap\"}})/1048576",
    "heap_used_pct": f"100*sum(jvm_memory_used_bytes{{{J},area=\"heap\"}})/sum(jvm_memory_max_bytes{{{J},area=\"heap\",id=\"G1 Old Gen\"}})",
    "nonheap_committed_mib": f"sum(jvm_memory_committed_bytes{{{J},area=\"nonheap\"}})/1048576",
    "metaspace_committed_mib": f"sum(jvm_memory_committed_bytes{{{J},area=\"nonheap\",id=\"Metaspace\"}})/1048576",
    "rss_mib": f"max(host_process_memory_rss_bytes{{{J}}})/1048576",
    "mem_available_mib": f"min(host_memory_available_bytes{{{J}}})/1048576",
    "swap_used_mib": f"max(host_swap_used_bytes{{{J}}})/1048576",
    "gc_pause_max_s": f"max(max_over_time(jvm_gc_pause_max_seconds{{{J}}}[15m]))",
    "gc_pause_s_per_s": f"sum(rate(jvm_gc_pause_seconds_sum{{{J}}}[15m]))",
    "p95_s": f"histogram_quantile(0.95,sum by (le)(rate(http_server_requests_seconds_bucket{{{J},{NA},uri!~\".*/stream.*|.*/events.*\"}}[15m])))",
    "p95_with_sse_s": f"histogram_quantile(0.95,sum by (le)(rate(http_server_requests_seconds_bucket{{{J},{NA}}}[15m])))",
    "req_15m": f"sum(increase(http_server_requests_seconds_count{{{J},{NA}}}[15m]))",
    "5xx_15m": f"sum(increase(http_server_requests_seconds_count{{{J},{NA},status=~\"5..\"}}[15m])) or vector(0)",
    "429_15m": f"sum(increase(http_server_requests_seconds_count{{{J},{NA},status=\"429\"}}[15m])) or vector(0)",
    "4xx_15m": f"sum(increase(http_server_requests_seconds_count{{{J},{NA},status=~\"4..\"}}[15m])) or vector(0)",
    "threads_live": f"max(max_over_time(jvm_threads_live_threads{{{J}}}[15m])) or max(max_over_time(jvm_threads_live{{{J}}}[15m]))",
    "hikari_active_max": f"max(max_over_time(hikaricp_connections_active{{{J}}}[15m]))",
    "hikari_pending_max": f"max(max_over_time(hikaricp_connections_pending{{{J}}}[15m]))",
    "hikari_max": f"max(hikaricp_connections_max{{{J}}})",
    "probe_success": 'min(min_over_time(probe_success{job="trova-health"}[15m]))',
    "psi_mem_some_pct": f"100*sum(rate(host_pressure_stall_seconds_total{{{J},resource=\"memory\",type=\"some\"}}[15m]))",
    "cpu_steal_pct": f"100*sum(rate(host_cpu_time_seconds_total{{{J},mode=\"steal\"}}[15m]))/2",
}

INSTANT = {
    "requests_7d": f"sum(increase(http_server_requests_seconds_count{{{J},{NA}}}[7d]))",
    "5xx_7d": f"sum(increase(http_server_requests_seconds_count{{{J},{NA},status=~\"5..\"}}[7d])) or vector(0)",
    "5xx_by_uri_7d": f"sum by (uri,status)(increase(http_server_requests_seconds_count{{{J},{NA},status=~\"5..\"}}[7d])) > 0",
    "429_by_uri_7d": f"sum by (uri)(increase(http_server_requests_seconds_count{{{J},{NA},status=\"429\"}}[7d])) > 0",
    "4xx_7d": f"sum(increase(http_server_requests_seconds_count{{{J},{NA},status=~\"4..\"}}[7d])) or vector(0)",
    "probe_success_avg_7d": 'avg_over_time(min(probe_success{job="trova-health"})[7d:5m])',
    "gc_pause_max_7d_s": f"max(max_over_time(jvm_gc_pause_max_seconds{{{J}}}[7d]))",
    "rss_max_7d_mib": f"max(max_over_time(host_process_memory_rss_bytes{{{J}}}[7d]))/1048576",
    "mem_available_min_7d_mib": f"min(min_over_time(host_memory_available_bytes{{{J}}}[7d]))/1048576",
    "swap_used_max_7d_mib": f"max(max_over_time(host_swap_used_bytes{{{J}}}[7d]))/1048576",
    # 이름은 threads_max_7d지만 live가 아니라 peak 지표다(문서에는 "스레드 peak 최대"로 씀)
    "threads_max_7d": f"max(max_over_time(jvm_threads_peak_threads{{{J}}}[7d])) or max(max_over_time(jvm_threads_peak{{{J}}}[7d]))",
    "hikari_pending_max_7d": f"max(max_over_time(hikaricp_connections_pending{{{J}}}[7d]))",
    "hikari_active_max_7d": f"max(max_over_time(hikaricp_connections_active{{{J}}}[7d]))",
    "nonheap_by_id_now_mib": f"sum by (id)(jvm_memory_committed_bytes{{{J},area=\"nonheap\"}})/1048576",
    "p95_7d_s": f"histogram_quantile(0.95,sum by (le)(increase(http_server_requests_seconds_bucket{{{J},{NA},uri!~\".*/stream.*|.*/events.*\"}}[7d])))",
}


def load_env():
    values = {}
    for line in ENV.read_text().splitlines():
        if "=" in line and not line.strip().startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip().strip('"').strip("'")
    return values


def get(base, auth, path, params):
    url = base.rstrip("/") + path + "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"Authorization": auth})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def main():
    env = load_env()
    base = env["GRAFANA_PROM_URL"]
    token = base64.b64encode(f"{env['GRAFANA_PROM_USER']}:{env['GRAFANA_TOKEN']}".encode()).decode()
    auth = "Basic " + token
    end = int(time.time()) // STEP * STEP
    start = end - DAYS * 86400
    result = {"start": start, "end": end, "step_s": STEP, "range": {}, "instant": {}, "queries": {**RANGE, **INSTANT}}
    for name, q in RANGE.items():
        try:
            data = get(base, auth, "/api/v1/query_range", {"query": q, "start": start, "end": end, "step": STEP})
            series = data.get("data", {}).get("result", [])
            result["range"][name] = [[float(t), float(v)] for t, v in series[0]["values"]] if series else []
        except Exception as e:  # 쿼리 하나 실패해도 나머지는 저장
            result["range"][name] = {"error": type(e).__name__}
    for name, q in INSTANT.items():
        try:
            data = get(base, auth, "/api/v1/query", {"query": q, "time": end})
            result["instant"][name] = [
                {"labels": s.get("metric", {}), "value": float(s["value"][1])} for s in data.get("data", {}).get("result", [])
            ]
        except Exception as e:
            result["instant"][name] = {"error": type(e).__name__}
    OUT.mkdir(parents=True, exist_ok=True)
    with gzip.open(OUT / "grafana-7d.json.gz", "wt", encoding="utf-8") as f:
        f.write(json.dumps(result, ensure_ascii=False, indent=1))
    names = [n for n, v in result["range"].items() if isinstance(v, list) and v]
    times = sorted({t for n in names for t, _ in result["range"][n]})
    index = {n: dict(result["range"][n]) for n in names}
    with (OUT / "grafana-7d.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["unix_time"] + names)
        for t in times:
            w.writerow([int(t)] + [index[n].get(t, "") for n in names])
    empty = [n for n, v in result["range"].items() if not (isinstance(v, list) and v)]
    print("저장 완료: 범위 지표", len(names), "개, 빈 지표", empty)
    for n, v in result["instant"].items():
        print(n, v if isinstance(v, dict) else [(x["labels"], round(x["value"], 3)) for x in v][:12])


if __name__ == "__main__":
    main()
