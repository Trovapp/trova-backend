"""앱 컨테이너가 밖으로 나가려 한 연결을 막고 센다(#700). nicolaka/netshoot 이미지에서 network_mode: service:app으로 앱과 같은
네트워크 이름공간에 붙어 돈다(NET_ADMIN·NET_RAW 필요). 앱 이미지와 서비스 코드는 그대로다.

1. 앱 이름공간의 OUTPUT에 방화벽 규칙을 넣는다: 사설·시험 주소(10/8, 172.16/12, 192.168/16, 127/8, 198.51.100/24 가짜 외부 API,
   169.254/16, 224/4)와 이미 맺은 연결의 답은 통과, 나머지는 NFLOG 그룹 5로 기록한 뒤 버린다.
   도커 데스크톱에서는 망의 NAT를 꺼도 바깥으로 나갔다(2026-12-29 확인). 그래서 앱 이름공간 안에서 막는다.
2. tcpdump -i nflog:5로 버린 패킷(목적지·포트)을 /evidence/egress.log에 남긴다.
3. 10초마다 /evidence/egress-summary.json: 버린 패킷 수(iptables 카운터), 목적지별 수, 규칙 상태.
앱이 뜬 뒤 1초 안팎에 붙으므로 그 전 몇 초(앱 기동 초기)는 막지 못한다. 기동 중에는 외부 API를 부르지 않는다.
"""
import json
import os
import re
import subprocess
import threading
import time

OUT = os.environ.get("EGRESS_OUT", "/evidence")
ALLOW = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "198.51.100.0/24", "169.254.0.0/16", "224.0.0.0/4"]
LOG = os.path.join(OUT, "egress.log")


def ipt(*args):
    return subprocess.run(["iptables", *args], capture_output=True, text=True, check=True).stdout


def apply_rules():
    ipt("-N", "T700OUT")
    for n in ALLOW:
        ipt("-A", "T700OUT", "-d", n, "-j", "RETURN")
    ipt("-A", "T700OUT", "-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED", "-j", "RETURN")
    ipt("-A", "T700OUT", "-j", "NFLOG", "--nflog-group", "5", "--nflog-prefix", "t700-egress")
    ipt("-A", "T700OUT", "-j", "DROP")
    ipt("-I", "OUTPUT", "1", "-j", "T700OUT")


def dropped():
    out = ipt("-L", "T700OUT", "-v", "-n", "-x")
    for line in out.splitlines():
        parts = line.split()
        if len(parts) > 2 and parts[2] == "DROP":
            return int(parts[0])
    return None


def by_dst():
    out = {}
    if not os.path.exists(LOG):
        return out
    with open(LOG, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = re.search(r" > ([\d.]+)\.(\d+):", line) or re.search(r" > ([\d.]+): ", line)
            if m:
                key = m.group(1) + (":" + m.group(2) if m.lastindex and m.lastindex >= 2 else "")
                out[key] = out.get(key, 0) + 1
    return out


def main():
    apply_rules()
    log = open(LOG, "a", encoding="utf-8")
    subprocess.Popen(["tcpdump", "-n", "-l", "-tttt", "-i", "nflog:5"], stdout=log, stderr=subprocess.DEVNULL)
    started = time.time()
    print("egress_watch ready: rules applied", flush=True)
    while True:
        snap = {"started": started, "at": time.time(), "egress_attempts": dropped(), "egress_by_dst": by_dst(),
                "rules": ipt("-S", "T700OUT").splitlines()}
        tmp = os.path.join(OUT, "egress-summary.json.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(snap, f, ensure_ascii=False, indent=1)
        os.replace(tmp, os.path.join(OUT, "egress-summary.json"))
        time.sleep(10)


if __name__ == "__main__":
    main()
