// compare_runs.py 결과(before.jsonl·after.jsonl)를 scoring.cjs와 같은 기준으로 채점해 전후 표를 마크다운으로 낸다(#623).
// 실행: node eval/place-extract/compare_summary.cjs <결과 폴더>. API 호출 없음. 두 쪽 모두 끝난 영상만 비교한다.
// recall/precision = 기존(공백 제거 후 포함) 채점, strict_* = scoring.cjs 엄격 채점. 처리 실패(출력 없음)는 채점에서 빼고 따로 센다.
// 정답은 jsonl에 적힌 expected가 아니라 지금의 promptfooconfig.yaml(answers.csv에서 생성)을 영상 번호로 찾아 쓴다 —
// 실행 뒤 정답을 고쳐도(예: 79번) 다시 돌리지 않고 다시 채점할 수 있다. 지금 정답 목록에 없는 영상은 비교에서 뺀다.
// 정답이 0개('장소 없음')인 영상은 recall/precision 평균에 넣지 않고 "출력도 0개면 맞음, 아니면 오탐"으로 따로 센다.
const fs = require('node:fs');
const path = require('node:path');
const {legacyRecall, legacyPrecision, score} = require('./scoring.cjs');

const CONFIG = path.join(__dirname, 'promptfooconfig.yaml');
const DESCRIPTION = /^\s*- description: (".*")\s*$/;
const VARS = /^\s*vars: \{url: (".*?"), expected: (".*")\}\s*$/;

const caseNo = c => c.split('-')[0];

// promptfooconfig.yaml의 tests에서 영상 번호 → 정답 이름 배열.
function loadExpected(text) {
    const expected = new Map();
    let description = null;
    for (const line of text.split(/\r?\n/)) {
        let m;
        if ((m = DESCRIPTION.exec(line))) description = JSON.parse(m[1]);
        else if ((m = VARS.exec(line)) && description) {
            expected.set(caseNo(description), JSON.parse(JSON.parse(m[2])));
            description = null;
        }
    }
    return expected;
}

// jsonl의 expected는 JSON 문자열("[\"가야랜드\"]")로 적혀 있다. 배열이 와도 받는다.
const parseNames = v => typeof v === 'string' ? JSON.parse(v) : v;

function scored(r, expected) {
    const names = expected ?? parseNames(r.expected);
    const base = {...r, expected: names, failed: !Array.isArray(r.output)};
    if (base.failed) return base;
    if (names.length === 0) {
        // '장소 없음' 영상: 엄격 채점 대신 출력 0개면 맞음, 아니면 오탐.
        return {...base, noPlace: true, falsePositive: r.output.length > 0};
    }
    const output = JSON.stringify(r.output), context = {vars: {expected: JSON.stringify(names)}};
    const result = {...base, noPlace: false,
        recall: legacyRecall(output, context).score, precision: legacyPrecision(output, context).score};
    try {
        const strict = score(output, context);
        result.strictRecall = strict.recall;
        result.strictPrecision = strict.precision;
    } catch (error) {
        result.strictError = true;  // 빈 이름 등 — 엄격 채점만 빼고 기존 채점은 남긴다
    }
    return result;
}

const kind = r => r.case.includes('youtube_shorts') ? '쇼츠' : '릴스';
const mean = xs => xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : null;
const fmt = (x, digits = 3) => x === null ? '-' : x.toFixed(digits);
const defined = xs => xs.filter(x => x !== undefined);

function row(label, group, rows) {
    const ok = rows.filter(r => !r.failed && !r.noPlace);
    const noPlace = rows.filter(r => !r.failed && r.noPlace);
    return `| ${group} | ${label} | ${rows.length} | ${fmt(mean(ok.map(r => r.recall)))} | ${fmt(mean(ok.map(r => r.precision)))} | `
        + `${fmt(mean(defined(ok.map(r => r.strictRecall))))} | ${fmt(mean(defined(ok.map(r => r.strictPrecision))))} | `
        + `${rows.filter(r => r.failed).length} | ${rows.filter(r => r.notPlace).length} | `
        + `${noPlace.filter(r => r.falsePositive).length}/${noPlace.length} | ${fmt(mean(rows.map(r => r.seconds)), 1)} |`;
}

// 장소 없음 영상은 출력 0개를 recall 1로, 오탐을 0으로 본다(판정용).
const hit = r => r.failed ? 0 : r.noPlace ? (r.falsePositive ? 0 : 1) : r.recall;
const prec = r => r.failed ? 0 : r.noPlace ? (r.falsePositive ? 0 : 1) : r.precision;

function summarize(runs, currentExpected) {
    const pick = r => !currentExpected || currentExpected.has(caseNo(r.case));
    const afterCases = new Set(runs.after.filter(pick).map(r => r.case));
    const common = new Set(runs.before.filter(pick).map(r => r.case).filter(c => afterCases.has(c)));
    const byLabel = {};
    for (const label of ['before', 'after']) {
        byLabel[label] = new Map(runs[label].filter(r => common.has(r.case))
            .map(r => [r.case, scored(r, currentExpected && currentExpected.get(caseNo(r.case)))]));
    }
    const lines = [`비교한 영상: ${common.size}개 (전 ${runs.before.length}, 후 ${runs.after.length} 기록)`, '',
        '| 구분 | 전/후 | 영상 | recall | precision | strict recall | strict precision | 처리 실패 | 장소 영상 아님 | 장소 없음 오탐 | 평균 시간(초) |',
        '|---|---|---|---|---|---|---|---|---|---|---|'];
    for (const group of ['쇼츠', '릴스', '전체']) {
        for (const label of ['before', 'after']) {
            const rows = [...byLabel[label].values()].filter(r => group === '전체' || kind(r) === group);
            lines.push(row(label === 'before' ? '전(main)' : '후', group, rows));
        }
    }
    lines.push('', '바뀐 영상(기존 recall 기준, 처리 실패는 0, 장소 없음 영상은 출력 0개=1·오탐=0):', '',
        '| 영상 | 정답 | 전 출력 | 후 출력 | 전 recall | 후 recall | 판정 |', '|---|---|---|---|---|---|---|');
    const changed = [];
    for (const c of [...common].sort((a, b) => Number(caseNo(a)) - Number(caseNo(b)))) {
        const b = byLabel.before.get(c), a = byLabel.after.get(c);
        const br = hit(b), ar = hit(a), bp = prec(b), ap = prec(a);
        if (br === ar && bp === ap && b.failed === a.failed) continue;
        const verdict = ar > br ? '새로 맞춤' : ar < br ? '새로 틀림' : ap > bp ? '오탐 줄어듦' : ap < bp ? '오탐 늘어남' : '실패 여부만 바뀜';
        changed.push({no: caseNo(c), verdict});
        const show = r => r.failed ? `실패: ${(r.error || '').slice(0, 60)}` : (r.notPlace ? '장소 아님 ' : '') + JSON.stringify(r.output);
        lines.push(`| ${caseNo(c)} | ${JSON.stringify(a.expected)} | ${show(b)} | ${show(a)} | ${fmt(br, 2)} | ${fmt(ar, 2)} | ${verdict} |`);
    }
    const missed = [...byLabel.after.values()].filter(r => !r.noPlace && hit(r) < 1)
        .sort((a, b) => Number(caseNo(a.case)) - Number(caseNo(b.case)));
    lines.push('', '후에서도 정답을 다 찾지 못한 영상(기존 recall < 1 또는 처리 실패):', '');
    for (const group of ['쇼츠', '릴스']) {
        const list = missed.filter(r => kind(r) === group).map(r => caseNo(r.case));
        lines.push(`- ${group} ${list.length}개: ${list.join(', ') || '없음'}`);
    }
    return {markdown: lines.join('\n'), byLabel, changed, missed: missed.map(r => caseNo(r.case))};
}

exports.loadExpected = loadExpected;
exports.scored = scored;
exports.summarize = summarize;

if (require.main === module) {
    const read = file => fs.existsSync(file)
        ? fs.readFileSync(file, 'utf8').split('\n').filter(l => l.trim()).map(l => JSON.parse(l)) : [];
    const dir = process.argv[2];
    const runs = {before: read(path.join(dir, 'before.jsonl')), after: read(path.join(dir, 'after.jsonl'))};
    console.log(summarize(runs, loadExpected(fs.readFileSync(CONFIG, 'utf8'))).markdown);
}
