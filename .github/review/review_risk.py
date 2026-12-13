# review_risk version=7 sha256=11f19c188ed035de4a43c7c57834a9b490362ae1039da233a0af5764d5a539d2
# 원본: taeng-agent-manager am/review.py(점수 계산은 am/review_core.py) — 직접 고치지 말고 매니저 레포에서 export
#   python -m am review export .github/review/review_risk.py   (기본 설정 config/review.json은 아래 DEFAULT_CONFIG)
#   레포별 설정: 이 레포의 .github/review-risk.json(PR의 base 커밋에서 읽음)
#   실행: python3 .github/review/review_risk.py --base <base sha> --head <head sha> [--json] [--markdown]
REVIEW_VERSION = "7"  #서비스 레포 복사본과 맞추는 기준 — 점수 규칙을 바꾸면 올린다
"""리뷰 위험 점수의 순수 계산(T23 4단계 준비): 분류·점수·등급·규칙 파일 판정·레포 설정 병합.

- 이 구역은 상태 파일·gh·가드 위치에 기대지 않는다. 입력은 설정(dict), 파일 목록, 기준 ref의 파일 트리({경로: git 모드})와
  기준 ref의 파일을 읽는 함수(read(경로) → 글자 또는 None)뿐이다 — 같은 입력이면 같은 결과.
- 매니저(am/review.py)는 git·gh로 입력을 모아 이 함수들을 부른다. 서비스 레포의 복사본(.github/review/review_risk.py)은
  `python -m am review export <경로>`가 이 파일 + 기본 설정(config/review.json)을 한 파일로 만든 것이다 — 아래 '단독 실행부'가
  복사본의 실행 진입점이고, 매니저에서는 쓰지 않는다. 표준 라이브러리만 쓰고 레포 밖 파일을 읽지 않는다.
- 판정 순서: 고정 🔴 → 민감 → 설정 → 일반 코드 → 문서·테스트. 문서는 실행되지 않는 확장자만.
- 규칙 파일 = Claude가 실제로 읽는 파일: CLAUDE.md(어디든)·.claude/, 기준 ref의 CLAUDE.md·.claude/CLAUDE.md가 `@경로`로
  불러오는 파일(5단계까지), 규칙 파일이 링크면 그 대상(레포 밖은 거부), 규칙 폴더(.claude)가 링크면 그 대상 폴더.
  (T23) 규칙 폴더 이름과 같은 경로 자체(.claude 링크를 바꾸거나 새로 만드는 PR)와, 불러오기를 거쳐 간 중간 폴더 링크도
  링크 경로·실제 경로 둘 다 규칙 파일이다.
- 레포별 설정(.github/review-risk.json)은 고정 🔴·민감·설정 경로·민감 문서를 더할 수만 있다(내리는 길 없음).
"""
import json
import posixpath
import re

REPO_SETTINGS = ".github/review-risk.json"
COPY_PATH = ".github/review/review_risk.py"  # 서비스 레포의 복사본 위치
COMMENT_MARK = "<!-- review-risk -->"  # 판정 표 댓글을 찾는 숨은 표시
GRADES = ("green", "orange", "red")
MARK = {"green": "🟢", "orange": "🟠", "red": "🔴"}
LABELS = {"green": "risk:low", "orange": "risk:medium", "red": "risk:high"}  # Actions 라벨
KINDS = ("pinned", "sensitive", "config", "code", "code-small-tested", "docs")
EXTRA_KEYS = ("pinned_paths", "sensitive_paths", "config_paths", "sensitive_docs")  # 레포 설정이 더할 수 있는 것 (더하기만)
TEXT_DOC_RE = r"\.(md|txt|rst|adoc)$"
IMPORT_DEPTH = 5  # Claude Code의 @불러오기 최대 단계
LINK_DEPTH = 5  # 심볼릭 링크를 따라가는 최대 단계
IMPORT_RE = re.compile(r"(?<![\w`@])@([^\s`'\"<>()\[\]]+)")


# ---- 입력 다듬기 (git 출력 글자 → 자료) ----

def parse_settings(text):
    """레포 설정(.github/review-risk.json) 글자 → 더할 목록들. 없거나 읽지 못하면 {}(공통 기본값만)."""
    if not text:
        return {}
    try:
        cfg = json.loads(text)
    except ValueError:
        return {}
    if not isinstance(cfg, dict):
        return {}
    return {k: [x for x in cfg.get(k, []) if isinstance(x, str)] for k in EXTRA_KEYS if isinstance(cfg.get(k), list)}


def parse_tree(out):
    """`git ls-tree -r -z <ref>` 출력 → {경로: git 모드}."""
    tree = {}
    for entry in (out or "").split("\0"):
        meta, _, path = entry.partition("\t")
        if path and meta:
            tree[path] = meta.split(" ", 1)[0]
    return tree


def parse_numstat(numstat, added):
    """`git diff --numstat -z` 출력과 새로 생긴 파일 이름들(`--name-only --diff-filter=A -z` 출력) → [{path, added, deleted, new}].
    바이너리는 0줄."""
    new = set(filter(None, (added or "").split("\0")))
    files = []
    for entry in (numstat or "").split("\0"):
        parts = entry.split("\t", 2)
        if len(parts) != 3:
            continue
        a, d, path = parts
        files.append({"path": path, "added": int(a) if a.isdigit() else 0, "deleted": int(d) if d.isdigit() else 0,
                      "new": path in new})
    return files


# ---- 규칙 파일 (Claude가 실제로 읽는 파일) ----

def _imports(text, origin):
    """CLAUDE.md 본문의 `@경로` 불러오기 → 레포 루트 기준 경로들. 코드 블록·인라인 코드 안, 홈(~)·절대 경로, 레포 밖은 뺀다."""
    out, fenced = [], False
    base = posixpath.dirname(origin)
    for line in text.splitlines():
        if line.lstrip().startswith(("```", "~~~")):
            fenced = not fenced
            continue
        if fenced:
            continue
        line = re.sub(r"`[^`]*`", "", line)
        for m in IMPORT_RE.finditer(line):
            ref = m.group(1).rstrip(".,;:")
            if ref.startswith(("~", "/")) or re.match(r"[A-Za-z]:", ref):
                continue
            path = posixpath.normpath(posixpath.join(base, ref))
            if path.startswith("..") or path == ".":
                continue
            out.append(path)
    return out


def _tree_paths(tree, path):
    """경로를 git의 실제 경로로 — 그대로 있으면 그것, 없으면 대소문자만 다른 경로들(맥·윈도우의 Claude는 읽는다).
    둘 다 없으면 받은 경로 그대로(아직 없는 파일·폴더도 규칙으로 남긴다). 비교는 이 git 경로로 대소문자를 구분한다."""
    if path in tree:
        return [path]
    low = path.lower()
    return sorted(p for p in tree if p.lower() == low) or [path]


def _link_target(read, link):
    """링크(git 모드 120000) 하나의 대상 → 레포 루트 기준 경로. 절대 경로·홈·드라이브·레포 밖(`..` 탈출)·루트 자신이면 None."""
    target = (read(link) or "").strip()
    if not target or target.startswith(("/", "~", "\\")) or re.match(r"[A-Za-z]:", target):
        return None
    nxt = posixpath.normpath(posixpath.join(posixpath.dirname(link), target))
    if nxt == ".." or nxt.startswith("../") or nxt == ".":
        return None
    return nxt


def _resolve_dirs(read, tree, path, links=None):
    """경로의 중간 폴더가 링크면(`.claude -> tools/agent`, `@shared/rules.md`의 shared) 따라가 실제 경로로.
    마지막 이름은 그대로 둔다(파일 링크는 _follow_link가 맡는다). 레포 밖·LINK_DEPTH 초과(순환 포함)면 None.
    links(집합)를 주면 거쳐 간 중간 폴더 링크 경로를 거기에 더한다(T23: 링크를 바꾸면 불러오기 대상이 바뀐다)."""
    parts, i, hops = path.split("/"), 0, 0
    while i < len(parts) - 1:
        prefix = _tree_paths(tree, "/".join(parts[:i + 1]))[0]
        if tree.get(prefix) != "120000":
            i += 1
            continue
        hops += 1
        if links is not None:
            links.add(prefix)
        nxt = _link_target(read, prefix) if hops <= LINK_DEPTH else None
        if nxt is None:
            return None
        parts, i = nxt.split("/") + parts[i + 1:], 0  # 대상 안에도 링크가 있을 수 있어 처음부터 다시
    return "/".join(parts)


def _follow_link(read, tree, path, links=None):
    """git 모드 120000(심볼릭 링크)이면 링크 대상을 따라간다 → 거쳐 간 경로들(처음 것 포함, 마지막이 실제 파일).
    대상의 중간 폴더가 링크여도 따라간다. 레포 밖(`..` 탈출)·절대 경로·너무 깊은 링크·순환은 거기서 멈춘다(그 대상은 읽지 않는다)."""
    chain = [path]
    while tree.get(chain[-1]) == "120000":
        if len(chain) > LINK_DEPTH:
            return chain + [None]
        nxt = _link_target(read, chain[-1])
        nxt = nxt and _resolve_dirs(read, tree, nxt, links)
        if not nxt or nxt in chain:
            return chain + [None]
        chain.append(_tree_paths(tree, nxt)[0])
    return chain


def _is_rule_dir_name(path, cfg):
    """경로 자체가 규칙 폴더 이름(.claude)인가 — agent_rule_paths가 `경로/`에는 맞고 `경로`에는 안 맞는다."""
    pats = cfg.get("agent_rule_paths", [])
    return not _match(path, pats) and _match(path + "/", pats)


def _rule_dir_links(read, cfg, tree):
    """agent_rule_paths의 폴더(.claude/)가 링크면 → (그 대상 폴더들, 링크 경로들). 대상 폴더 아래 파일도 규칙 파일."""
    dirs, links = set(), set()
    for link, mode in tree.items():
        if mode == "120000" and _is_rule_dir_name(link, cfg):
            links.add(link)
            real = _resolve_dirs(read, tree, link + "/_")  # 폴더 링크를 중간 폴더로 보고 풀기(연쇄·탈출 검사 포함)
            if real:
                dirs.add(posixpath.dirname(real) + "/")
    return dirs, links


def rule_sets_from(tree, read, cfg):
    """Claude가 실제로 읽는 규칙 파일 중 불러오기·링크로 들어오는 것 → {"files", "dirs", "missing"}(각각 정렬된 목록).
    tree: 기준 ref의 {경로: git 모드}, read(경로): 기준 ref의 그 파일 글자(링크면 대상 글자) 또는 None.
    files: CLAUDE.md(하위 폴더 포함 어디든)·.claude/CLAUDE.md가 `@경로`로 불러오는 파일(불러온 파일 안의 불러오기도
    IMPORT_DEPTH단계까지), 규칙 파일이 링크면 그 대상(레포 밖은 거부), 거쳐 간 중간 폴더 링크와 규칙 폴더 링크 경로 자체(T23).
    dirs: .claude/ 같은 규칙 폴더가 링크면 그 대상 폴더("경로/"). missing: 기준 ref에 아직 없는 불러오기 대상(대소문자 무시로 비교) —
    중간 폴더 링크를 거친 불러오기의 링크 쪽 경로(T23)도 여기에 남는다."""
    entries = list(cfg.get("rule_entry_files", ["CLAUDE.md", ".claude/CLAUDE.md"]))
    entries += sorted(p for p in tree if posixpath.basename(p).lower() == "claude.md")
    dirs, found = _rule_dir_links(read, cfg, tree)
    found, seen = set(found), set()
    todo = [(f, 0) for f in entries]
    while todo:
        orig, depth = todo.pop(0)
        name = _resolve_dirs(read, tree, orig, found)
        if name is None:
            continue
        for actual in _tree_paths(tree, name):
            if actual in seen:
                continue
            seen.add(actual)
            chain = _follow_link(read, tree, actual, found)
            real = chain[-1]
            found.update(p for p in chain[1:] if p)  # 링크 대상도 Claude가 읽는 규칙 파일
            if real is None:
                continue
            seen.add(real)
            text = read(real)
            if not text:
                continue
            # 링크를 거쳤으면 불러오기의 기준 폴더가 링크 위치인지 대상 위치인지 모호하다 — 모두 규칙으로(안전한 쪽).
            # T23: 중간 폴더 링크로 풀린 진입 파일(.claude/CLAUDE.md)도 링크 위치(orig) 기준을 함께 본다
            imports = set(_imports(text, orig)) | set(_imports(text, actual)) | set(_imports(text, real))
            for path in sorted(imports):
                resolved = _resolve_dirs(read, tree, path, found)
                if resolved is None:
                    continue
                if resolved != path:
                    found.add(path)  # T23: 링크 쪽 경로도(링크를 지우고 진짜 폴더를 넣는 PR) — 트리에 없으므로 missing
                for hit in _tree_paths(tree, resolved):
                    found.add(hit)
                    if depth + 1 < IMPORT_DEPTH:
                        todo.append((hit, depth + 1))
    return {"files": sorted(p for p in found if p in tree), "dirs": sorted(dirs),
            "missing": sorted(p for p in found if p not in tree)}


def is_rule_file(path, cfg, extra=None):
    """규칙 파일인가: agent_rule_paths, 규칙 폴더 이름과 같은 경로 자체(.claude 링크, T23), 기준 ref에 있는 불러오기·링크 대상
    (git 경로 그대로), 규칙 폴더 링크의 대상 폴더 아래, 기준 ref에 아직 없는 불러오기 대상(대소문자 무시)."""
    norm = path.replace("\\", "/")
    extra = extra or {}
    if _match(norm, cfg.get("agent_rule_paths", [])) or norm in extra.get("rule_files", []):
        return True
    if _is_rule_dir_name(norm, cfg):
        return True  # 링크든 아니든 그 이름의 경로를 바꾸면 Claude가 읽는 폴더가 바뀐다
    low = norm.lower()
    if any(low.startswith(d.lower()) for d in extra.get("rule_dirs", [])):
        return True
    return low in {m.lower() for m in extra.get("rule_missing", [])}


# ---- 분류·점수 ----

def _merge_extra(*extras):
    out = {k: [] for k in EXTRA_KEYS}
    for e in extras:
        for k in EXTRA_KEYS:
            out[k] += list((e or {}).get(k, []))
    return out


def points_for(cfg, extra=None):
    """배점: 공통 기본값 + 공통 파일의 repos.<이름>.points(레포별 배점 — 대상 레포 설정에서는 오지 않는다)."""
    return {**cfg["points"], **((extra or {}).get("points") or {})}


def _match(path, patterns, lower=True):
    norm = path.replace("\\", "/")
    norm = norm.lower() if lower else norm
    return any(re.search(p, norm) for p in patterns)


def is_test(path, cfg):
    """테스트 경로 — 대소문자를 그대로 본다(LatestTest.kt는 테스트, Latest.kt·Contest.java는 아님).
    테스트 소스 루트(src/test/ 등)·*.test.*·*.spec.*는 어디서나 테스트. 파일 이름 형태(*Test.java, test_*.py …)는
    운영 소스 루트(src/main/, app/, src/ 아래 테스트 루트가 아닌 곳)에서는 코드다(src/main/…/ABTest.java, app/test_mode.py)."""
    if _match(path, cfg["test_paths"], lower=False):
        return True
    return _match(path, cfg.get("test_name_paths", []), lower=False) and not _match(path, cfg.get("prod_source_paths", []))


def is_docs(path, cfg):
    """문서는 실행되지 않는 확장자만 — docs/ 아래라도 .js·.py 같은 실행 파일은 일반 코드.
    실행 중 읽는 리소스(runtime_text_paths, 예: src/main/resources/) 아래의 .txt·.md도 문서가 아니다(프롬프트·템플릿)."""
    if not _match(path, cfg["docs_paths"]):
        return False
    return not (_match(path, cfg.get("runtime_text_paths", [])) and _match(path, [TEXT_DOC_RE]))


def is_sensitive(path, cfg, extra=None):
    """민감 경로. 실행되지 않는 문서(.md·.txt·이미지 등)는 경로에 민감 단어가 있어도 민감이 아니다 — 예외는
    규칙 파일(CLAUDE.md·.claude/·main의 CLAUDE.md가 불러오는 파일)과 sensitive_docs(.codex/, 레포 설정이 나열한 문서)."""
    extra = extra or {}
    if is_rule_file(path, cfg, extra):
        return True
    if is_docs(path, cfg):
        return _match(path, cfg.get("sensitive_docs", []) + extra.get("sensitive_docs", []))
    return _match(path, cfg["sensitive_paths"] + extra.get("sensitive_paths", []))


def classify(path, cfg, extra=None):
    """고정 🔴 → 민감 → 설정 → 일반 코드 → 문서·테스트. 레포 설정(extra)은 각 단계에 더하기만 한다."""
    extra = extra or {}
    if _match(path, cfg["pinned_paths"] + extra.get("pinned_paths", [])):
        return "pinned"
    if is_sensitive(path, cfg, extra):
        return "sensitive"
    if _match(path, cfg["config_paths"] + extra.get("config_paths", [])):
        return "config"
    if is_test(path, cfg) or is_docs(path, cfg):
        return "docs"
    return "code"


def grade_of(score, cfg):
    g = cfg["grades"]
    return "red" if score >= g["red"] else "orange" if score >= g["orange"] else "green"


def _rank(grade):
    return GRADES.index(grade)


def worst(*grades):
    return max((g for g in grades if g), key=_rank, default="green")


def score_changes(files, cfg, extra=None):
    """순수 계산: 같은 입력 → 같은 결과. → {score, grade, alt_grade, reasons, pinned, kind, files, lines}"""
    pts = points_for(cfg, extra)
    cats = {}
    for f in files:
        cats.setdefault(classify(f["path"], cfg, extra), []).append(f)
    lines = sum(f["added"] + f["deleted"] for f in files)
    tests = [f for f in files if is_test(f["path"], cfg)]
    reasons = []
    if cats.get("pinned"):
        names = ", ".join(sorted(f["path"] for f in cats["pinned"]))
        reasons.append([pts["pinned"], f"고정 🔴 경로: {names}"])
        score = pts["pinned"]
        kind = "pinned"
    else:
        candidates = []
        if cats.get("sensitive"):
            rules = [f["path"] for f in cats["sensitive"] if is_rule_file(f["path"], cfg, extra)]
            # 기존 파일 수정 가산은 실행되는 파일(또는 규칙 파일)을 고쳤을 때만 — 명시적 민감 문서만 고치면 60(🟠).
            # 이유 문구의 '(기존 파일 수정)'도 가산이 붙었을 때만(T21: 민감 문서만 고친 PR이 '기존 파일 수정'으로 보이지 않게)
            modified = any(not f["new"] and (not is_docs(f["path"], cfg) or f["path"] in rules) for f in cats["sensitive"])
            s_pts = pts["sensitive"] + (pts["sensitive_modified"] if modified else 0)
            if rules:  # 규칙 파일을 바꾼 PR은 새 파일이어도 🔴 기준 이상
                s_pts = max(s_pts, pts.get("agent_rules", 0))
            candidates.append(("sensitive", s_pts,
                               ("에이전트 규칙 파일" if rules else "민감 경로") + (" (기존 파일 수정)" if modified else "") + ": " +
                               ", ".join(sorted(f["path"] for f in cats["sensitive"]))))
        if cats.get("config"):
            candidates.append(("config", pts["config"], "설정 파일: " + ", ".join(sorted(f["path"] for f in cats["config"]))))
        if cats.get("code"):
            modified = any(not f["new"] for f in cats["code"])
            candidates.append(("code", pts["code"] + (pts["code_modified"] if modified else 0),
                               "일반 코드" + (" (기존 파일 수정)" if modified else "")))
        if cats.get("docs") or not files:
            candidates.append(("docs", pts["docs"], "문서·테스트·이미지만" if files else "변경 없음"))
        kind, score, why = max(candidates, key=lambda c: c[1])
        reasons.append([score, why])
        reasons += [[0, f"(참고) {w}"] for k, _s, w in candidates if k != kind and k != "docs"]
        if lines > pts["big_lines_over"]:
            score += pts["big_lines"]
            reasons.append([pts["big_lines"], f"큰 변경: {lines}줄 > {pts['big_lines_over']}줄"])
        if len(files) > pts["many_files_over"]:
            score += pts["many_files"]
            reasons.append([pts["many_files"], f"파일 많음: {len(files)}개 > {pts['many_files_over']}개"])
        t_add, t_del = sum(f["added"] for f in tests), sum(f["deleted"] for f in tests)
        net = pts.get("test_net_deleted", 0)
        if net and t_del - t_add > pts.get("test_net_deleted_over", 50):
            # 레포별(매니저 레포): 지운 테스트 줄이 더한 줄보다 크게 많으면 +20, 최소 🟠 (+15 규칙 대신)
            score = max(score + net, cfg["grades"]["orange"])
            reasons.append([net, f"테스트 줄 크게 감소: -{t_del} +{t_add} (최소 🟠)"])
        elif t_del > t_add and t_del > pts["test_deleted_over"]:
            score += pts["test_deleted"]
            reasons.append([pts["test_deleted"], f"테스트 줄 감소: -{t_del} +{t_add}"])
    grade = grade_of(score, cfg)
    alt_grade = grade
    # 대안 기준: 민감·설정이 아니고, 변경이 작고, 테스트가 함께 바뀐 일반 코드는 🟢.
    # 표에는 늘 함께 보이고, 판정에 쓰는 것은 config의 small_tested_green이 true일 때만
    if kind == "code" and tests and lines <= cfg["alternative"]["max_lines"] and not any(
            r[1].startswith("테스트 줄") for r in reasons):
        kind, alt_grade = "code-small-tested", "green"
        if cfg.get("small_tested_green"):
            grade = "green"
            reasons.append([0, "대안 기준 적용(small_tested_green): 작은 일반 코드 + 테스트 → 🟢"])
    touched_rules = any(is_rule_file(f["path"], cfg, extra) for f in files)
    return {"version": REVIEW_VERSION, "score": score, "grade": grade, "alt_grade": alt_grade,
            "reasons": reasons, "pinned": kind == "pinned", "kind": kind, "files": len(files), "lines": lines,
            "agent_rules": touched_rules}


def extra_for(cfg, repo_name=None, repo_cfg=None, settings=None, rules=None):
    """공통 기본값의 레포 이름별 추가(매니저 레포 자신) + 대상 레포 기준 ref의 설정 + 보정용 인수.
    rules: 규칙 파일 — rule_sets_from의 결과(dict) 또는 파일 목록(list, 있는 파일로 본다)."""
    named = cfg.get("repos", {}).get((repo_name or "").split("/")[-1].lower(), {})
    out = _merge_extra(named, repo_cfg, settings)
    sets = rules if isinstance(rules, dict) else {"files": list(rules or [])}
    out["rule_files"] = list(sets.get("files", [])) + list(sets.get("missing", []))
    out["rule_dirs"] = list(sets.get("dirs", []))
    out["rule_missing"] = list(sets.get("missing", []))
    if isinstance(named.get("points"), dict):  # 레포별 배점은 공통 파일에서만
        out["points"] = dict(named["points"])
    return out


def score_tree(files, cfg, tree, read, repo_name=None):
    """기준 ref의 트리·읽기 함수와 변경 파일 목록 → 점수. 매니저 보정과 복사본이 같은 순서로 부른다."""
    extra = extra_for(cfg, repo_name, parse_settings(read(REPO_SETTINGS)), rules=rule_sets_from(tree, read, cfg))
    return score_changes(files, cfg, extra)


def markdown(res, base=None, head=None):
    """판정 표 댓글 본문 — 맨 위 숨은 표시(COMMENT_MARK)로 찾아 하나를 갱신한다. 내용은 점수 결과만 — 이유 칸의 파일 경로(PR이 정함)는 코드 글자로 감싼다."""
    def cell(text):
        return " ".join(str(text).replace("|", "/").split())
    L = [COMMENT_MARK, f"## 리뷰 위험 판정 — {MARK[res['grade']]} {res['grade']} ({res['score']}점)", "",
         "| 항목 | 값 |", "|---|---|",
         f"| 등급 | {MARK[res['grade']]} `{LABELS[res['grade']]}` |",
         f"| 점수 | {res['score']} |", f"| 종류 | {res['kind']} |", f"| 파일·줄 | {res['files']}개 · {res['lines']}줄 |"]
    if base and head:
        L.append(f"| 비교 | `{cell(base)[:12]}...{cell(head)[:12]}` |")
    L += ["", "| 점수 | 이유 |", "|---|---|"]
    # 이유에는 PR이 바꾼 파일 경로가 들어간다 — 코드 글자로 감싸 @멘션·링크·마크다운이 되지 않게(백틱은 작은따옴표로)
    L += [f"| {'+' + str(p) if p else ''} | `{cell(why).replace('`', chr(39))}` |" for p, why in res["reasons"]]
    L += ["", f"점수 코드 review_risk version={res['version']} — 머지는 매니저가 판정과 함께 정한다(이 댓글은 표시용)."]
    return "\n".join(L) + "\n"


# ---- 단독 실행부 (서비스 레포 복사본의 진입점 — 매니저에서는 쓰지 않는다) ----
# export가 아래 DEFAULT_CONFIG 줄을 config/review.json 내용으로 바꾼다.
DEFAULT_CONFIG = json.loads(r'''{
 "_설명": "리뷰 위험 점수의 공통 기본값(am/review.py가 가드 위치 레포의 origin/main에서 읽는다). 판정 순서는 고정 🔴 → 민감 → 설정 → 일반 코드 → 문서·테스트. 패턴은 소문자로 바꾼 경로(슬래시 구분)에 대한 정규식이다 — test_paths·test_name_paths만 대소문자를 그대로 본다(LatestTest.kt와 Latest.kt를 가르려고). docs_paths는 실행되지 않는 확장자만 둔다. 실행되지 않는 문서는 sensitive_paths(민감 단어)에 걸려도 민감으로 보지 않고, sensitive_docs에 나열된 문서만 민감이다. 규칙 파일 — agent_rule_paths(CLAUDE.md·.claude/)와 origin/main의 rule_entry_files(CLAUDE.md·.claude/CLAUDE.md)가 @경로로 불러오는 파일(T21, 이름이 AGENTS.md라는 것만으로는 아님) — 을 바꾼 PR은 points.agent_rules(🔴 기준 이상). runtime_text_paths(실행 중 읽는 리소스) 아래의 .txt·.md는 문서가 아니라 코드. test_name_paths(파일 이름 형태)는 prod_source_paths(운영 소스 루트) 아래에서는 테스트로 보지 않는다. small_tested_green이 true면 대안 기준(민감·설정 아님, 50줄 이하, 테스트 함께)을 🟢로 쓴다. 대상 레포의 .github/review-risk.json(origin/main에서 읽음)은 pinned_paths·sensitive_paths·config_paths·sensitive_docs를 더할 수만 있고 배점은 바꾸지 못한다. repos.<이름>.points는 이 공통 파일에서만 레포별 배점을 바꾼다. 고정 🔴(pinned_paths)는 보정으로 바꾸지 않는다.",
 "agent_rule_paths": [
  "(^|/)claude\\.md$",
  "(^|/)\\.claude/"
 ],
 "alternative": {
  "max_lines": 50
 },
 "config_paths": [
  "(^|/)\\.env",
  "(^|/)dockerfile",
  "(^|/)docker-compose[^/]*$",
  "(^|/)compose\\.ya?ml$",
  "(^|/)application[^/]*\\.(ya?ml|properties)$",
  "(^|/)build\\.gradle(\\.kts)?$",
  "(^|/)gradle\\.properties$",
  "(^|/)eas\\.json$",
  "(^|/)app\\.json$",
  "(^|/)_redirects$",
  "(^|/)config/",
  "(^|/)[^/]*requirements[^/]*\\.txt$",
  "(^|/)requirements/[^/]*\\.txt$",
  "(^|/)constraints[^/]*\\.txt$",
  "(^|/)package\\.json$",
  "(^|/)package-lock\\.json$",
  "(^|/)pnpm-lock\\.yaml$",
  "(^|/)yarn\\.lock$",
  "(^|/)pyproject\\.toml$",
  "(^|/)cmakelists\\.txt$",
  "(^|/)pom\\.xml$",
  "(^|/)libs\\.versions\\.toml$",
  "(^|/)go\\.mod$",
  "(^|/)cargo\\.toml$"
 ],
 "docs_paths": [
  "\\.(md|txt|rst|adoc)$",
  "\\.(png|jpe?g|gif|svg|webp|ico|mp4|mov)$"
 ],
 "grades": {
  "orange": 25,
  "red": 70
 },
 "observation_count": 10,
 "pinned_paths": [
  "(^|/)review\\.md$",
  "^\\.github/workflows/",
  "(^|/)codeowners$",
  "^am/review\\.py$",
  "^am/review_core\\.py$",
  "^am/verification\\.py$",
  "(^|/)review_risk\\.py$",
  "^config/review\\.json$",
  "^\\.github/review-risk\\.json$",
  "^am/guard\\.py$",
  "^am/state\\.py$"
 ],
 "points": {
  "agent_rules": 70,
  "big_lines": 10,
  "big_lines_over": 300,
  "code": 25,
  "code_modified": 5,
  "config": 45,
  "docs": 5,
  "many_files": 10,
  "many_files_over": 15,
  "pinned": 100,
  "sensitive": 60,
  "sensitive_modified": 5,
  "test_deleted": 15,
  "test_deleted_over": 10,
  "test_net_deleted": 0,
  "test_net_deleted_over": 50
 },
 "prod_source_paths": [
  "(^|/)src/main/",
  "^app/",
  "^src/"
 ],
 "repos": {
  "taeng-agent-manager": {
   "points": {
    "test_net_deleted": 20
   },
   "sensitive_docs": [
    "^docs/tool-security-review\\.md$",
    "^docs/design-guide\\.md$",
    "^docs/marketing-guide\\.md$",
    "^docs/architecture\\.md$"
   ],
   "sensitive_paths": [
    "^am/state\\.py$",
    "^am/cli\\.py$",
    "^am/[^/]*\\.py$",
    "^config/"
   ]
  }
 },
 "rule_entry_files": [
  "CLAUDE.md",
  ".claude/CLAUDE.md"
 ],
 "runtime_text_paths": [
  "(^|/)src/[^/]+/resources/",
  "(^|/)src/main/assets/",
  "(^|/)res/raw/"
 ],
 "sensitive_docs": [
  "(^|/)claude\\.md$",
  "(^|/)\\.claude/",
  "(^|/)\\.codex/"
 ],
 "sensitive_paths": [
  "auth",
  "login",
  "oauth",
  "jwt",
  "token",
  "security",
  "permission",
  "payment",
  "billing",
  "checkout",
  "refund",
  "purchase",
  "(^|[/_.-])iap([/_.-]|$)",
  "subscription",
  "migration",
  "^(?!(.*/)?docs/).*\\.sql$",
  "deploy",
  "secret",
  "keystore",
  "credential",
  "(^|/)claude\\.md$",
  "(^|/)\\.claude/",
  "(^|/)\\.codex/",
  "(^|/)scripts/check_approvals\\.py$"
 ],
 "small_tested_green": false,
 "test_name_paths": [
  "(^|/)[A-Za-z0-9_]*Test\\.(kt|java)$",
  "(^|/)[^/]*Tests\\.[A-Za-z]+$",
  "(^|/)[^/]+_test\\.[A-Za-z]+$",
  "(^|/)test_[^/]*\\.py$"
 ],
 "test_paths": [
  "(^|/)src/(test|androidTest)/",
  "^(tests|test|__tests__)/",
  "(^|/)[^/]+\\.(test|spec)\\.[A-Za-z]+$"
 ],
 "version": "6"
}''')


def _run_git(*args):
    import subprocess
    r = subprocess.run(["git", *args], capture_output=True, text=True, encoding="utf-8", errors="replace")
    return r.stdout if not r.returncode else None


def standalone(argv=None):
    """python3 .github/review/review_risk.py --base <sha> --head <sha> [--json] [--markdown] [--repo owner/name]
    → base...head(merge-base 기준) 변경을 점수로. 규칙 파일·레포 설정(.github/review-risk.json)은 base에서 읽는다."""
    import argparse
    import os
    import sys
    # 한국어·이모지 출력 — 콘솔 기본 인코딩(Windows cp1252 등)에 기대지 않는다(T23: Windows Actions UnicodeEncodeError)
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description="리뷰 위험 점수 (복사본 — 원본은 taeng-agent-manager)")
    ap.add_argument("--base", required=True)
    ap.add_argument("--head", required=True)
    ap.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""), help="owner/name (레포별 기본값)")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--markdown", action="store_true")
    a = ap.parse_args(argv)
    if not isinstance(DEFAULT_CONFIG, dict):
        print("기본 설정이 없습니다 — 매니저 레포에서 python -m am review export로 만든 복사본을 쓰세요", file=sys.stderr)
        return 2
    for name in (a.base, a.head):
        if not re.fullmatch(r"[0-9A-Za-z._/-]+", name) or name.startswith("-"):
            print(f"커밋 이름을 쓸 수 없습니다: {name}", file=sys.stderr)
            return 2
    common = ["--no-renames", "--no-ext-diff", "--no-textconv", "-z", f"{a.base}...{a.head}"]
    numstat = _run_git("diff", "--numstat", *common)
    if numstat is None:
        print(f"git diff 실패: {a.base}...{a.head} (fetch-depth 0으로 받았는지 확인)", file=sys.stderr)
        return 2
    files = parse_numstat(numstat, _run_git("diff", "--name-only", "--diff-filter=A", *common))
    tree = parse_tree(_run_git("ls-tree", "-r", "-z", a.base))
    res = score_tree(files, DEFAULT_CONFIG, tree, lambda p: _run_git("show", f"{a.base}:{p}"), a.repo)
    res["label"] = LABELS[res["grade"]]
    if a.json:
        print(json.dumps(res, ensure_ascii=False, sort_keys=True))
    if a.markdown:
        sys.stdout.write(markdown(res, a.base, a.head))
    if not (a.json or a.markdown):
        print(f"{MARK[res['grade']]} {res['label']} {res['score']}점 ({res['kind']})")
        for p, why in res["reasons"]:
            print(f"  {'+' + str(p) if p else '  '} {why}")
    return 0


if __name__ == "__main__":
    import sys
    sys.exit(standalone())
