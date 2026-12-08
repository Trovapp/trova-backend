// compare_runs.py 결과(before.jsonl·after.jsonl)를 scoring.cjs와 같은 기준으로 채점해 전후 표를 마크다운으로 낸다(#623).
// 실행: node eval/place-extract/compare_summary.cjs <결과 폴더>. API 호출 없음. 두 쪽 모두 끝난 영상만 비교한다.
// recall/precision = 기존(공백 제거 후 포함) 채점, strict_* = scoring.cjs 엄격 채점. 처리 실패(출력 없음)는 채점에서 빼고 따로 센다.
const fs = require('node:fs');
const path = require('node:path');
const {legacyRecall, legacyPrecision, score} = require('./scoring.cjs');

const read = file => fs.existsSync(file)
    ? fs.readFileSync(file, 'utf8').split('\n').filter(l => l.trim()).map(l => JSON.parse(l)) : [];
const dir = process.argv[2];
const runs = {before: read(path.join(dir, 'before.jsonl')), after: read(path.join(dir, 'after.jsonl'))};
const afterCases = new Set(runs.after.map(r => r.case));
const common = new Set(runs.before.map(r => r.case).filter(c => afterCases.has(c)));

function scored(r) {
    if (!Array.isArray(r.output)) return {...r, failed: true};
    const output = JSON.stringify(r.output), context = {vars: {expected: JSON.stringify(r.expected)}};
    const strict = score(output, context);
    return {...r, failed: false, recall: legacyRecall(output, context).score, precision: legacyPrecision(output, context).score,
        strictRecall: strict.recall, strictPrecision: strict.precision};
}
const kind = r => r.case.includes('youtube_shorts') ? '쇼츠' : '릴스';
const mean = xs => xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : null;
const fmt = (x, digits = 3) => x === null ? '-' : x.toFixed(digits);

function row(label, group, rows) {
    const ok = rows.filter(r => !r.failed);
    return `| ${group} | ${label} | ${rows.length} | ${fmt(mean(ok.map(r => r.recall)))} | ${fmt(mean(ok.map(r => r.precision)))} | `
        + `${fmt(mean(ok.map(r => r.strictRecall)))} | ${fmt(mean(ok.map(r => r.strictPrecision)))} | `
        + `${rows.filter(r => r.failed).length} | ${rows.filter(r => r.notPlace).length} | ${fmt(mean(rows.map(r => r.seconds)), 1)} |`;
}

const byLabel = {};
for (const label of ['before', 'after']) {
    byLabel[label] = new Map(runs[label].filter(r => common.has(r.case)).map(r => [r.case, scored(r)]));
}
const lines = [`비교한 영상: ${common.size}개 (전 ${runs.before.length}, 후 ${runs.after.length} 기록)`, '',
    '| 구분 | 전/후 | 영상 | recall | precision | strict recall | strict precision | 처리 실패 | 장소 영상 아님 | 평균 시간(초) |',
    '|---|---|---|---|---|---|---|---|---|---|'];
for (const group of ['쇼츠', '릴스', '전체']) {
    for (const label of ['before', 'after']) {
        const rows = [...byLabel[label].values()].filter(r => group === '전체' || kind(r) === group);
        lines.push(row(label === 'before' ? '전(main)' : '후', group, rows));
    }
}
lines.push('', '바뀐 영상(기존 recall 기준, 처리 실패는 0으로 봄):', '',
    '| 영상 | 정답 | 전 출력 | 후 출력 | 전 recall | 후 recall | 판정 |', '|---|---|---|---|---|---|---|');
const order = c => Number(c.split('-')[0]);
for (const c of [...common].sort((a, b) => order(a) - order(b))) {
    const b = byLabel.before.get(c), a = byLabel.after.get(c);
    const br = b.failed ? 0 : b.recall, ar = a.failed ? 0 : a.recall;
    const bp = b.failed ? 0 : b.precision, ap = a.failed ? 0 : a.precision;
    if (br === ar && bp === ap && b.failed === a.failed) continue;
    const verdict = ar > br ? '새로 맞춤' : ar < br ? '새로 틀림' : ap > bp ? '오탐 줄어듦' : ap < bp ? '오탐 늘어남' : '실패 여부만 바뀜';
    const show = r => r.failed ? `실패: ${(r.error || '').slice(0, 60)}` : (r.notPlace ? '장소 아님 ' : '') + JSON.stringify(r.output);
    lines.push(`| ${c.split('-')[0]} | ${JSON.stringify(c && b.expected)} | ${show(b)} | ${show(a)} | ${fmt(br, 2)} | ${fmt(ar, 2)} | ${verdict} |`);
}
console.log(lines.join('\n'));
