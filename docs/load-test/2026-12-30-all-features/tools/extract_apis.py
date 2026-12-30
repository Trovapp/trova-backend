"""컨트롤러에서 API 목록을 뽑는다(모든 기능 부하 시험 #700, 표준 라이브러리만).

@RestController·@Controller가 붙은 클래스의 클래스 @RequestMapping 경로와 메서드 @Get/Post/Put/Patch/DeleteMapping을 읽어
"메서드 경로" 목록을 만든다. 같은 경로라도 params(예: expectedRevision)나 produces(SSE)가 다르면 따로 센다.

  python extract_apis.py                       → 표(마크다운)를 화면에
  python extract_apis.py --json apis.json      → JSON으로
  python extract_apis.py --check catalog.json  → 시험 짝 표(catalog.json)와 비교. 짝이 없거나(빠짐) 코드에 없는 짝(낡음)이 있으면 1로 끝남

여러 줄에 걸친 어노테이션은 괄호가 닫힐 때까지 이어 읽고, 완전한 이름(@org.springframework...GetMapping)도 읽는다.
같은 키를 서로 다른 메서드가 만들면(겹침) --check가 1로 끝난다. 괄호를 닫지 못한 어노테이션도 1로 끝난다.
한계: "경로" 문자열 상수만 읽는다(상수 이름으로 준 경로는 읽지 못하고 'UNRESOLVED'로 남겨 비교에서 실패한다).
시험: python -m unittest test_extract_apis (이 폴더에서)
"""
import argparse
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[4]
SRC = REPO / "src" / "main" / "java"
MAP_RE = re.compile(r"@(?:[\w.]+\.)?(Get|Post|Put|Patch|Delete|Request)Mapping\b(\((?P<args>[^)]*)\))?")
MAP_START_RE = re.compile(r"@(?:[\w.]+\.)?(Get|Post|Put|Patch|Delete|Request)Mapping\s*\(")
PROBLEMS = []  # 괄호를 닫지 못한 어노테이션 등, --check를 실패시킬 것
CLASS_RE = re.compile(r"\b(class|record)\s+(?P<name>\w+)")
METHOD_RE = re.compile(r"\b(public|protected|private)?\s*[\w<>\[\]?, ]+\s+(?P<name>\w+)\s*\(")


def strings(args):
    return re.findall(r'"([^"]*)"', args or "")


def arg(args, key):
    m = re.search(key + r'\s*=\s*(\{[^}]*\}|"[^"]*"|[\w.]+)', args or "")
    return m.group(1) if m else ""


def paths_of(args):
    """value/path 인수나 첫 문자열. 없으면 ['']."""
    if not args:
        return [""]
    for key in ("value", "path"):
        v = arg(args, key)
        if v:
            return strings(v) or ["UNRESOLVED"]
    if "=" in args.split('"')[0]:  # params = ... 만 있는 경우
        return [""]
    s = strings(args.split("params")[0].split("produces")[0])
    return s or (["UNRESOLVED"] if args.strip() else [""])


def open_parens(s):
    """문자열 밖의 ( 수 - ) 수."""
    depth = 0
    in_str = False
    prev = ""
    for ch in s:
        if ch == '"' and prev != "\\":
            in_str = not in_str
        elif not in_str:
            depth += (ch == "(") - (ch == ")")
        prev = ch
    return depth


def join_annotations(lines, where):
    """매핑 어노테이션이 여러 줄이면 괄호가 닫힐 때까지 한 줄로 잇는다. 빈 줄로 채워 줄 번호를 지킨다."""
    out = list(lines)
    i = 0
    while i < len(out):
        m = MAP_START_RE.search(out[i])
        if m:
            tail = out[i][m.start():]
            j = i
            while open_parens(tail) > 0 and j + 1 < len(out):
                j += 1
                tail += " " + out[j].strip()
                out[j] = ""
            if open_parens(tail) > 0:
                PROBLEMS.append(f"괄호를 닫지 못한 매핑: {where}:{i + 1}")
            out[i] = out[i][:m.start()] + tail
            i = j
        i += 1
    return out


def parse(path):
    text = path.read_text(encoding="utf-8")
    if not re.search(r"@(?:[\w.]+\.)?(Rest)?Controller\b", text):
        return []
    lines = join_annotations(text.splitlines(), path.name)
    base = [""]
    out = []
    pending = None
    depth = 0
    class_seen = False
    for i, line in enumerate(lines):
        s = line.strip()
        if s.startswith("//") or s.startswith("*") or s.startswith("/*"):
            continue
        m = MAP_RE.search(s)
        if m and not class_seen:
            base = paths_of(m.group("args"))
            continue
        if not class_seen and CLASS_RE.search(s):
            class_seen = True
            continue
        if m and class_seen:
            verb = m.group(1)
            args = m.group("args") or ""
            if verb == "Request":
                mv = arg(args, "method")
                verb = mv.split(".")[-1].title() if mv else "Any"
            pending = {"verb": verb.upper(), "paths": paths_of(args), "params": strings(arg(args, "params")),
                       "produces": arg(args, "produces").split(".")[-1], "line": i + 1}
            continue
        if pending:
            mm = METHOD_RE.search(s)
            if mm and "(" in s and not s.startswith("@"):
                for b in base:
                    for p in pending["paths"]:
                        full = (b.rstrip("/") + ("/" + p.lstrip("/") if p else "")) or "/"
                        out.append({"method": pending["verb"], "path": full,
                                    "params": pending["params"], "produces": pending["produces"],
                                    "controller": path.stem, "handler": mm.group("name"),
                                    "file": rel(path) + ":" + str(pending["line"])})
                pending = None
    return out


def rel(path):
    try:
        return str(path.relative_to(REPO)).replace("\\", "/")
    except ValueError:
        return path.name


def key(api):
    k = api["method"] + " " + api["path"]
    if api["params"]:
        k += " [" + ",".join(api["params"]) + "]"
    if api["produces"] == "TEXT_EVENT_STREAM_VALUE":
        k += " [sse]"
    return k


def collect(src=SRC):
    apis = []
    for f in sorted(Path(src).rglob("*.java")):
        apis.extend(parse(f))
    seen = {}
    for a in apis:
        a["key"] = key(a)
        if a["key"] in seen:
            PROBLEMS.append(f"겹침(같은 키를 두 메서드가 만듦): {a['key']} {seen[a['key']]['file']} / {a['file']}")
            continue
        seen[a["key"]] = a
    return sorted(seen.values(), key=lambda a: (a["path"], a["method"], a["key"]))


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--json", default="")
    p.add_argument("--check", default="")
    p.add_argument("--src", default=str(SRC), help="읽을 자바 소스 폴더(시험용)")
    a = p.parse_args()
    apis = collect(a.src)
    if a.json:
        Path(a.json).write_text(json.dumps(apis, ensure_ascii=False, indent=1), encoding="utf-8")
    if a.check:
        cat = json.loads(Path(a.check).read_text(encoding="utf-8"))
        keys = {x["key"] for x in apis}
        ckeys = {c["key"] for c in cat["apis"]}
        missing = sorted(keys - ckeys)
        stale = sorted(ckeys - keys)
        bad = [c["key"] for c in cat["apis"] if not c.get("tests") and not c.get("excluded")]
        tested = sum(1 for c in cat["apis"] if c["key"] in keys and c.get("tests"))
        excluded = sum(1 for c in cat["apis"] if c["key"] in keys and c.get("excluded"))
        print(f"코드 API {len(keys)}개, 시험 짝 있음 {tested}개, 뺌(까닭 있음) {excluded}개")
        for k in missing:
            print(f"빠짐(코드에 있고 짝 표에 없음): {k}")
        for k in stale:
            print(f"낡음(짝 표에 있고 코드에 없음): {k}")
        for k in bad:
            print(f"시험도 뺀 까닭도 없음: {k}")
        for pr in PROBLEMS:
            print(pr)
        sys.exit(1 if missing or stale or bad or PROBLEMS else 0)
    if not a.json:
        print("| # | API | 컨트롤러 | 위치 |")
        print("|---|---|---|---|")
        for i, x in enumerate(apis, 1):
            print(f"| {i} | `{x['key']}` | {x['controller']}.{x['handler']} | {x['file']} |")


if __name__ == "__main__":
    main()
