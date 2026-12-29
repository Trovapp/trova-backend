"""시험 DB의 행 수와 순서 값을 본다(#700, 표준 라이브러리만). 시험 DB(trova-t89-db-1)만 읽는다.

  python verify_db.py --tag before-solo --out <결과>/db-checks.jsonl     한 번 찍기
  python verify_db.py --watch 5 --out <결과>/db-snapshots.jsonl          5초마다 찍기(Ctrl+C). 기능 경계 앞뒤 비교용

순서 값 판정(0이어야 하는 것):
  tp_dup     같은 일정(itinerary) 안 같은 visit_order를 가진 여행 장소 묶음 수
  sp_dup     같은 분석 작업·같은 날 안 같은 order_in_day를 가진 저장 장소 묶음 수(날이 정해진 것만)
  bm_folder  북마크 주인과 폴더 주인이 다른 행 수
  tm_dup     같은 여행·같은 사용자의 멤버 행이 둘 이상인 묶음 수
기록만 하는 것: tp_gap(visit_order가 0..n-1로 이어지지 않는 일정 수, seed 때 0), sp_gap(같은 기준, 저장 장소).
행 수: 아래 TABLES. 쓰기 시험이 만든 수와 지운 수로 기대값을 계산해 analyze_features.py가 비교한다.
"""
import argparse
import json
import subprocess
import sys
import time

DB = ["docker", "exec", "-i", "trova-t89-db-1", "psql", "-U", "loadtest", "-d", "loadtest", "-X", "-q", "-At", "-F", "|"]
TABLES = ["users", "trips", "trip_members", "itineraries", "trip_places", "saved_places", "processing_jobs", "bookmarks",
          "bookmark_folders", "notifications", "places", "trip_share_links", "trip_drafts", "trip_replan_jobs", "expo_push_tokens",
          "push_subscriptions", "share_keys", "user_consents", "analytics_consents", "admin_action_logs", "video_analysis_results"]
CHECKS = {
    "tp_dup": "SELECT count(*) FROM (SELECT itinerary_id, visit_order FROM trip_places GROUP BY 1, 2 HAVING count(*) > 1) x",
    "tp_gap": "SELECT count(*) FROM (SELECT itinerary_id FROM trip_places GROUP BY 1 HAVING max(visit_order) + 1 <> count(*) "
              "OR min(visit_order) <> 0) x",
    "sp_dup": "SELECT count(*) FROM (SELECT processing_job_id, day_number, order_in_day FROM saved_places WHERE day_number IS NOT NULL "
              "AND order_in_day IS NOT NULL GROUP BY 1, 2, 3 HAVING count(*) > 1) x",
    "sp_gap": "SELECT count(*) FROM (SELECT processing_job_id, day_number FROM saved_places WHERE day_number IS NOT NULL "
              "AND order_in_day IS NOT NULL GROUP BY 1, 2 HAVING max(order_in_day) - min(order_in_day) + 1 <> count(*)) x",
    "bm_folder": "SELECT count(*) FROM bookmarks b JOIN bookmark_folders f ON f.id = b.folder_id WHERE f.user_id <> b.user_id",
    "tm_dup": "SELECT count(*) FROM (SELECT trip_id, user_id FROM trip_members GROUP BY 1, 2 HAVING count(*) > 1) x",
}
MUST_ZERO = ("tp_dup", "sp_dup", "bm_folder", "tm_dup")


def snapshot():
    sql = []
    for t in TABLES:
        sql.append(f"SELECT 'n.{t}', CASE WHEN to_regclass('{t}') IS NULL THEN -1 ELSE "
                   f"(xpath('/row/c/text()', query_to_xml('SELECT count(*) AS c FROM {t}', false, true, '')))[1]::text::bigint END;")
    for k, q in CHECKS.items():
        sql.append(f"SELECT 'c.{k}', ({q});")
    r = subprocess.run(DB, input="\n".join(sql), capture_output=True, text=True, encoding="utf-8", timeout=60)
    if r.returncode != 0:
        return {"t": round(time.time(), 1), "error": (r.stderr or "")[-300:]}
    out = {"t": round(time.time(), 1), "rows": {}, "checks": {}}
    for line in r.stdout.splitlines():
        if "|" not in line:
            continue
        k, v = line.split("|", 1)
        kind, name = k.split(".", 1)
        out["rows" if kind == "n" else "checks"][name] = int(v)
    out["order_ok"] = all(out["checks"].get(k, 1) == 0 for k in MUST_ZERO)
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--tag", default="")
    p.add_argument("--out", required=True)
    p.add_argument("--watch", type=float, default=0)
    p.add_argument("--expect", default="", help="(남김) 사람이 읽는 메모")
    a = p.parse_args()
    with open(a.out, "a", encoding="utf-8") as f:
        while True:
            s = snapshot()
            s["tag"] = a.tag
            f.write(json.dumps(s, ensure_ascii=False) + "\n")
            f.flush()
            if not a.watch:
                print(json.dumps(s, ensure_ascii=False))
                if s.get("order_ok") is False:
                    sys.exit(1)
                return
            time.sleep(a.watch)


if __name__ == "__main__":
    main()
