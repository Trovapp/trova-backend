"""catalog.json을 기능별 표(api-catalog.md)로 바꾼다. extract_apis.py --check가 통과한 뒤에 쓴다."""
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import extract_apis  # noqa: E402

cat = json.loads((HERE / "catalog.json").read_text(encoding="utf-8"))
code = {a["key"]: a for a in extract_apis.collect()}
lines = ["# API 목록과 시험 짝 (자동 생성, 고치지 말 것)", "",
         "`python tools/extract_apis.py --check tools/catalog.json`이 통과한 뒤 `python tools/render_catalog.py > api-catalog.md`로 만든다.",
         "시험 표시: S1 낮은 부하, solo 기능별 단독 부하, mix 섞은 사용자 흐름(S2·S4), S3 쓰기 순간 몰림, analysis 동시 영상 분석.", "",
         f"코드 API {len(code)}개 = 시험 짝 {sum(1 for a in cat['apis'] if a.get('tests'))}개 + 뺌 {sum(1 for a in cat['apis'] if a.get('excluded'))}개", ""]
for f in cat["features"]:
    rows = [a for a in cat["apis"] if a["feature"] == f["name"]]
    lines += [f"## {f['title']} (`{f['name']}`, {len(rows)}개)", "", "| API | 시험 | 위치 |", "|---|---|---|"]
    for a in rows:
        c = code.get(a["key"], {})
        lines.append(f"| `{a['key']}` | {' '.join(a['tests'])} | {c.get('controller', '?')}.{c.get('handler', '?')} |")
    lines.append("")
lines += ["## 뺀 API", "", "| API | 까닭 |", "|---|---|"]
for a in cat["apis"]:
    if a.get("excluded"):
        lines.append(f"| `{a['key']}` | {a['excluded']} |")
sys.stdout.reconfigure(encoding="utf-8")
print("\n".join(lines))
