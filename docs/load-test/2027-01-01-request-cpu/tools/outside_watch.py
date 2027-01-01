"""앱 컨테이너 밖에서 앱 CPU·메모리·스레드 CPU를 읽는 기록기(#739). 표준 라이브러리만.

지난 시험은 2초마다 `docker exec`로 앱 컨테이너 안에서 sh·cat·grep을 돌려 읽었다(#733 cgroup CPU, #710 RSS).
그 프로세스가 앱 cgroup에 들어가 앱 CPU 0.35를 나눠 썼다(150명 앱 CPU의 12.5~13%, #737 6.2절).
이 기록기는 앱과 다른 컨테이너(다른 CPU 묶음)에서 호스트 PID 이름공간(--pid=host)과 읽기 전용 cgroup(/hostcg)으로 같은 값을 읽는다.
앱 cgroup 안에서는 아무것도 돌지 않는다. 파일 모양은 지난 도구와 같아 지난 분석 함수를 그대로 쓴다.

  python outside_watch.py <앱 컨테이너 전체 ID>     request_run.py가 docker run으로 띄운다. /out에 쓴다. /out/STOP이 생기면 끝난다.

- cpu.jsonl(2초): t, usage_usec, nr_throttled, throttled_usec, memory_current(앱 cgroup 전체)
- rss.jsonl(2초): t, VmRSS, VmHWM, Threads(자바 프로세스, kB)
- threads.jsonl(10초): 첫 줄 {clk_tck, pid}, 그 뒤 {t, p:[utime, stime], th:[[tid, 이름, utime, stime], ...]}(#737 cpu_run과 같은 모양)
"""
import json
import os
import sys
import time

CG_ROOT = "/hostcg"
OUT = os.environ.get("WATCH_OUT", "/out")
CPU_EVERY, THREAD_EVERY = 2.0, 10.0


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def cgroup_dir(cid):
    for d in (f"{CG_ROOT}/docker/{cid}", f"{CG_ROOT}/system.slice/docker-{cid}.scope"):
        if os.path.isdir(d):
            return d
    raise SystemExit(f"앱 cgroup을 찾지 못함: {cid[:12]}")


def java_pid(cg):
    for p in read(f"{cg}/cgroup.procs").split():
        if read(f"/proc/{p}/comm").strip() == "java":
            return p
    return None


def parse_stat(line):
    a, b = line.index("("), line.rindex(")")
    rest = line[b + 2:].split()
    return int(line[:a].strip()), line[a + 1:b], int(rest[11]), int(rest[12])


def main():
    cid = sys.argv[1]
    cg = cgroup_dir(cid)
    os.makedirs(OUT, exist_ok=True)
    tck = os.sysconf("SC_CLK_TCK")
    pid, head_pid = None, None
    next_thr = 0.0
    with open(f"{OUT}/cpu.jsonl", "a", encoding="utf-8") as fc, open(f"{OUT}/rss.jsonl", "a", encoding="utf-8") as fr, \
            open(f"{OUT}/threads.jsonl", "a", encoding="utf-8") as ft:
        while not os.path.exists(f"{OUT}/STOP"):
            t0 = time.time()
            if not os.path.isdir(cg):
                break
            row = {"t": round(t0, 2)}
            for line in read(f"{cg}/cpu.stat").splitlines():
                k, _, v = line.partition(" ")
                if k in ("usage_usec", "nr_throttled", "throttled_usec") and v.strip().isdigit():
                    row[k] = int(v)
            mc = read(f"{cg}/memory.current").strip()
            if mc.isdigit():
                row["memory_current"] = int(mc)
            fc.write(json.dumps(row) + "\n")
            fc.flush()
            if pid is None or not os.path.exists(f"/proc/{pid}"):
                pid = java_pid(cg)
            if pid:
                r = {"t": round(time.time(), 1)}
                for line in read(f"/proc/{pid}/status").splitlines():
                    key, _, val = line.partition(":")
                    if key in ("VmRSS", "VmHWM", "Threads"):
                        parts = val.split()
                        r[key] = int(parts[0]) if parts and parts[0].isdigit() else val.strip()
                fr.write(json.dumps(r) + "\n")
                fr.flush()
                if t0 >= next_thr:
                    next_thr = t0 + THREAD_EVERY
                    if pid != head_pid:
                        ft.write(json.dumps({"clk_tck": tck, "pid": pid}) + "\n")
                        head_pid = pid
                    rows = []
                    try:
                        tids = sorted(os.listdir(f"/proc/{pid}/task"), key=int)
                    except OSError:
                        tids = []
                    for line in [read(f"/proc/{pid}/stat")] + [read(f"/proc/{pid}/task/{x}/stat") for x in tids]:
                        try:
                            rows.append(parse_stat(line))
                        except (ValueError, IndexError):
                            continue
                    if rows:
                        ft.write(json.dumps({"t": round(time.time(), 2), "p": [rows[0][2], rows[0][3]],
                                             "th": [[x[0], x[1], x[2], x[3]] for x in rows[1:]]}, ensure_ascii=False) + "\n")
                        ft.flush()
            time.sleep(max(0.0, CPU_EVERY - (time.time() - t0)))


if __name__ == "__main__":
    main()
