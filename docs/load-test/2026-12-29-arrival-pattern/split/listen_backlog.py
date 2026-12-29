"""듣는 소켓의 실제 연결 대기열 크기(backlog)를 읽는다(#703에서 더함, 표준 라이브러리만).

앱 이미지(eclipse-temurin jammy)에는 ss·netstat가 없어 run_local.py의 ss 확인이 늘 빈 값이었다. ss가 Send-Q로 보여 주는 값은
커널 sock_diag(netlink)의 idiag_wqueue(= sk_max_ack_backlog, 즉 min(accept-count, somaxconn))이므로 같은 질의를 파이썬으로 보낸다.
/proc/net/tcp에는 지금 쌓인 수만 있고 최대 크기는 없다.

  docker exec -i <앱 컨테이너> python3 - 8080 < listen_backlog.py
  → 한 줄에 하나: "<주소족> <포트> backlog <최대> queued <지금 쌓인 수>". 찾지 못하면 아무것도 찍지 않는다.
"""
import socket
import struct
import sys

NETLINK_SOCK_DIAG = 4
SOCK_DIAG_BY_FAMILY = 20
NLM_F_REQUEST, NLM_F_DUMP = 0x1, 0x300
NLMSG_DONE, NLMSG_ERROR = 3, 2
TCP_LISTEN = 10


def query(family, port):
    s = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, NETLINK_SOCK_DIAG)
    try:
        # inet_diag_req_v2: family, protocol, ext, pad, states, inet_diag_sockid(sport, dport, src[16], dst[16], if, cookie[2])
        req = struct.pack("=BBBBI", family, socket.IPPROTO_TCP, 0, 0, 1 << TCP_LISTEN)
        req += struct.pack("!HH", 0, 0) + b"\0" * 32 + struct.pack("=I", 0) + struct.pack("=II", 0xFFFFFFFF, 0xFFFFFFFF)
        hdr = struct.pack("=IHHII", 16 + len(req), SOCK_DIAG_BY_FAMILY, NLM_F_REQUEST | NLM_F_DUMP, 1, 0)
        s.send(hdr + req)
        found = []
        while True:
            data = s.recv(65536)
            off = 0
            while off + 16 <= len(data):
                length, typ, _flags, _seq, _pid = struct.unpack_from("=IHHII", data, off)
                if length < 16:
                    return found
                if typ in (NLMSG_DONE, NLMSG_ERROR):
                    return found
                body = data[off + 16:off + length]
                # inet_diag_msg: family, state, timer, retrans, sockid(48바이트), expires, rqueue, wqueue, uid, inode
                fam, state = body[0], body[1]
                sport = struct.unpack_from("!H", body, 4)[0]
                rqueue, wqueue = struct.unpack_from("=II", body, 4 + 48 + 4)
                if state == TCP_LISTEN and sport == port:
                    found.append((fam, sport, wqueue, rqueue))
                off += (length + 3) & ~3
    finally:
        s.close()


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8080
    for family, name in ((socket.AF_INET, "ipv4"), (socket.AF_INET6, "ipv6")):
        for _fam, sport, backlog, queued in query(family, port):
            print("%s %d backlog %d queued %d" % (name, sport, backlog, queued))


if __name__ == "__main__":
    main()
