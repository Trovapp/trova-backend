"""요청 도착 모양 시험(#698) 그래프. 맥 결과 폴더의 requests-*.csv.gz(원본)에서 1초 창마다 보낸 요청 수·503 수·p95를 세어 SVG로 그린다.
표준 라이브러리만. 그래프마다 "복제 환경" 문구와 원본 파일 이름을 그림 안에 적는다.

  python plot.py --mac <맥 결과 폴더> --out <그림 폴더>
    stress.svg                스트레스 한 번(초당 요청·503·p95, 단계 경계 세로선)
    spike-<경우>.svg          스파이크·몰림 경우(평소 부하가 있으면 평소 부하, 없으면 탐침의 초당 503·p95와 몰림 순간)
"""
import argparse
import csv
import gzip
import math
from pathlib import Path

W, H, PAD_L, PAD_R, PAD_T, PANEL_H, GAP = 760, 0, 64, 20, 46, 120, 34
COLORS = {"sent": "#4C6EF5", "c503": "#E8590C", "p95": "#2B8A3E", "timeout": "#868E96"}


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, max(0, int(math.ceil(p / 100.0 * len(s))) - 1))]


def read(path):
    with gzip.open(path, "rt", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def windows(rows, origin_ms=0):
    win = {}
    for r in rows:
        win.setdefault((int(r["sent_ms"]) - origin_ms) // 1000, []).append(r)
    xs = sorted(win)
    out = []
    for k in xs:
        rs = win[k]
        out.append({"s": k, "sent": len(rs), "c503": sum(1 for r in rs if r["status"] == "503"),
                    "timeout": sum(1 for r in rs if r["status"] == "0"),
                    "p95": pct([int(r["duration_ms"]) for r in rs], 95) or 0})
    return out


def esc(t):
    return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def svg(title, note, series_panels, xs, marks):
    """series_panels: [(이름, 단위, [(키, 색, 값 목록)])]. xs: 초 목록. marks: [(초, 이름)] 세로선."""
    height = PAD_T + len(series_panels) * (PANEL_H + GAP) + 30
    x0, x1 = min(xs), max(xs)
    span = max(1, x1 - x0)
    px = lambda x: PAD_L + (x - x0) / span * (W - PAD_L - PAD_R)
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" font-family="sans-serif" font-size="11">' % (W, height),
           '<rect width="100%" height="100%" fill="white"/>',
           '<text x="%d" y="18" font-size="14" font-weight="bold">%s</text>' % (PAD_L, esc(title)),
           '<text x="%d" y="34" fill="#555">%s</text>' % (PAD_L, esc(note))]
    for i, (name, unit, lines) in enumerate(series_panels):
        top = PAD_T + i * (PANEL_H + GAP) + 10
        vmax = max([v for _, _, vals in lines for v in vals] + [1])
        py = lambda v: top + PANEL_H - v / vmax * PANEL_H
        out.append('<text x="%d" y="%d" font-weight="bold">%s</text>' % (PAD_L, top - 3, esc("%s (%s)" % (name, unit))))
        out.append('<line x1="%d" y1="%d" x2="%d" y2="%d" stroke="#ccc"/>' % (PAD_L, top + PANEL_H, W - PAD_R, top + PANEL_H))
        out.append('<text x="%d" y="%d" text-anchor="end" fill="#555">%s</text>' % (PAD_L - 4, top + 8, int(vmax)))
        out.append('<text x="%d" y="%d" text-anchor="end" fill="#555">0</text>' % (PAD_L - 4, top + PANEL_H))
        for s, label in marks:
            out.append('<line x1="%.1f" y1="%d" x2="%.1f" y2="%d" stroke="#adb5bd" stroke-dasharray="3,3"/>' % (px(s), top, px(s), top + PANEL_H))
            if i == 0:
                out.append('<text x="%.1f" y="%d" fill="#495057">%s</text>' % (px(s) + 2, top + 10, esc(label)))
        for key, color, vals in lines:
            pts = " ".join("%.1f,%.1f" % (px(x), py(v)) for x, v in zip(xs, vals))
            out.append('<polyline fill="none" stroke="%s" stroke-width="1.6" points="%s"/>' % (color, pts))
        lx = W - PAD_R - 160
        for j, (key, color, _) in enumerate(lines):
            out.append('<text x="%d" y="%d" fill="%s">%s</text>' % (lx + j * 70, top - 3, color, esc(key)))
    bottom = PAD_T + len(series_panels) * (PANEL_H + GAP) + 6
    out.append('<text x="%d" y="%d" fill="#555">시각(초)  %d … %d</text>' % (PAD_L, bottom, x0, x1))
    out.append("</svg>")
    return "\n".join(out)


def plot_stress(mac, out):
    path = mac / "requests-stress.csv.gz"
    if not path.exists():
        return None
    rows = [r for r in read(path) if r["kind"] == "req" and r["attempt"] == "1"]
    wins = windows(rows)
    xs = [w["s"] for w in wins]
    stages = sorted({int(r["stage"]) for r in rows})
    starts = {}
    for r in rows:
        k = int(r["stage"])
        starts[k] = min(starts.get(k, 10 ** 12), int(r["sent_ms"]) // 1000)
    marks = [(starts[k], "단계 %d" % k) for k in stages]
    panels = [("보낸 요청", "건/초", [("보냄", COLORS["sent"], [w["sent"] for w in wins])]),
              ("503·응답 없음", "건/초", [("503", COLORS["c503"], [w["c503"] for w in wins]), ("응답 없음", COLORS["timeout"], [w["timeout"] for w in wins])]),
              ("p95", "ms", [("p95", COLORS["p95"], [w["p95"] for w in wins])])]
    note = "복제 환경(운영 크기 구성 A, 가짜 외부 API) 숫자. 운영 성능이 아니다. 원본: %s/%s" % (mac.name, path.name)
    (out / "stress.svg").write_text(svg("스트레스: 고른 도착 1.2R → 1.5R → 2R → 0.5R", note, panels, xs, marks), encoding="utf-8")
    return out / "stress.svg"


def plot_spike(mac, out, path, rename=None):
    rows = read(path)
    label = path.name[len("requests-"):-len(".csv.gz")]
    if rename and label.startswith(rename[0]):
        label = rename[1] + label[len(rename[0]):]
    base = [r for r in rows if r["kind"] == "base"]
    probe = [r for r in rows if r["kind"] == "probe"]
    burst = [r for r in rows if r["kind"] == "req"]
    bg = base or probe
    if not bg:
        return None
    wins = windows(bg)
    xs = [w["s"] for w in wins]
    # 몰림 요청 sent_ms는 몰림 시나리오 출발 기준(= 0초), 평소 부하·탐침은 몰림 출발 기준이라 같은 축이다.
    bw = {w["s"]: w for w in windows(burst)}
    panels = [("보낸 요청(평소 부하 + 몰림)" if base else "보낸 요청(탐침 + 몰림)", "건/초",
               [("평소" if base else "탐침", COLORS["sent"], [w["sent"] for w in wins]),
                ("몰림", "#7048E8", [bw.get(x, {}).get("sent", 0) for x in xs])]),
              ("503", "건/초", [("평소" if base else "탐침", COLORS["c503"], [w["c503"] for w in wins]),
                               ("몰림", "#C2255C", [bw.get(x, {}).get("c503", 0) for x in xs])]),
              ("p95(평소 부하)" if base else "p95(탐침)", "ms", [("p95", COLORS["p95"], [w["p95"] for w in wins])])]
    note = "복제 환경(구성 A, 가짜 외부 API) 숫자. 운영 성능이 아니다. 원본: %s/%s" % (mac.name, path.name)
    name = out / ("spike-%s.svg" % label)
    name.write_text(svg("몰림 %s" % label, note, panels, xs, [(0, "몰림 출발")]), encoding="utf-8")
    return name


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--mac", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--only", nargs="*", help="이 경우 이름표만 그린다(없으면 100ms·500ms 경우 모두)")
    p.add_argument("--rename", help="그림 이름·제목의 이름표 앞부분을 바꾼다. 예: r2-:r3-(원본 파일 이름은 그대로 적힘)")
    a = p.parse_args()
    rename = tuple(a.rename.split(":", 1)) if a.rename else None
    mac, out = Path(a.mac), Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    made = [plot_stress(mac, out)]
    for path in sorted(mac.glob("requests-*.csv.gz")):
        label = path.name[len("requests-"):-len(".csv.gz")]
        if a.only is not None and label not in a.only:
            continue
        if "-w100" in path.name or "-w500" in path.name:
            made.append(plot_spike(mac, out, path, rename))
    for m in made:
        if m:
            print(m)


if __name__ == "__main__":
    main()
