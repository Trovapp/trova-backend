"""가짜 OTLP 지표 수신기(#739). 운영처럼 앱이 60초마다 보내는 지표(OtlpMetricsConfig)를 받아 기록만 하고 200을 돌려준다.
compose.request.yml이 앱과 같은 내부망 컨테이너로 띄운다. 표준 라이브러리만. 바깥으로 아무것도 보내지 않는다.

기록(/out, 회차 폴더의 otlp/):
- pushes.jsonl: 받을 때마다 시각, 바이트, 지표 수, 지표 이름·단위·종류 목록(처음과 이름이 바뀐 때만 전체), 입장 지표(trova.admission.*) 값.
- first.pb.gz, last.pb.gz: 처음과 마지막으로 받은 본문(지표 이름을 다시 셀 때 쓴다).
OTLP protobuf(ExportMetricsServiceRequest)는 라이브러리 없이 필드 번호로만 읽는다.
  ResourceMetrics=1 > ScopeMetrics=2 > Metric=2 { name=1, unit=3, gauge=5, sum=7{dp=1, monotonic=3}, histogram=9, exp_histogram=10, summary=11 }
  NumberDataPoint { attributes=7, as_double=4(fixed64), as_int=6(sfixed64) }, KeyValue { key=1, value=2{string=1, int=3, double=4} }
"""
import gzip
import json
import os
import struct
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

OUT = os.environ.get("SINK_OUT", "/out")
KINDS = {5: "gauge", 7: "sum", 9: "histogram", 10: "exp_histogram", 11: "summary"}
STATE = {"names": None, "n": 0}


def varint(b, i):
    x = s = 0
    while True:
        c = b[i]
        i += 1
        x |= (c & 0x7F) << s
        if c < 0x80:
            return x, i
        s += 7


def fields(b):
    """(필드 번호, 선 종류, 값) 목록. 길이 있는 값은 bytes, fixed64는 8바이트, varint는 정수."""
    i, out = 0, []
    while i < len(b):
        key, i = varint(b, i)
        no, wt = key >> 3, key & 7
        if wt == 0:
            v, i = varint(b, i)
        elif wt == 1:
            v, i = b[i:i + 8], i + 8
        elif wt == 2:
            n, i = varint(b, i)
            v, i = b[i:i + n], i + n
        elif wt == 5:
            v, i = b[i:i + 4], i + 4
        else:
            raise ValueError(f"wire type {wt}")
        out.append((no, wt, v))
    return out


def kv(b):
    key, val = None, None
    for no, _wt, v in fields(b):
        if no == 1:
            key = v.decode("utf-8", "replace")
        elif no == 2:
            for vn, vwt, vv in fields(v):
                if vn == 1:
                    val = vv.decode("utf-8", "replace")
                elif vn == 3:
                    val = vv
                elif vn == 4 and vwt == 1:
                    val = struct.unpack("<d", vv)[0]
    return key, val


def number_points(b):
    pts = []
    for no, _wt, v in fields(b):
        if no != 1:
            continue
        attrs, val = {}, None
        for pn, pwt, pv in fields(v):
            if pn == 7:
                k, x = kv(pv)
                attrs[k] = x
            elif pn == 4 and pwt == 1:
                val = struct.unpack("<d", pv)[0]
            elif pn == 6 and pwt == 1:
                val = struct.unpack("<q", pv)[0]
        pts.append({"a": attrs, "v": val})
    return pts


def parse(body):
    metrics = []
    for rn, _w, rm in fields(body):
        if rn != 1:
            continue
        for sn, _w2, sm in fields(rm):
            if sn != 2:
                continue
            for mn, _w3, m in fields(sm):
                if mn != 2:
                    continue
                name, unit, kind, data, mono = None, "", None, None, None
                for fn, _w4, fv in fields(m):
                    if fn == 1:
                        name = fv.decode("utf-8", "replace")
                    elif fn == 3:
                        unit = fv.decode("utf-8", "replace")
                    elif fn in KINDS:
                        kind, data = KINDS[fn], fv
                        if fn == 7:
                            mono = any(x == 3 and v == 1 for x, _w5, v in fields(fv))
                metrics.append({"name": name, "unit": unit, "kind": kind, "monotonic": mono, "data": data})
    return metrics


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        return

    def do_POST(self):
        t = time.time()
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n)
        body = gzip.decompress(raw) if (self.headers.get("Content-Encoding") or "").lower() == "gzip" else raw
        row = {"t": round(t, 3), "path": self.path, "bytes": len(raw), "plain_bytes": len(body),
               "encoding": self.headers.get("Content-Encoding"), "type": self.headers.get("Content-Type")}
        try:
            ms = parse(body)
            names = sorted({(m["name"], m["unit"], m["kind"], m["monotonic"]) for m in ms})
            row["metrics"] = len(ms)
            row["names_n"] = len(names)
            if names != STATE["names"]:
                row["names"] = [list(x) for x in names]
                STATE["names"] = names
            adm = {}
            for m in ms:
                if m["name"] and m["name"].startswith("trova.admission") and m["kind"] in ("gauge", "sum"):
                    adm[m["name"]] = number_points(m["data"])
            row["admission"] = adm
        except Exception as e:  # noqa: BLE001
            row["parse_error"] = repr(e)
        with open(os.path.join(OUT, "pushes.jsonl"), "a", encoding="utf-8") as f:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")
        STATE["n"] += 1
        with gzip.open(os.path.join(OUT, "last.pb.gz"), "wb") as f:
            f.write(body)
        if STATE["n"] == 1:
            with gzip.open(os.path.join(OUT, "first.pb.gz"), "wb") as f:
                f.write(body)
        self.send_response(200)
        self.send_header("Content-Type", "application/x-protobuf")
        self.send_header("Content-Length", "0")
        self.end_headers()


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 4318
    print(f"otlp sink on {port}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
