"""운영 전/후 측정 구간의 경로별 지표를 Grafana Cloud(Prometheus) API로 뽑는다(조회만).

사용: python3 query_window.py <라벨> <시작 epoch초> <끝 epoch초> [--names]
- 인증은 ~/.trova-grafana.env(GRAFANA_PROM_URL, GRAFANA_PROM_USER, GRAFANA_TOKEN)에서 읽는다. 값은 출력·저장하지 않는다.
- 결과는 이 파일 옆 <라벨>.json으로 쓴다(질의식과 응답 값만, 주소·계정 없음).
- --names: 측정 전에 쓸 지표 이름이 있는지만 확인하고 끝낸다.
"""
import base64
import json
import sys
import urllib.parse
import urllib.request
from pathlib import Path

ENV = Path.home() / ".trova-grafana.env"
OUT_DIR = Path(__file__).resolve().parent
J = 'job="trova-prod"'
URIS = {
    "gap": "/api/trips/{tripId}/days/{day}/gap-recommendations",
    "alternatives": "/api/trip-places/{id}/alternatives",
}


def load_env():
    values = {}
    for line in ENV.read_text().splitlines():
        if "=" in line and not line.strip().startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip().strip('"').strip("'")
    return values


def query(base, auth, q, at=None):
    params = {"query": q} if at is None else {"query": q, "time": at}
    url = base.rstrip("/") + "/api/v1/query?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"Authorization": auth})
    with urllib.request.urlopen(req, timeout=60) as r:
        body = json.load(r)
    return body.get("data", {}).get("result", [])


def scalar(result):
    if not result:
        return None
    v = float(result[0]["value"][1])
    return None if v != v else v  # NaN -> None


def queries_for(uri, window):
    u = f'{J},uri="{uri}"'
    ok = f'{u},status="200"'
    return {
        "count_200": f"sum(increase(http_server_requests_seconds_count{{{ok}}}[{window}]))",
        "count_all": f"sum(increase(http_server_requests_seconds_count{{{u}}}[{window}]))",
        "count_by_status": f"sum by (status)(increase(http_server_requests_seconds_count{{{u}}}[{window}]))",
        "mean_ms_200": f"1000*sum(increase(http_server_requests_seconds_sum{{{ok}}}[{window}]))/sum(increase(http_server_requests_seconds_count{{{ok}}}[{window}]))",
        "p50_ms_200": f"1000*histogram_quantile(0.50,sum by (le)(increase(http_server_requests_seconds_bucket{{{ok}}}[{window}])))",
        "p95_ms_200": f"1000*histogram_quantile(0.95,sum by (le)(increase(http_server_requests_seconds_bucket{{{ok}}}[{window}])))",
        "max_ms_200": f"1000*max(max_over_time(http_server_requests_seconds_max{{{ok}}}[{window}]))",
        "sql_per_request": f"sum(increase(trova_db_queries_per_request_sum{{{u}}}[{window}]))/sum(increase(trova_db_queries_per_request_count{{{u}}}[{window}]))",
        "sql_requests": f"sum(increase(trova_db_queries_per_request_count{{{u}}}[{window}]))",
        "sql_max": f"max(max_over_time(trova_db_queries_per_request_max{{{u}}}[{window}]))",
    }


def main():
    env = load_env()
    base = env["GRAFANA_PROM_URL"]
    auth = "Basic " + base64.b64encode(f"{env['GRAFANA_PROM_USER']}:{env['GRAFANA_TOKEN']}".encode()).decode()
    if "--names" in sys.argv:
        names = query(base, auth, f'count by (__name__)({{{J},__name__=~"trova_db_queries.*|http_server_requests_seconds_(count|bucket|sum|max)"}})')
        print(sorted(r["metric"]["__name__"] for r in names))
        uris = query(base, auth, f'count by (uri)(http_server_requests_seconds_count{{{J},uri=~".*(gap-recommendations|alternatives).*"}})')
        print(sorted(r["metric"].get("uri", "") for r in uris))
        return
    label, start, end = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    window = f"{end - start}s"
    out = {"label": label, "start": start, "end": end, "window": window, "paths": {}}
    for key, uri in URIS.items():
        qs = queries_for(uri, window)
        row = {"uri": uri, "queries": qs, "values": {}}
        for name, q in qs.items():
            res = query(base, auth, q, end)
            if name == "count_by_status":
                row["values"][name] = {r["metric"].get("status", ""): round(float(r["value"][1]), 2) for r in res}
            else:
                v = scalar(res)
                row["values"][name] = None if v is None else round(v, 2)
        out["paths"][key] = row
    path = OUT_DIR / f"{label}.json"
    path.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({k: v["values"] for k, v in out["paths"].items()}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
