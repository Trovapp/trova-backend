"""운영 사용 비율을 읽어 1단계 '진짜 사람 같은 부하'의 근거로 저장한다(T55). 읽기 전용, 표준 라이브러리만.

1) Grafana Cloud(Prometheus): 최근 7일·14일 uri·method별 요청 수, 평균 응답 시간, 5분 단위 최대 초당 요청, 시간대별 요청 수.
2) PostHog(HogQL): 최근 30일 기능 이벤트별 횟수, 하루 사용자 수, 사용자 하루 이벤트 수, 이벤트 다음 이벤트(순서) 집계.

- 키는 ~/.trova-grafana.env, ~/.trova-posthog.env에서 읽고 출력·저장하지 않는다.
- 사람을 가리킬 수 있는 값(distinct_id 등)은 저장하지 않는다. 모든 PostHog 결과는 집계값이다.
- 저장: docs/memory-diet/01-jvm-flags/raw/prod/usage-mix.json (쿼리 원문 포함). 쿼리 하나가 실패해도 나머지는 저장한다.
- 실행: python3 docs/memory-diet/01-jvm-flags/reproduce/prod_usage_mix.py   (약 1분)
"""
import base64
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE.parent / "raw" / "prod" / "usage-mix.json"
J = 'job="trova-prod"'
NA = 'uri!~"/actuator.*"'
CNT = f"http_server_requests_seconds_count{{{J},{NA}}}"
SUM = f"http_server_requests_seconds_sum{{{J},{NA}}}"

PROM_INSTANT = {
    "by_uri_method_7d": f"sum by (method,uri)(increase({CNT}[7d]))",
    "by_uri_method_14d": f"sum by (method,uri)(increase({CNT}[14d]))",
    "seconds_sum_by_uri_7d": f"sum by (method,uri)(increase({SUM}[7d]))",
    "status_by_uri_7d": f"sum by (method,uri,status)(increase({CNT}[7d])) > 0",
    "requests_7d": f"sum(increase({CNT}[7d]))",
    "peak_rps_5m_7d": f"max_over_time(sum(rate({CNT}[5m]))[7d:5m])",
    "avg_rps_7d": f"sum(rate({CNT}[7d]))",
    "p95_by_uri_7d_s": f"histogram_quantile(0.95, sum by (le,uri)(increase(http_server_requests_seconds_bucket{{{J},{NA}}}[7d])))",
}
PROM_RANGE = {  # 1시간 단위 7일: 가장 붐빈 시간대
    "requests_per_hour_7d": f"sum(increase({CNT}[1h]))",
}

DAYS = 30
HOGQL = {
    "event_counts_30d": f"select event, count() as n, uniq(distinct_id) as users from events where timestamp > now() - interval {DAYS} day group by event order by n desc",
    "daily_users_30d": f"select toDate(timestamp) as d, uniq(distinct_id) as users, count() as n from events where timestamp > now() - interval {DAYS} day group by d order by d",
    "events_per_user_day_30d": (
        "select count() as user_days, avg(c) as avg_events, quantile(0.5)(c) as p50, quantile(0.9)(c) as p90, max(c) as max_events from ("
        f" select distinct_id, toDate(timestamp) as d, count() as c from events where timestamp > now() - interval {DAYS} day"
        " and not startsWith(event, '$') group by distinct_id, d)"),
    "next_event_pairs_30d": (
        "select event, next_event, count() as n from ("
        " select event, leadInFrame(event) over (partition by distinct_id order by timestamp rows between current row and 1 following) as next_event"
        f" from events where timestamp > now() - interval {DAYS} day and not startsWith(event, '$'))"
        " group by event, next_event order by n desc limit 200"),
}


def load_env(path):
    values = {}
    p = Path.home() / path
    if not p.exists():
        return values
    for line in p.read_text().splitlines():
        if "=" in line and not line.strip().startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip().strip('"').strip("'")
    return values


def http_json(url, headers, body=None, timeout=90):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, headers={**headers, **({"Content-Type": "application/json"} if data else {})})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


def grafana(result):
    env = load_env(".trova-grafana.env")
    if not env.get("GRAFANA_PROM_URL"):
        result["grafana_error"] = "~/.trova-grafana.env 없음"
        return
    base = env["GRAFANA_PROM_URL"].rstrip("/")
    auth = {"Authorization": "Basic " + base64.b64encode(f"{env['GRAFANA_PROM_USER']}:{env['GRAFANA_TOKEN']}".encode()).decode()}
    end = int(time.time()) // 3600 * 3600
    result["grafana_end"] = end
    out = {}
    for name, q in PROM_INSTANT.items():
        try:
            d = http_json(base + "/api/v1/query?" + urllib.parse.urlencode({"query": q, "time": end}), auth)
            out[name] = [{"labels": s.get("metric", {}), "value": float(s["value"][1])} for s in d.get("data", {}).get("result", [])]
        except Exception as e:  # 하나 실패해도 계속
            out[name] = {"error": f"{type(e).__name__}: {str(e)[:200]}"}
    for name, q in PROM_RANGE.items():
        try:
            d = http_json(base + "/api/v1/query_range?" + urllib.parse.urlencode(
                {"query": q, "start": end - 7 * 86400, "end": end, "step": 3600}), auth)
            series = d.get("data", {}).get("result", [])
            out[name] = [[int(float(t)), float(v)] for t, v in series[0]["values"]] if series else []
        except Exception as e:
            out[name] = {"error": f"{type(e).__name__}: {str(e)[:200]}"}
    result["grafana"] = out


def posthog(result):
    env = load_env(".trova-posthog.env")
    key, pid, host = env.get("POSTHOG_PERSONAL_API_KEY"), env.get("POSTHOG_PROJECT_ID"), env.get("POSTHOG_HOST", "https://eu.posthog.com")
    if not key or not pid:
        result["posthog_error"] = "~/.trova-posthog.env 키 없음"
        return
    host = host.rstrip("/").replace(".i.posthog.com", ".posthog.com")
    out = {}
    for name, q in HOGQL.items():
        try:
            d = http_json(f"{host}/api/projects/{pid}/query/", {"Authorization": f"Bearer {key}"},
                          {"query": {"kind": "HogQLQuery", "query": q}})
            out[name] = {"columns": d.get("columns"), "results": d.get("results")}
        except Exception as e:
            body = ""
            if hasattr(e, "read"):
                try:
                    body = e.read().decode()[:300]
                except Exception:
                    body = ""
            out[name] = {"error": f"{type(e).__name__}: {str(e)[:200]} {body}"}
    result["posthog"] = out


def main():
    result = {"saved_at": int(time.time()), "prom_queries": {**PROM_INSTANT, **PROM_RANGE}, "hogql": HOGQL}
    grafana(result)
    posthog(result)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(result, ensure_ascii=False, indent=1))
    g = result.get("grafana", {})
    rows = g.get("by_uri_method_7d")
    if isinstance(rows, list):
        total = sum(r["value"] for r in rows) or 1
        print("Grafana 7일 uri별 상위 25 (요청 수, 비율):")
        for r in sorted(rows, key=lambda r: -r["value"])[:25]:
            print(f"  {r['labels'].get('method')} {r['labels'].get('uri')}: {r['value']:.0f} ({100 * r['value'] / total:.1f}%)")
    else:
        print("Grafana:", result.get("grafana_error") or rows)
    for name, v in result.get("posthog", {}).items():
        print("PostHog", name, "오류" if "error" in v else f"{len(v.get('results') or [])}줄", v.get("error", ""))
    print("저장:", OUT)


if __name__ == "__main__":
    main()
