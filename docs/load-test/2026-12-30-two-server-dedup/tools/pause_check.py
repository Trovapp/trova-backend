"""S2(#718): 분석을 맡은 서버를 임대(60초)보다 오래 멈췄다가(docker pause) 다시 움직인다.

run_dedup.py up --servers 2로 띄운 스택에서 돈다. 회차마다 같은 링크를 두 사용자가 동시에 넣고, 처음 분석을 시작한 서버를
PAUSE초 동안 멈춘 뒤 푼다. 그 사이 다른 서버가 이어받았는지, 돌아온 옛 서버가 결과를 덮거나 대표를 풀었는지를 앱 로그와 DB로 본다.
결과는 raw/<label>/pause.jsonl에 쓴다.

사용: python pause_check.py --rounds 3 --pause 90
"""
import argparse
import json
import time

import run_dedup as rd


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--rounds", type=int, default=3)
    p.add_argument("--pause", type=int, default=90)
    a = p.parse_args()
    tag = "pz" + str(int(time.time()))[-2:]
    for rnd in range(1, a.rounds + 1):
        t0 = time.time()
        url = rd.link(tag, "p", rnd, 0)
        rows = rd.pair("pause", rnd, (81 + 2 * rnd, 82 + 2 * rnd), url, ["app1", "app2"])
        victim = None
        while time.time() - t0 < 120 and victim is None:
            starts = [r for r in rd.runs_since(t0) if r["event"] == "start"]
            victim = starts[0] if starts else None
            time.sleep(0.2)
        if victim is None:
            rd.say("분석이 시작되지 않음")
            continue
        time.sleep(2)
        server = victim["server"]
        rd.compose("pause", server)
        paused_at = time.time()
        rd.say(f"회차 {rnd}: {server} 멈춤(작업 {victim['job']}), {a.pause}초 뒤 풂")
        time.sleep(a.pause)
        rd.compose("unpause", server)
        resumed_at = time.time()
        ok = rd.wait_jobs([r["jobId"] for r in rows], 600)
        time.sleep(15)
        ids = ",".join(str(r["jobId"]) for r in rows if r["jobId"])
        jobs = rd.psql(f"SELECT coalesce(json_agg(j ORDER BY id), '[]') FROM (SELECT id, status, reused_from_job_id "
                       f"FROM processing_jobs WHERE id IN ({ids})) j")
        key = rd.video_key(url)
        results = rd.psql(f"SELECT count(*) FROM video_analysis_results WHERE video_key = '{key}'")
        claims = rd.psql(f"SELECT count(*) FROM video_analysis_claims WHERE video_key = '{key}'")
        waiters = rd.psql(f"SELECT count(*) FROM video_analysis_waiters WHERE video_key = '{key}'")
        runs = [r for r in rd.runs_since(t0) if r["event"] == "start"]
        row = {"round": rnd, "url": url, "paused": server, "victimJob": victim["job"], "pausedAt": paused_at,
               "resumedAt": resumed_at, "allDone": ok, "jobs": json.loads(jobs or "[]"), "resultRows": int(results),
               "claimsLeft": int(claims), "waitersLeft": int(waiters),
               "runs": [{"server": r["server"], "job": r["job"], "at": r["at"]} for r in runs]}
        rd.append("pause.jsonl", row)
        rd.say(f"회차 {rnd} 끝: 모두 끝남 {ok}, 결과 행 {results}, 남은 대표 {claims}, 실행 {[(r['server'], r['job']) for r in runs]}")
        time.sleep(10)


if __name__ == "__main__":
    main()
