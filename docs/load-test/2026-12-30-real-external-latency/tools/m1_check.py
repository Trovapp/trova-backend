"""M1(#712): 가짜 외부 API만 띄워 호출 종류마다 2,000번 부르고 p50·p95·실패 비율을 운영 기록 표와 견준다. 표준 라이브러리만.

  python m1_check.py [--n 2000] [--seed 712] [--threads 200] [--out ../results/m1]

- fake_real.py를 이 기기에서 평문 포트(127.0.0.1 18711, 제어 18712)로 띄운다. TLS·도커·앱은 쓰지 않는다. 바깥으로 보내는 요청은 없다.
- HTTP로 부르는 종류는 보낸 순간부터 응답을 다 받을 때까지 잰다(클라이언트 쪽). 스레드마다 연결을 다시 쓴다(새 연결마다 이 기기에서 약 13ms가 더해졌다).
- collect·filter는 앱이 아니라 가짜 영상 분석이 쓰므로 제어 포트 GET /__draw로 2,000번 받아 정해진 지연과 상태를 센다(기다리지 않음).
  place-embedding(한 문장)은 지금 코드가 부르지 않아 같은 방법으로 분포만 본다.
- 영상 분석 한 번 시간(나머지 + collect + filter + 다시 시도)은 fake_pipeline_real.simulate를 기다리지 않는 모드로 2,000번 돌린 값이다.
판정(재기 전에 고정, README 3절): 기록 50건 이상인 호출의 p50·p95가 표와 10% 안, 실패 비율이 정한 값과 1%p 안.
기록 50건 미만은 같은 숫자를 적되 추정이라 판정에 넣지 않는다.
"""
import argparse
import http.client
import json
import math
import os
import subprocess
import sys
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import latency_table as lt  # noqa: E402
import fake_pipeline_real as fpr  # noqa: E402

PORT, CONTROL = 18711, 18712
G = "generativelanguage.googleapis.com"


def gen(text, tools=None):
    body = {"contents": [{"role": "user", "parts": [{"text": text}]}]}
    if tools:
        body["tools"] = [{"functionDeclarations": [{"name": t} for t in tools]}]
    return body


GEN = "/v1beta/models/m1:generateContent"
HTTP_KINDS = {
    "gemini place-embedding-batch": (G, "POST", "/v1beta/models/m1:batchEmbedContents", {"requests": [{}]}),
    "gemini conversation-query-embedding": (G, "POST", "/v1beta/models/m1:embedContent", {}),
    "gemini trip-plan.draft": (G, "POST", GEN, gen("일정 초안을 짜는 도구. 2일짜리 일정 초안\n- id=1 | 합성")),
    "gemini select_place_match": (G, "POST", GEN, gen('선택 대상 목록: [{"index": 0, "candidates": [1]}]')),
    "gemini conversation-turn": (G, "POST", GEN, gen("조용한 카페", ["find_alternatives"])),
    "gemini recommendation-explanation": (G, "POST", GEN, gen("왜 이 후보를 추천하는지 20자 내외")),
    "gemini tag_places": (G, "POST", GEN, gen('태깅 대상 목록: [{"index": 0}]')),
    "gemini verify_places": (G, "POST", GEN, gen('검증 대상 목록: [{"index": 0}]')),
    "gemini summarize_reviews": (G, "POST", GEN, gen("리뷰 목록: [] highlights")),
    "gemini generate_itinerary": (G, "POST", GEN, gen('장소 목록: [{"id": 1}] dayNumber')),
    "gemini place-photo-pick": (G, "POST", GEN, gen("이 장소를 알아볼 수 있는 사진만 고른다")),
    "google nearby-search-alternative": ("places.googleapis.com", "POST", "/v1/places:searchNearby", {}),
    "google text-search-hours": ("places.googleapis.com", "POST", "/v1/places:searchText", {"textQuery": "합성"}),
    "google place-details": ("places.googleapis.com", "GET", "/v1/places/m1-place", None),
    "kakao keyword_search": ("dapi.kakao.com", "GET", "/v2/local/search/keyword.json?query=a", None),
    "kakao keyword_search_near": ("dapi.kakao.com", "GET", "/v2/local/search/keyword.json?query=a&x=127&y=37&radius=500", None),
    "kakao address_search": ("dapi.kakao.com", "GET", "/v2/local/search/address.json?query=a", None),
    "kakao image-search": ("dapi.kakao.com", "GET", "/v2/search/image?query=a&size=1", None),
}
DRAW_KINDS = ["gemini extract_places.collect", "gemini extract_places.filter", "gemini place-embedding"]


def pct(v, p):
    s = sorted(v)
    return s[min(len(s) - 1, max(0, int(math.ceil(p * len(s))) - 1))]


_local = threading.local()


def one(host, method, path, body):
    """스레드마다 연결 하나를 다시 쓴다(앱도 연결을 다시 쓴다). 새 연결을 맺는 시간을 빼려는 것이다."""
    c = getattr(_local, "conn", None)
    if c is None:
        c = _local.conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=300)
    data = None if body is None else json.dumps(body).encode()
    headers = {"Host": host}
    if data is not None:
        headers["Content-Type"] = "application/json"
    t0 = time.perf_counter()
    try:
        c.request(method, path, body=data, headers=headers)
        r = c.getresponse()
        r.read()
    except (http.client.HTTPException, OSError):
        c.close()
        _local.conn = None
        raise
    return (time.perf_counter() - t0) * 1000, r.status


def control(path):
    c = http.client.HTTPConnection("127.0.0.1", CONTROL, timeout=30)
    c.request("GET", path)
    r = c.getresponse()
    out = json.loads(r.read())
    c.close()
    return out


def judge(kind, p50, p95, fail_pct):
    row = lt.TABLE[kind]
    t50, t95 = row[3], row[6]
    want_fail = 100 * lt.failure_rate(kind)
    d50, d95 = 100 * (p50 - t50) / t50, 100 * (p95 - t95) / t95
    ok = abs(d50) <= 10 and abs(d95) <= 10 and abs(fail_pct - want_fail) <= 1
    return {"records": row[0], "table_p50": t50, "table_p95": t95, "p50": round(p50), "p95": round(p95),
            "diff_p50_pct": round(d50, 1), "diff_p95_pct": round(d95, 1), "fail_pct": round(fail_pct, 2),
            "want_fail_pct": round(want_fail, 2), "estimated": lt.estimated(kind),
            "verdict": "추정(판정 밖)" if lt.estimated(kind) else ("통과" if ok else "실패")}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=2000)
    ap.add_argument("--seed", default="712")
    ap.add_argument("--threads", type=int, default=200)
    ap.add_argument("--out", default=str(HERE.parent / "results" / "m1"))
    ap.add_argument("--only", default="", help="도구 확인용: 이름에 이 글자가 든 종류만(결과로 쓰지 않음)")
    a = ap.parse_args()
    repo_docs = HERE.parents[1]
    env = dict(os.environ, FAKE_MODE="real", FAKE_SEED=str(a.seed), FAKE_PLAIN_PORTS=str(PORT), FAKE_CONTROL_PORT=str(CONTROL),
               ALL_DIR=str(repo_docs / "2026-12-30-all-features" / "tools"),
               T88_DIR=str(repo_docs.parent / "memory-diet" / "00-baseline" / "reproduce"), FAKE_IMAGE_KIB="40")
    env.pop("FAKE_CERT", None)
    proc = subprocess.Popen([sys.executable, "-u", str(HERE / "fake_real.py")], env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    try:
        line = proc.stdout.readline()
        if "fake_real ready" not in line:
            raise SystemExit("가짜 서버가 뜨지 않음: " + line)
        time.sleep(0.5)
        results = {}
        started = time.time()
        for kind, (host, method, path, body) in HTTP_KINDS.items():
            if a.only not in kind:
                continue
            t0 = time.time()
            with ThreadPoolExecutor(a.threads) as ex:
                rows = list(ex.map(lambda _: one(host, method, path, body), range(a.n)))
            ms = [m for m, _ in rows]
            fails = sum(1 for _, st in rows if st != 200)
            results[kind] = judge(kind, pct(ms, .5), pct(ms, .95), 100.0 * fails / len(rows))
            results[kind].update({"how": "HTTP", "statuses": {str(s): sum(1 for _, x in rows if x == s) for s in sorted({x for _, x in rows})},
                                  "wall_s": round(time.time() - t0, 1)})
            print(kind, json.dumps(results[kind], ensure_ascii=False), flush=True)
        for kind in [k for k in DRAW_KINDS if a.only in k]:
            rows = [control("/__draw?" + urllib.parse.urlencode({"kind": kind})) for _ in range(a.n)]
            ms = [r["ms"] for r in rows]
            fails = sum(1 for r in rows if r["status"] != 200)
            results[kind] = judge(kind, pct(ms, .5), pct(ms, .95), 100.0 * fails / len(rows))
            results[kind]["how"] = "/__draw(기다리지 않음)"
            if kind == "gemini place-embedding":
                results[kind]["note"] = "지금 코드가 부르지 않음"
            print(kind, json.dumps(results[kind], ensure_ascii=False), flush=True)
        stats = control("/__real")
        # 영상 분석 한 번(기다리지 않는 흉내). 덧씌우기 없음. 씨앗과 주소로 정해진다.
        sims = [fpr.simulate("https://www.youtube.com/shorts/m1-%05d" % i, a.seed, dry=True, overlay={}) for i in range(a.n)]
        secs = [s for _, s, _ in sims]
        analysis = {"n": a.n, "p10_s": round(pct(secs, .10), 1), "p50_s": round(pct(secs, .5), 1), "p90_s": round(pct(secs, .9), 1),
                    "p95_s": round(pct(secs, .95), 1), "p99_s": round(pct(secs, .99), 1), "max_s": round(max(secs), 1),
                    "fail_pct": round(100.0 * sum(1 for ok, _, _ in sims if not ok) / a.n, 2),
                    "with_retry_pct": round(100.0 * sum(1 for _, _, st in sims if any(x["attempt"] > 1 for x in st)) / a.n, 1),
                    "other_ms": round(lt.analysis_other_ms()), "fixed_before_s": 25}
        print("analysis", json.dumps(analysis), flush=True)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    report = {"n": a.n, "seed": a.seed, "threads": a.threads, "took_s": round(time.time() - started), "kinds": results,
              "analysis": analysis, "server_counts": {k: v["n"] for k, v in stats["kinds"].items()},
              "no_record_fixed_ms": lt.NO_RECORD_FIXED_MS}
    out.with_suffix(".json").write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")
    lines = ["# M1 가짜 외부 API 분포 확인", "",
             f"호출 종류마다 {a.n}번, 씨앗 {a.seed}, 동시 {a.threads}. `python tools/m1_check.py`로 다시 만든다. 걸린 시간 {report['took_s']}초.", "",
             "| 호출 | 기록 건수 | 표 p50 | 뽑은 p50 | 차이 % | 표 p95 | 뽑은 p95 | 차이 % | 정한 실패 % | 뽑은 실패 % | 잰 방법 | 판정 |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for k, r in results.items():
        lines.append(f"| {k} | {r['records']} | {r['table_p50']} | {r['p50']} | {r['diff_p50_pct']} | {r['table_p95']} | {r['p95']} | "
                     f"{r['diff_p95_pct']} | {r['want_fail_pct']} | {r['fail_pct']} | {r['how']} | {r['verdict']}"
                     + (f" ({r['note']})" if r.get("note") else "") + " |")
    passed = [r for r in results.values() if r["verdict"] == "통과"]
    judged = [r for r in results.values() if not r["estimated"]]
    lines += ["", f"판정: 기록 50건 이상 {len(judged)}종 중 통과 {len(passed)}종.", "",
              "## 영상 분석 한 번(추정)", "",
              f"나머지 고정 {analysis['other_ms']}ms + collect + filter(다시 시도 포함). 2,000번 흉내: p10 {analysis['p10_s']}초, "
              f"p50 {analysis['p50_s']}초, p90 {analysis['p90_s']}초, p95 {analysis['p95_s']}초, p99 {analysis['p99_s']}초, 최대 {analysis['max_s']}초, "
              f"다시 시도가 있었던 분석 {analysis['with_retry_pct']}%, 실패 {analysis['fail_pct']}%. 지난 시험은 늘 25초.", "",
              "## 기록 없는 호출(추정, 지난 시험의 고정값 그대로)", "",
              "| 호출 | 지연 ms |", "|---|---|"] + [f"| {k} | {v} |" for k, v in lt.NO_RECORD_FIXED_MS.items()]
    out.with_suffix(".md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
