"""T89 Windows 쪽 서버 샘플러(표준 라이브러리만). 2초마다 한 줄(JSON)을 <out>/server-samples.jsonl에 쓴다.

한 줄에 담는 것(PRD 6절):
- containers: trova-t89 컨테이너별 CPU %·메모리(docker stats)
- app: 힙 사용·최대, GC 횟수·멈춘 시간 누적(jvm_gc_pause_seconds), 프로세스 CPU, 스레드, Tomcat 바쁜 스레드,
       입장 제한(trova_admission_active·waiting·rejected_total{reason}), 칸·사진 상한(trova_heavy_active·rejected_total{lane}),
       경로별 요청당 SQL 수(trova_db_queries_per_request_count·sum{uri}),
       Hikari 사용 중·대기 중·유휴·최대·획득 시간 누적(count·sum·max), HTTP 요청 수 누적(앱 /actuator/prometheus를 직접 읽음)
- pg: 연결 수(상태별), 잠금 대기 수, pg_stat_statements 총 시간 상위 15개(queryid·calls·total·mean·rows·shared hit/read)
- gate: 관문 누적(Gemini·Google·카카오, Gemini 429 정지 여부). Gemini 정지면 화면에 크게 알린다.
쿼리 원문은 처음 본 queryid만 <out>/pg-queries.jsonl에 한 번 쓴다(값은 $1 같은 자리표시로 바뀐 형태).
멈춤: Ctrl+C. 자기 프로세스만 끝난다(컨테이너는 그대로).

사용: python sampler.py [--out <결과 폴더>] [--interval 2] [--stage <이름>]
     --out을 빼면 마지막 harness.py up의 결과 폴더. 단계 이름은 <out>/stage.txt를 고치면 다음 줄부터 바뀐다(맥 실행 기록과 맞추기용).
"""
import argparse
import json
import os
import re
import subprocess
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

PROJECT = "trova-t89"
APP = "http://127.0.0.1:18080/actuator/prometheus"
GATE = "http://127.0.0.1:19383/status"
STATE = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "trova-t89" / "current.json"
WANT = re.compile(r"^(jvm_memory_used_bytes|jvm_memory_max_bytes|jvm_gc_pause_seconds_(count|sum|max)|jvm_gc_overhead|"
                  r"process_cpu_usage|system_cpu_usage|jvm_threads_live_threads|jvm_threads_states_threads|"
                  r"tomcat_threads_busy_threads|tomcat_threads_current_threads|executor_active_threads|executor_queued_tasks|"
                  r"hikaricp_connections(_active|_idle|_pending|_max|_min|_timeout_total)?|"
                  r"hikaricp_connections_(acquire|usage|creation)_seconds_(count|sum|max)|"
                  r"http_server_requests_seconds_(count|sum)|http_server_requests_active_seconds_active_count|"
                  r"jvm_classes_loaded_classes|process_files_open_files|"
                  # 입장 제한(ADR 0070): 자리 잡은 수·기다리는 수·거절 사유별 누적. T90 S2 503의 사유를 직접 보려고 더했다.
                  r"trova_admission_(active|waiting|max|rejected_total)|"
                  # T93: 503 중 입장 제한 밖(빈 시간 추천 칸·사진 상한) 거절과 경로별 요청당 SQL 수. lat31 회차에서 503 1,408건 중
                  # queue_full로 잡힌 949건 밖의 사유와, 경로마다 DB를 몇 번 부르는지를 직접 보려고 더했다.
                  r"trova_heavy_(active|rejected_total)|trova_db_queries_per_request_(count|sum))\b")
PG_SQL = """
select json_build_object(
 'conn', (select json_object_agg(coalesce(state, 'none'), c) from (select state, count(*) c from pg_stat_activity
          where datname = 'loadtest' group by state) s),
 'lock_waits', (select count(*) from pg_stat_activity where wait_event_type = 'Lock'),
 'xact', (select json_build_object('commit', xact_commit, 'rollback', xact_rollback, 'blks_read', blks_read, 'blks_hit', blks_hit,
          'tup_returned', tup_returned, 'tup_fetched', tup_fetched) from pg_stat_database where datname = 'loadtest'),
 'top', (select json_agg(t) from (select queryid::text as id, calls, round(total_exec_time::numeric, 1) as total_ms,
          round(mean_exec_time::numeric, 3) as mean_ms, rows, shared_blks_hit as hit, shared_blks_read as read
          from pg_stat_statements where dbid = (select oid from pg_database where datname = 'loadtest')
          order by total_exec_time desc limit 15) t))
"""
def query_text_sql(ids):
    """psql -c는 변수 치환을 하지 않으므로 queryid(숫자만 확인)를 그대로 넣는다."""
    safe = [i for i in ids if re.fullmatch(r"-?\d{1,20}", i)]
    return ("select json_agg(json_build_object('id', queryid::text, 'query', left(query, 2000))) from pg_stat_statements "
            f"where queryid in ({','.join(safe) or 'null'})")


def fetch(url, timeout=1.5):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.read().decode("utf-8", "replace")
    except Exception:
        return None


def app_metrics():
    text = fetch(APP)
    if text is None:
        return None
    out = {}
    for line in text.splitlines():
        if line.startswith("#") or not WANT.match(line):
            continue
        name_labels, _, value = line.rpartition(" ")
        if "http_server_requests_seconds" in name_labels and 'uri="/actuator' in name_labels:
            continue
        try:
            out[name_labels.replace('application="trova-backend",', "").replace(',application="trova-backend"', "")] = float(value)
        except ValueError:
            pass
    return out


def docker_stats():
    r = subprocess.run(["docker", "stats", "--no-stream", "--no-trunc", "--format", "{{json .}}"],
                       capture_output=True, text=True, timeout=10)
    rows = {}
    for line in r.stdout.splitlines():
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if not d.get("Name", "").startswith(PROJECT + "-"):
            continue
        rows[d["Name"][len(PROJECT) + 1:]] = {"cpu": d.get("CPUPerc"), "mem": d.get("MemUsage"), "mem_pct": d.get("MemPerc"),
                                              "pids": d.get("PIDs")}
    return rows


def psql(sql):
    r = subprocess.run(["docker", "exec", f"{PROJECT}-db-1", "psql", "-U", "loadtest", "-d", "loadtest",
                        "-X", "-At", "-c", sql], capture_output=True, text=True, encoding="utf-8", timeout=10)
    if r.returncode != 0:
        return None
    try:
        return json.loads(r.stdout.strip() or "null")
    except ValueError:
        return None


def gate():
    text = fetch(GATE)
    try:
        return json.loads(text) if text else None
    except ValueError:
        return None


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--out", default="")
    p.add_argument("--interval", type=float, default=2.0)
    p.add_argument("--stage", default="idle")
    a = p.parse_args()
    out = Path(a.out) if a.out else Path(json.loads(STATE.read_text(encoding="utf-8"))["out"])
    out.mkdir(parents=True, exist_ok=True)
    stage_file = out / "stage.txt"
    if not stage_file.exists():
        stage_file.write_text(a.stage, encoding="utf-8")
    seen = set()
    warned = False
    pool = ThreadPoolExecutor(max_workers=4)
    print(f"sampler: {out / 'server-samples.jsonl'}에 {a.interval}초마다 기록. Ctrl+C로 멈춤", flush=True)
    with open(out / "server-samples.jsonl", "a", encoding="utf-8") as f, open(out / "pg-queries.jsonl", "a", encoding="utf-8") as q:
        while True:
            t0 = time.time()
            jobs = {"containers": pool.submit(docker_stats), "app": pool.submit(app_metrics), "pg": pool.submit(psql, PG_SQL),
                    "gate": pool.submit(gate)}
            row = {"t": round(t0, 3), "stage": stage_file.read_text(encoding="utf-8").strip()}
            for k, fut in jobs.items():
                try:
                    row[k] = fut.result(timeout=max(1.0, a.interval * 4))
                except Exception as e:
                    row[k] = {"error": type(e).__name__}
            row["took_s"] = round(time.time() - t0, 2)
            f.write(json.dumps(row, ensure_ascii=False) + "\n")
            f.flush()
            top = (row.get("pg") or {}).get("top") or [] if isinstance(row.get("pg"), dict) else []
            new = [t["id"] for t in top if t.get("id") not in seen]
            if new:
                texts = psql(query_text_sql(new)) or []
                for t in texts:
                    q.write(json.dumps(t, ensure_ascii=False) + "\n")
                    seen.add(t["id"])
                q.flush()
            g = row.get("gate") or {}
            if isinstance(g, dict) and g.get("gemini_stopped") and not warned:
                warned = True
                print("!!! Gemini 429: 관문이 Gemini를 멈췄다. 분석 부하를 멈추고 매니저에게 알린다 !!!", flush=True)
            time.sleep(max(0.0, a.interval - (time.time() - t0)))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("sampler: 멈춤", flush=True)
