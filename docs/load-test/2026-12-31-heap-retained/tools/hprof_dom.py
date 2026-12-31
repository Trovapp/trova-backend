"""힙 덤프(HPROF 1.0.2)를 읽어 지배 트리·유지 크기·붙잡는 곳 묶음을 JSON으로 남긴다(#710). 표준 라이브러리와 numpy만.

  python hprof_dom.py --hprof <heap.hprof> --histo <histo.txt> --out <summary.json>

- 노드: 가상 뿌리(0), 클래스, 객체(인스턴스·배열). 간선: 인스턴스 참조 필드, 객체 배열 원소, 클래스의 정적 필드·부모 클래스·로더.
  인스턴스·객체 배열 → 자기 클래스, 클래스 로더 → 그 로더가 정의한 클래스 간선도 넣는다(JVM은 로더 자료(CLD)로 클래스를 붙잡는데
  HPROF에는 그 간선이 없다. 숨은 클래스처럼 로더의 classes 목록에 없는 클래스도 닿게 한다). 부트스트랩 로더 클래스는 뿌리로 본다.
- 크기: 같은 시점 jcmd GC.class_histogram의 종류별 평균(인스턴스), 배열은 길이로(압축 참조: 헤더 16 + 원소, 8바이트 맞춤).
- 지배 트리: Lengauer-Tarjan(경로 압축). 유지 크기 = 지배 트리 아래 얕은 크기 합.
- 묶음: 지배 트리에서 위로 올라가며 처음 만나는 이름 있는 주인. 스레드, 정적 필드, Spring 빈, 알려진 주인 종류, 클래스 로더, GC 뿌리 종류.
  문자열 내용은 스레드 이름(숫자는 #로)과 빈 이름만 읽는다. 나머지 문자열 내용은 남기지 않는다.
"""
import argparse
import json
import mmap
import re
import struct
import sys
import time
from array import array
from collections import defaultdict
from pathlib import Path

import numpy as np

BASIC = {2: 0, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}  # 2(객체)는 id 크기로 채운다
PRIM_NAME = {4: "boolean[]", 5: "char[]", 6: "float[]", 7: "double[]", 8: "byte[]", 9: "short[]", 10: "int[]", 11: "long[]"}
HEAP_SIZE = {2: 4, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}  # 힙 안 크기(압축 참조 4바이트)
ROOT_NAMES = {0xFF: "unknown", 0x01: "jni-global", 0x02: "jni-local", 0x03: "java-frame", 0x04: "native-stack", 0x05: "sticky-class",
              0x06: "thread-block", 0x07: "monitor", 0x08: "thread-object"}

# 알려진 주인 종류(클래스 이름 → 묶음 이름). 이 종류(또는 그 하위 클래스)의 객체를 만나면 그 아래를 이 이름으로 묶는다.
# 이름 끝의 @는 "그 객체를 붙잡은 바깥 주인"을 덧붙인다는 뜻이다(캐시가 여러 개라 어느 것인지 가르려고).
KNOWN = {
    "org.apache.tomcat.util.net.NioEndpoint$NioSocketWrapper": "Tomcat 연결(NioSocketWrapper)",
    # 요청 처리기 한 벌(처리기, coyote·catalina 요청·응답, 입출력 버퍼)은 서로 가리켜 한 주인이 지배하지 못한다. 한 이름으로 묶는다.
    "org.apache.coyote.http11.Http11Processor": "Tomcat 요청 처리기",
    "org.apache.coyote.Request": "Tomcat 요청 처리기",
    "org.apache.coyote.Response": "Tomcat 요청 처리기",
    "org.apache.coyote.http11.Http11InputBuffer": "Tomcat 요청 처리기",
    "org.apache.coyote.http11.Http11OutputBuffer": "Tomcat 요청 처리기",
    "org.apache.catalina.connector.Request": "Tomcat 요청 처리기",
    "org.apache.catalina.connector.Response": "Tomcat 요청 처리기",
    "org.apache.catalina.connector.InputBuffer": "Tomcat 요청 처리기",
    "org.apache.catalina.connector.OutputBuffer": "Tomcat 요청 처리기",
    "com.github.benmanes.caffeine.cache.BoundedLocalCache": "Caffeine 캐시@",
    "com.github.benmanes.caffeine.cache.UnboundedLocalCache": "Caffeine 캐시@",
    "org.hibernate.stat.internal.StatisticsImpl": "Hibernate 통계(StatisticsImpl)",
    "org.hibernate.query.internal.QueryInterpretationCacheStandardImpl": "Hibernate 쿼리 해석 캐시",
    "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter": "SSE(SseEmitter)",
    "org.apache.catalina.core.AsyncContextImpl": "Tomcat 비동기 요청(AsyncContextImpl)",
    "org.hibernate.engine.internal.StatefulPersistenceContext": "Hibernate 영속성 컨텍스트",
    "com.zaxxer.hikari.pool.PoolEntry": "Hikari 연결(PoolEntry)",
    "org.postgresql.jdbc.PgConnection": "Postgres 연결(PgConnection)",
    "io.micrometer.core.instrument.MeterRegistry": "Micrometer 레지스트리@",
    "java.lang.ClassLoader": "클래스 로더",
    "org.springframework.beans.factory.support.DefaultListableBeanFactory": "Spring 빈 공장(이름 있는 빈 밖)",
    "org.hibernate.internal.SessionFactoryImpl": "Hibernate SessionFactory",
    "org.hibernate.boot.internal.MetadataImpl": "Hibernate 메타모델(MetadataImpl)",
    "org.hibernate.persister.entity.AbstractEntityPersister": "Hibernate 엔티티 영속기",
    "io.micrometer.prometheusmetrics.MicrometerCollector": "Micrometer 레지스트리",
}


def align8(n):
    return (n + 7) & ~7


def norm_thread(name):
    return re.sub(r"\d+", "#", name or "?")


def read_histo(path):
    """jcmd GC.class_histogram → {클래스 이름: (개수, 바이트)}. 배열 이름은 HPROF 쪽 이름과 맞춘다."""
    out = {}
    total = 0
    if not path or not Path(path).exists():
        return out, 0
    for line in Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
        m = re.match(r"\s*\d+:\s+(\d+)\s+(\d+)\s+(\S+)", line)
        if m:
            n, b, name = int(m.group(1)), int(m.group(2)), m.group(3)
            out[jvm_to_name(name)] = (n, b)
        m = re.match(r"Total\s+(\d+)\s+(\d+)", line.strip())
        if m:
            total = int(m.group(2))
    return out, total


def jvm_to_name(sig):
    """'[B' → byte[], '[Ljava.lang.Object;' → java.lang.Object[], 'java/lang/String' → java.lang.String."""
    sig = sig.replace("/", ".")
    dims = 0
    while sig.startswith("["):
        dims += 1
        sig = sig[1:]
    if dims == 0:
        return sig
    prim = {"B": "byte", "C": "char", "Z": "boolean", "S": "short", "I": "int", "J": "long", "F": "float", "D": "double"}
    if sig.startswith("L") and sig.endswith(";"):
        base = sig[1:-1]
    else:
        base = prim.get(sig, sig)
    return base + "[]" * dims


class Heap:
    def __init__(self, path):
        self.f = open(path, "rb")
        self.buf = mmap.mmap(self.f.fileno(), 0, access=mmap.ACCESS_READ)
        b = self.buf
        end = b.find(b"\0")
        self.version = b[:end].decode()
        self.idsize = struct.unpack_from(">I", b, end + 1)[0]
        self.pos0 = end + 1 + 4 + 8
        self.strings = {}
        self.class_names = {}  # class id → name
        self.classes = {}  # class id → dict
        self.roots = []  # (id, kind, thread_serial)
        self.thread_obj = {}  # thread serial → thread object id
        # 객체 표
        self.ids = array("q")
        self.kind = array("b")  # 0 인스턴스, 1 객체 배열, 2 기본형 배열, 3 클래스
        self.cls = array("q")  # 인스턴스: 클래스 id, 객체 배열: 배열 클래스 id, 기본형 배열: -type, 클래스: 자기 id
        self.off = array("q")  # 데이터 시작 위치
        self.length = array("q")  # 배열 길이 또는 인스턴스 바이트 수
        self.e_src = array("q")  # 간선: 객체 표 순번
        self.e_dst = array("q")  # 간선: 대상 id
        self.static_refs = []  # (클래스 id, 필드 이름, 대상 id)
        self.loader_classes = []  # (로더 id, 클래스 id). 로더 0은 부트스트랩
        self.class_serial = {}  # 클래스 일련번호 → 클래스 id
        self.frames = {}  # 프레임 id → (클래스 일련번호, 메서드 이름)
        self.traces = {}  # 스레드 일련번호 → [프레임 id](맨 위부터)

    def rid(self, pos):
        return struct.unpack_from(">Q" if self.idsize == 8 else ">I", self.buf, pos)[0]

    def parse(self):
        b, pos, n = self.buf, self.pos0, len(self.buf)
        while pos < n:
            tag = b[pos]
            ln = struct.unpack_from(">I", b, pos + 5)[0]
            body = pos + 9
            if tag == 0x01:
                sid = self.rid(body)
                self.strings[sid] = b[body + self.idsize: body + ln].decode("utf-8", "replace")
            elif tag == 0x02:
                cid = self.rid(body + 4)
                nid = self.rid(body + 8 + self.idsize)
                self.class_names[cid] = self.strings.get(nid, "?")
                self.class_serial[struct.unpack_from(">I", b, body)[0]] = cid
            elif tag == 0x04:
                self.frames[self.rid(body)] = (struct.unpack_from(">I", b, body + 4 * self.idsize)[0],
                                               self.strings.get(self.rid(body + self.idsize), "?"))
            elif tag == 0x05:
                _ser, tser, nfr = struct.unpack_from(">III", b, body)
                self.traces[tser] = [self.rid(body + 12 + k * self.idsize) for k in range(nfr)]
            elif tag in (0x0C, 0x1C):
                self.parse_heap(body, body + ln)
            pos = body + ln
        self.finish_classes()

    def parse_heap(self, pos, end):
        b, I = self.buf, self.idsize
        rid = self.rid
        ids, kind, cls, off, length = self.ids, self.kind, self.cls, self.off, self.length
        while pos < end:
            st = b[pos]
            pos += 1
            if st == 0xFF or st == 0x05 or st == 0x07:
                self.roots.append((rid(pos), ROOT_NAMES[st], -1))
                pos += I
            elif st == 0x01:
                self.roots.append((rid(pos), ROOT_NAMES[st], -1))
                pos += 2 * I
            elif st in (0x02, 0x03):
                self.roots.append((rid(pos), ROOT_NAMES[st], struct.unpack_from(">I", b, pos + I)[0]))
                pos += I + 8
            elif st in (0x04, 0x06):
                self.roots.append((rid(pos), ROOT_NAMES[st], struct.unpack_from(">I", b, pos + I)[0]))
                pos += I + 4
            elif st == 0x08:
                oid = rid(pos)
                ser = struct.unpack_from(">I", b, pos + I)[0]
                self.thread_obj[ser] = oid
                self.roots.append((oid, ROOT_NAMES[st], ser))
                pos += I + 8
            elif st == 0x20:
                cid = rid(pos)
                p = pos + I + 4
                sup, loader = rid(p), rid(p + I)
                p += 6 * I
                inst_size = struct.unpack_from(">I", b, p)[0]
                p += 4
                ncp = struct.unpack_from(">H", b, p)[0]
                p += 2
                for _ in range(ncp):
                    t = b[p + 2]
                    p += 3 + (I if t == 2 else BASIC[t])
                nst = struct.unpack_from(">H", b, p)[0]
                p += 2
                statics = []
                for _ in range(nst):
                    nm, t = rid(p), b[p + I]
                    p += I + 1
                    if t == 2:
                        v = rid(p)
                        if v:
                            statics.append((self.strings.get(nm, "?"), v))
                        p += I
                    else:
                        p += BASIC[t]
                nf = struct.unpack_from(">H", b, p)[0]
                p += 2
                fields = []
                for _ in range(nf):
                    fields.append((self.strings.get(rid(p), "?"), b[p + I]))
                    p += I + 1
                self.classes[cid] = {"super": sup, "loader": loader, "inst_size": inst_size, "fields": fields}
                idx = len(ids)
                ids.append(cid)
                kind.append(3)
                cls.append(cid)
                off.append(pos)
                length.append(0)
                for nm, v in statics:
                    self.e_src.append(idx)
                    self.e_dst.append(v)
                    self.static_refs.append((cid, nm, v))
                for v in (sup, loader):
                    if v:
                        self.e_src.append(idx)
                        self.e_dst.append(v)
                self.loader_classes.append((loader, cid))
                pos = p
            elif st == 0x21:
                oid = rid(pos)
                cid = rid(pos + I + 4)
                nb = struct.unpack_from(">I", b, pos + 2 * I + 4)[0]
                data = pos + 2 * I + 8
                ids.append(oid)
                kind.append(0)
                cls.append(cid)
                off.append(data)
                length.append(nb)
                pos = data + nb
            elif st == 0x22:
                oid = rid(pos)
                cnt = struct.unpack_from(">I", b, pos + I + 4)[0]
                acid = rid(pos + I + 8)
                data = pos + 2 * I + 8
                idx = len(ids)
                ids.append(oid)
                kind.append(1)
                cls.append(acid)
                off.append(data)
                length.append(cnt)
                if cnt:
                    arr = np.frombuffer(b, dtype=">u8" if I == 8 else ">u4", count=cnt, offset=data)
                    arr = arr[arr != 0]
                    if len(arr):
                        self.e_src.extend([idx] * len(arr))
                        self.e_dst.extend(arr.astype(np.int64).tolist())
                pos = data + cnt * I
            elif st == 0x23:
                oid = rid(pos)
                cnt = struct.unpack_from(">I", b, pos + I + 4)[0]
                t = b[pos + I + 8]
                data = pos + I + 9
                ids.append(oid)
                kind.append(2)
                cls.append(-t)
                off.append(data)
                length.append(cnt)
                pos = data + cnt * BASIC[t]
            else:
                raise SystemExit(f"모르는 하위 기록 0x{st:02x} 위치 {pos - 1}")

    def finish_classes(self):
        """클래스마다 인스턴스 데이터 안 참조 필드 위치(자기 필드 다음 부모 필드 순서)와 계산 크기."""
        I = self.idsize
        for cid, c in self.classes.items():
            layout, p, heap_bytes, k = [], 0, 0, cid
            while k and k in self.classes:
                for nm, t in self.classes[k]["fields"]:
                    layout.append((nm, t, p))
                    p += I if t == 2 else BASIC[t]
                    heap_bytes += HEAP_SIZE[t]
                k = self.classes[k]["super"]
            c["layout"] = layout
            c["ref_offsets"] = [o for _nm, t, o in layout if t == 2]
            c["calc_size"] = align8(12 + heap_bytes)
            c["name"] = jvm_to_name(self.class_names.get(cid, "?"))

    def instance_edges(self):
        """인스턴스의 참조 필드 간선. 클래스마다 묶어 numpy로 읽는다."""
        I = self.idsize
        kind = np.frombuffer(self.kind, dtype=np.int8)
        cls = np.frombuffer(self.cls, dtype=np.int64)
        off = np.frombuffer(self.off, dtype=np.int64)
        inst = np.nonzero(kind == 0)[0]
        order = inst[np.argsort(cls[inst], kind="stable")]
        cvals = cls[order]
        cuts = np.flatnonzero(np.diff(cvals)) + 1
        starts = np.concatenate(([0], cuts))
        ends = np.concatenate((cuts, [len(order)]))
        src_parts, dst_parts = [], []
        raw = np.frombuffer(self.buf, dtype=np.uint8)
        for s, e in zip(starts, ends):
            c = self.classes.get(int(cvals[s]))
            if not c or not c["ref_offsets"]:
                continue
            idxs = order[s:e]
            for ro in c["ref_offsets"]:
                pos = off[idxs] + ro
                # 큰 끝(big-endian) id를 바이트로 모아 정수로
                bytes_ = raw[pos[:, None] + np.arange(I)[None, :]]
                vals = np.zeros(len(idxs), dtype=np.uint64)
                for j in range(I):
                    vals = (vals << np.uint64(8)) | bytes_[:, j].astype(np.uint64)
                nz = vals != 0
                src_parts.append(idxs[nz])
                dst_parts.append(vals[nz].astype(np.int64))
        # 인스턴스·객체 배열 → 자기 클래스
        withcls = np.nonzero((kind == 0) | (kind == 1))[0]
        src_parts.append(withcls)
        dst_parts.append(cls[withcls])
        return (np.concatenate(src_parts) if src_parts else np.zeros(0, np.int64),
                np.concatenate(dst_parts) if dst_parts else np.zeros(0, np.int64))

    # 필요할 때만 읽는 것들
    def fields_of(self, idx):
        """인스턴스 하나의 필드 {이름: 값}(참조는 id). 같은 이름이면 하위 클래스 필드가 이긴다."""
        cid = self.cls[idx]
        c = self.classes.get(cid)
        if not c:
            return {}
        out = {}
        base, I = self.off[idx], self.idsize
        for nm, t, o in c["layout"]:
            if nm in out:
                continue
            p = base + o
            if t == 2:
                out[nm] = self.rid(p)
            elif t in (4, 8):
                out[nm] = self.buf[p]
            elif t == 10:
                out[nm] = struct.unpack_from(">i", self.buf, p)[0]
            elif t == 11:
                out[nm] = struct.unpack_from(">q", self.buf, p)[0]
        return out


def build(h, histo):
    t0 = time.time()
    N = len(h.ids) + 1  # 0 = 가상 뿌리
    ids = np.frombuffer(h.ids, dtype=np.int64)
    order = np.argsort(ids, kind="stable")
    sorted_ids = ids[order]

    def to_idx(arr):
        arr = np.asarray(arr, dtype=np.int64)
        pos = np.searchsorted(sorted_ids, arr)
        pos = np.clip(pos, 0, len(sorted_ids) - 1)
        ok = sorted_ids[pos] == arr
        return np.where(ok, order[pos] + 1, -1)

    isrc, idst = h.instance_edges()
    src = np.concatenate([np.frombuffer(h.e_src, dtype=np.int64), isrc]) + 1
    dst = to_idx(np.concatenate([np.frombuffer(h.e_dst, dtype=np.int64), idst]))
    keep = dst > 0
    src, dst = src[keep], dst[keep]
    lsrc = to_idx([l for l, _c in h.loader_classes if l])
    ldst = to_idx([c for l, c in h.loader_classes if l])
    ok = (lsrc > 0) & (ldst > 0)
    src, dst = np.concatenate([src, lsrc[ok]]), np.concatenate([dst, ldst[ok]])
    for l, c in h.loader_classes:
        if not l:
            h.roots.append((c, "boot-class", -1))
    root_ids = to_idx([r[0] for r in h.roots])
    rset = np.unique(root_ids[root_ids > 0])
    src = np.concatenate([np.zeros(len(rset), np.int64), src])
    dst = np.concatenate([rset, dst])
    # 앞쪽(succ) CSR
    o = np.argsort(src, kind="stable")
    s_src, s_dst = src[o], dst[o]
    succ_ptr = np.zeros(N + 1, np.int64)
    np.add.at(succ_ptr, s_src + 1, 1)
    succ_ptr = np.cumsum(succ_ptr)
    print(f"  간선 {len(src):,}개, 노드 {N:,}개 ({time.time() - t0:.1f}초)", file=sys.stderr)

    # 깊이 우선 순서(반복)
    sp, sd = succ_ptr.tolist(), s_dst.tolist()
    dfn = [-1] * N
    vertex, parent = [], []
    stack = [(0, -1)]
    while stack:
        v, p = stack.pop()
        if dfn[v] >= 0:
            continue
        dfn[v] = len(vertex)
        vertex.append(v)
        parent.append(dfn[p] if p >= 0 else -1)
        for k in range(sp[v + 1] - 1, sp[v] - 1, -1):
            w = sd[k]
            if dfn[w] < 0:
                stack.append((w, v))
    n = len(vertex)
    print(f"  닿는 노드 {n:,}개 ({time.time() - t0:.1f}초)", file=sys.stderr)
    # 뒤쪽(pred)을 dfn 공간으로
    dfn_np = np.array(dfn, dtype=np.int64)
    ps, pd = dfn_np[src], dfn_np[dst]
    ok = (ps >= 0) & (pd >= 0)
    ps, pd = ps[ok], pd[ok]
    o = np.argsort(pd, kind="stable")
    ps, pd = ps[o], pd[o]
    pred_ptr = np.zeros(n + 1, np.int64)
    np.add.at(pred_ptr, pd + 1, 1)
    pred_ptr = np.cumsum(pred_ptr).tolist()
    pred = ps.tolist()

    # Lengauer-Tarjan(단순, 경로 압축)
    semi = list(range(n))
    label = list(range(n))
    ancestor = [-1] * n
    idom = [0] * n
    bucket = defaultdict(list)

    def evaluate(v):
        if ancestor[v] < 0:
            return v
        path = []
        u = v
        while ancestor[ancestor[u]] >= 0:
            path.append(u)
            u = ancestor[u]
        for x in reversed(path):
            a = ancestor[x]
            if semi[label[a]] < semi[label[x]]:
                label[x] = label[a]
            ancestor[x] = ancestor[a]
        return label[v]

    for w in range(n - 1, 0, -1):
        for k in range(pred_ptr[w], pred_ptr[w + 1]):
            u = evaluate(pred[k])
            if semi[u] < semi[w]:
                semi[w] = semi[u]
        bucket[semi[w]].append(w)
        p = parent[w]
        ancestor[w] = p
        for v in bucket.pop(p, ()):
            u = evaluate(v)
            idom[v] = u if semi[u] < semi[v] else p
    for w in range(1, n):
        if idom[w] != semi[w]:
            idom[w] = idom[idom[w]]
    idom[0] = -1
    print(f"  지배 트리 ({time.time() - t0:.1f}초)", file=sys.stderr)
    return vertex, idom, pred_ptr, pred


def shallow_sizes(h, vertex, histo):
    """dfn 순서 얕은 크기와 종류 이름."""
    avg = {k: v[1] / v[0] for k, v in histo.items() if v[0]}
    size, names = [], []
    I = h.idsize
    cache = {}
    for v in vertex:
        if v == 0:
            size.append(0)
            names.append("<뿌리>")
            continue
        i = v - 1
        k, c = h.kind[i], h.cls[i]
        if k == 0:
            info = cache.get(c)
            if info is None:
                cc = h.classes.get(c)
                nm = cc["name"] if cc else "?"
                info = (nm, int(round(avg.get(nm, cc["calc_size"] if cc else 16))))
                cache[c] = info
            names.append(info[0])
            size.append(info[1])
        elif k == 1:
            nm = jvm_to_name(h.class_names.get(c, "[Ljava/lang/Object;"))
            names.append(nm)
            size.append(align8(16 + 4 * h.length[i]))
        elif k == 2:
            t = -c
            names.append(PRIM_NAME[t])
            size.append(align8(16 + HEAP_SIZE[t] * h.length[i]))
        else:
            names.append("java.lang.Class")
            size.append(int(round(avg.get("java.lang.Class", 96))))
    return size, names


def java_string(h, sid, id2idx):
    """String 객체 id → 내용(스레드·빈 이름에만 쓴다)."""
    i = id2idx.get(sid)
    if i is None:
        return None
    f = h.fields_of(i)
    vi = id2idx.get(f.get("value"))
    if vi is None or h.kind[vi] != 2:
        return None
    raw = bytes(h.buf[h.off[vi]: h.off[vi] + h.length[vi] * HEAP_SIZE[-h.cls[vi]]])
    try:
        return raw.decode("utf-16-be") if f.get("coder") == 1 else raw.decode("latin-1")
    except Exception:  # noqa: BLE001
        return None


def thread_activity(h, ser):
    """스레드 스택으로 하는 일을 가른다(요청 스레드 지역 변수를 나눠 보려고)."""
    st = " ".join(f"{h.class_names.get(h.class_serial.get(cs), '?')}.{m}" for cs, m in (h.frames.get(f, (0, "?")) for f in h.traces.get(ser, [])))
    st = st.replace("/", ".")
    if "ApiAdmissionFilter.acquire" in st:
        return "입장 대기"
    if "PrometheusScrapeEndpoint" in st:
        return "/actuator/prometheus 응답 만들기"
    if "TaskQueue.poll" in st or "TaskQueue.take" in st:
        return "쉼"
    return "실행 중"


def name_holders(h, vertex, idom, names, id2idx):
    """dfn → 묶음 이름(이 노드가 이름 있는 주인일 때)."""
    dfn_of = {v: d for d, v in enumerate(vertex)}
    lab = {}

    def d_of_id(oid):
        i = id2idx.get(oid)
        return dfn_of.get(i + 1) if i is not None else None

    # 스레드
    for ser, oid in h.thread_obj.items():
        d = d_of_id(oid)
        if d is None:
            continue
        nm = java_string(h, h.fields_of(id2idx[oid]).get("name"), id2idx)
        lab[d] = f"스레드 {norm_thread(nm)}"
    thread_name_by_serial = {ser: lab.get(d_of_id(oid), "스레드 ?") for ser, oid in h.thread_obj.items()}
    # 정적 필드(클래스가 바로 지배할 때)
    for cid, fname, tid in h.static_refs:
        d, dc = d_of_id(tid), d_of_id(cid)
        if d is not None and dc is not None and idom[d] == dc:
            lab[d] = f"정적 {h.classes[cid]['name']}.{fname}"
    # Spring 빈: DefaultListableBeanFactory.singletonObjects의 값
    for i in range(len(h.ids)):
        if h.kind[i] != 0:
            continue
        c = h.classes.get(h.cls[i])
        if not c or c["name"] != "org.springframework.beans.factory.support.DefaultListableBeanFactory":
            continue
        m = id2idx.get(h.fields_of(i).get("singletonObjects"))
        if m is None:
            continue
        tab = id2idx.get(h.fields_of(m).get("table"))
        if tab is None or h.kind[tab] != 1:
            continue
        base, I = h.off[tab], h.idsize
        for j in range(h.length[tab]):
            node = h.rid(base + j * I)
            while node:
                ni = id2idx.get(node)
                if ni is None:
                    break
                nf = h.fields_of(ni)
                key = java_string(h, nf.get("key"), id2idx)
                d = d_of_id(nf.get("val"))
                if d is not None and key and d not in lab:
                    lab[d] = f"빈 {re.sub(r'#[0-9a-f]+$', '', key)}"
                node = nf.get("next")
    # 알려진 종류(부모 클래스 사슬로), 클래스 자체
    known_of = {}

    def known(cid):
        if cid in known_of:
            return known_of[cid]
        k, hit = cid, None
        while k and k in h.classes:
            nm = h.classes[k]["name"]
            if nm in KNOWN:
                hit = KNOWN[nm] if not KNOWN[nm].startswith("클래스 로더") else f"클래스 로더 {h.classes[cid]['name']}"
                break
            k = h.classes[k]["super"]
        known_of[cid] = hit
        return hit

    for d, v in enumerate(vertex):
        if d in lab or v == 0:
            continue
        k = h.kind[v - 1]
        if k == 0:
            hit = known(h.cls[v - 1])
            if hit:
                lab[d] = hit
        elif k == 3:
            lab[d] = f"클래스 {h.classes[h.cls[v - 1]]['name']}"
    # GC 뿌리이고 가상 뿌리가 바로 지배하는데 이름이 없으면 뿌리 종류(스택 지역 변수는 그 스레드)
    for oid, rk, ser in h.roots:
        d = d_of_id(oid)
        if d is None or d in lab or idom[d] != 0:
            continue
        if rk in ("java-frame", "jni-local", "native-stack", "thread-block") and ser in thread_name_by_serial:
            lab[d] = f"{thread_name_by_serial[ser]} 지역 변수({thread_activity(h, ser)})"
        else:
            lab[d] = f"GC 뿌리 {rk}"
    return lab


UNREACH = "클래스 객체 필드와 문자열 표(덤프에 간선 없음)"


def summarize(h, vertex, idom, size, names, lab, histo_total, top_n=40, un=None, preds=None):
    """un: (얕은 크기, 이름) 목록. HPROF는 java.lang.Class 객체 자신의 필드(이름, 리플렉션·애너테이션 캐시)와
    문자열 표(intern)를 간선으로 내지 않아 그 아래 객체는 뿌리에서 닿지 않는다. 덤프는 살아 있는 객체만 담으므로 이것도 살아 있다.
    UNREACH 한 묶음으로 센다."""
    n = len(vertex)
    ret = list(size)
    for w in range(n - 1, 0, -1):
        ret[idom[w]] += ret[w]
    def assign(over):
        owner = [None] * n
        for w in range(1, n):
            x = over.get(w) or lab.get(w)
            if x and x.endswith("@"):
                x = f"{x[:-1]} ← {owner[idom[w]] or names[idom[w]]}"
            owner[w] = x or owner[idom[w]] or f"이름 없음: {names[w]}"  # 꼭대기까지 이름이 없으면 꼭대기 객체의 종류
        return owner

    owner = assign({})
    # 꼭대기(가상 뿌리가 바로 지배)인데 이름이 없는 객체: 여러 곳이 함께 가리켜 한 주인이 지배하지 못한 것이다.
    # 가리키는 쪽의 묶음이 하나면 그 묶음으로, 둘·셋이면 "공유: A + B"로 이름 붙인다(넷 이상이면 그대로 둔다).
    over = {}
    if preds:
        pp, pr = preds
        for w in range(1, n):
            if idom[w] != 0 or lab.get(w):
                continue
            got = set()
            for k in range(pp[w], pp[w + 1]):
                o = owner[pr[k]]
                if o and not o.startswith("이름 없음") and not o.startswith("클래스 "):
                    got.add(o)
                if len(got) > 3:
                    break
            if len(got) == 1:
                over[w] = next(iter(got))
            elif 2 <= len(got) <= 3:
                over[w] = "공유: " + " + ".join(sorted(got))
        owner = assign(over)
    groups = defaultdict(lambda: {"bytes": 0, "objects": 0, "classes": defaultdict(int)})
    for w in range(1, n):
        g = groups[owner[w]]
        g["bytes"] += size[w]
        g["objects"] += 1
        g["classes"][names[w]] += size[w]
    if un:
        g = groups[UNREACH]
        for b, nm in un:
            g["bytes"] += b
            g["objects"] += 1
            g["classes"][nm] += b
    total = sum(size) + (sum(b for b, _ in un) if un else 0)
    out_groups = []
    for k, g in sorted(groups.items(), key=lambda kv: -kv[1]["bytes"]):
        top = sorted(g["classes"].items(), key=lambda kv: -kv[1])[:6]
        out_groups.append({"group": k, "bytes": g["bytes"], "objects": g["objects"], "top_classes": [[c, b] for c, b in top]})
    # 종류별 합(얕은)
    by_class = defaultdict(lambda: [0, 0])
    for w in range(1, n):
        by_class[names[w]][0] += 1
        by_class[names[w]][1] += size[w]
    # 큰 지배자(유지 0.25MiB 이상), 지배 사슬
    big = [w for w in range(1, n) if ret[w] >= 262144]
    big.sort(key=lambda w: -ret[w])
    doms = []
    for w in big[:top_n]:
        chain, u = [], idom[w]
        while u > 0 and len(chain) < 8:
            chain.append(lab.get(u) or names[u])
            u = idom[u]
        doms.append({"class": names[w], "retained": ret[w], "label": lab.get(w), "owner": owner[w], "dominator_chain": chain})
    if un:
        for b, nm in un:
            by_class[nm][0] += 1
            by_class[nm][1] += b
    return {"total_bytes": total, "histo_total_bytes": histo_total, "reachable_nodes": n - 1, "all_nodes": len(h.ids),
            "unreachable_bytes": sum(b for b, _ in un) if un else 0,
            "groups": out_groups, "by_class": sorted([[c, v[0], v[1]] for c, v in by_class.items()], key=lambda x: -x[2])[:200],
            "dominators": doms}


def main():
    for f in (sys.stdout, sys.stderr):  # 윈도우 기본 인코딩(cp949)에서 print가 죽지 않게
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    p = argparse.ArgumentParser()
    p.add_argument("--hprof", required=True)
    p.add_argument("--histo")
    p.add_argument("--out", required=True)
    a = p.parse_args()
    t0 = time.time()
    histo, htotal = read_histo(a.histo)
    h = Heap(a.hprof)
    h.parse()
    print(f"  읽기: 객체 {len(h.ids):,}개, 클래스 {len(h.classes):,}개, 뿌리 {len(h.roots):,}개 ({time.time() - t0:.1f}초)", file=sys.stderr)
    vertex, idom, pred_ptr, pred = build(h, histo)
    size, names = shallow_sizes(h, vertex, histo)
    id2idx = {oid: i for i, oid in enumerate(h.ids)}
    lab = name_holders(h, vertex, idom, names, id2idx)
    seen = np.zeros(len(h.ids) + 1, bool)
    seen[vertex] = True
    un_nodes = (np.nonzero(~seen[1:])[0] + 1).tolist()
    usize, unames = shallow_sizes(h, un_nodes, histo)
    s = summarize(h, vertex, idom, size, names, lab, htotal, un=list(zip(usize, unames)), preds=(pred_ptr, pred))
    s["source"] = {"hprof_bytes": len(h.buf), "id_size": h.idsize, "version": h.version, "seconds": round(time.time() - t0, 1)}
    Path(a.out).write_text(json.dumps(s, ensure_ascii=False, indent=1), encoding="utf-8")
    mib = 1048576
    print(f"살아 있는 힙(덤프 얕은 합) {s['total_bytes'] / mib:.1f}MiB, 히스토그램 {htotal / mib:.1f}MiB, {time.time() - t0:.0f}초")
    for g in s["groups"][:25]:
        print(f"  {g['bytes'] / mib:7.2f}MiB  {g['group']}")


if __name__ == "__main__":
    main()
