// compare_runs.py 결과(before.jsonl·after.jsonl)를 scoring.cjs와 같은 기준으로 채점해 전후 표를 마크다운으로 낸다(#623).
// 실행: node eval/place-extract/compare_summary.cjs <결과 폴더>. API 호출 없음. 두 쪽 모두 끝난 영상만 비교한다.
// recall/precision = 기존(공백 제거 후 포함) 채점, strict_* = scoring.cjs 엄격 채점. 처리 실패(출력 없음)는 채점에서 빼고 따로 센다.
// 정답은 jsonl에 적힌 expected가 아니라 지금의 promptfooconfig.yaml(answers.csv에서 생성)을 영상 번호로 찾아 쓴다 —
// 실행 뒤 정답을 고쳐도(예: 79번) 다시 돌리지 않고 다시 채점할 수 있다. 지금 정답 목록에 없는 영상은 비교에서 뺀다.
// 정답이 0개('장소 없음')인 영상은 recall/precision 평균에 넣지 않고 "출력도 0개면 맞음, 아니면 오탐"으로 따로 센다.
// 이 영상의 처리 실패도 맞음이다(사용자 결정 2026-12-10, ADR 0073) — 처리 실패 칸에는 그대로 센다.
// 정답이 주소뿐인 영상(설정의 answer_address, T76)은 위치로 채점한다: 출력 이름의 카카오 키워드 검색 1위(정답 좌표 반경 20km 안)
// 좌표가 정답 주소 좌표에서 200m(score.py COORD_MATCH_M) 안이면 맞음. 반경 안 결과가 없는 이름은 '위치 못 찾음'(틀림).
// 같은 건물·시장의 다른 가게도 맞음이 될 수 있는 근사치라 본 표 숫자(recall·precision·처리 실패 등)에는 합치지 않고
// 마지막 칸 '위치 채점 맞음 n/전체'에만 센다(ADR 0073). 좌표는 location_coords.py가 채운 캐시(eval/extraction/answer_coords.json·
// name_coords.json)만 읽는다 — 여기서는 API를 부르지 않는다. 캐시에 없는 좌표가 있거나 위치 정보 없이 불리면
// 그 영상은 실패·0점·'장소 없음'으로 세지 않고 비교에서 빼서 표 위에 '위치 채점 대기'로 적는다.
const fs = require('node:fs');
const path = require('node:path');
const {legacyRecall, legacyPrecision, score} = require('./scoring.cjs');

const CONFIG = path.join(__dirname, 'promptfooconfig.yaml');
const ANSWER_COORDS = path.join(__dirname, '..', 'extraction', 'answer_coords.json');
const NAME_COORDS = path.join(__dirname, '..', 'extraction', 'name_coords.json');
const LOCATION_MATCH_M = 200;  // eval/extraction/score.py COORD_MATCH_M과 같은 값
const DESCRIPTION = /^\s*- description: (".*")\s*$/;
const QUOTED = String.raw`"(?:[^"\\]|\\.)*"`;
// answer_address(주소만 정답, 위치 채점)는 있어도 되고 없어도 된다.
const VARS = new RegExp(String.raw`^\s*vars: \{url: (${QUOTED}), expected: (${QUOTED})(?:, answer_address: (${QUOTED}))?\}\s*$`);

const caseNo = c => c.split('-')[0];

// promptfooconfig.yaml의 tests에서 [영상 번호, 정답 이름 배열, 정답 주소(위치 채점일 때만, 아니면 null)].
function parseTests(text) {
    const tests = [];
    let description = null;
    for (const line of text.split(/\r?\n/)) {
        let m;
        if ((m = DESCRIPTION.exec(line))) description = JSON.parse(m[1]);
        else if ((m = VARS.exec(line)) && description) {
            tests.push([caseNo(description), JSON.parse(JSON.parse(m[2])), m[3] ? JSON.parse(m[3]) : null]);
            description = null;
        }
    }
    return tests;
}

// 영상 번호 → 정답 주소(위치 채점 영상만).
const loadAddresses = text => new Map(parseTests(text).filter(t => t[2]).map(([no, , address]) => [no, address]));
// 영상 번호 → 정답 이름 배열. 위치 채점 영상 번호도 같이 들고 다녀(addresses) 위치 정보 없이 불려도 '장소 없음'으로 채점하지 않는다.
function loadExpected(text) {
    const expected = new Map(parseTests(text).map(([no, names]) => [no, names]));
    expected.addresses = loadAddresses(text);
    return expected;
}

function haversineM(a, b) {
    const rad = x => x * Math.PI / 180;
    const h = Math.sin(rad(b[0] - a[0]) / 2) ** 2
        + Math.cos(rad(a[0])) * Math.cos(rad(b[0])) * Math.sin(rad(b[1] - a[1]) / 2) ** 2;
    return 2 * 6371000 * Math.asin(Math.sqrt(h));
}

// 위치 채점. coords = {answers: 주소→[위도,경도]|null, names: 정답 주소→{이름→[위도,경도]|null}}(location_coords.py 캐시).
// 이름 좌표는 정답 주소마다 따로(그 정답 좌표 반경 안 1위) — 다른 영상에서 찾은 같은 이름 좌표는 쓰지 않는다.
// 캐시에 아직 없는 주소·이름이 있거나 coords가 없으면 채점하지 않고 locationError로 표시한다.
function locationScore(output, address, coords) {
    if (!coords) return {locationError: '위치 좌표 없이 채점 호출(locations 없음)'};
    if (!Object.hasOwn(coords.answers, address)) return {locationError: '정답 주소 좌표 없음(location_coords.py 먼저)'};
    const answer = coords.answers[address];
    if (!answer) return {locationError: '카카오에서 정답 주소를 찾지 못함'};
    const names = coords.names[address] || {};
    const unknown = output.filter(name => !Object.hasOwn(names, name));
    if (unknown.length) return {locationError: `출력 이름 좌표 없음(location_coords.py 먼저): ${unknown.join(', ')}`};
    // 정답 지역 안 카카오 결과가 없는 이름(null)은 '위치 못 찾음' — 맞음으로 세지 않는다(틀림).
    const notFound = output.filter(name => !names[name]);
    const near = output.filter(name => names[name] && haversineM(names[name], answer) <= LOCATION_MATCH_M);
    const recall = near.length > 0 ? 1 : 0;
    return {recall, precision: output.length ? near.length / output.length : 1,
        strictRecall: recall, strictPrecision: output.length ? Math.min(near.length, 1) / output.length : 1, nearby: near, notFound};
}

// jsonl의 expected는 JSON 문자열("[\"가야랜드\"]")로 적혀 있다. 배열이 와도 받는다.
const parseNames = v => typeof v === 'string' ? JSON.parse(v) : v;

// location = {address, coords}면 위치 채점, 없으면 이름 채점.
function scored(r, expected, location) {
    const names = expected ?? parseNames(r.expected);
    const base = {...r, expected: location ? [`(주소) ${location.address}`] : names,
        failed: !Array.isArray(r.output), location: Boolean(location)};
    // '장소 없음' 영상의 처리 실패는 맞음(사용자 결정 2026-12-10, ADR 0073) — 처리 실패 칸에는 그대로 센다.
    if (base.failed) return !location && names.length === 0 ? {...base, noPlace: true, falsePositive: false} : base;
    if (location) return {...base, noPlace: false, ...locationScore(r.output, location.address, location.coords)};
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

// 본 표 칸은 이름 채점 영상만 센다. 위치 채점 영상(처리 실패 포함)은 마지막 칸 '맞음/전체'에만 센다(ADR 0073).
function row(label, group, allRows) {
    const located = allRows.filter(r => r.location);
    const rows = allRows.filter(r => !r.location);
    const ok = rows.filter(r => !r.failed && !r.noPlace);
    const noPlace = rows.filter(r => r.noPlace);  // 처리 실패도 포함(맞음으로 셈)
    return `| ${group} | ${label} | ${rows.length} | ${fmt(mean(ok.map(r => r.recall)))} | ${fmt(mean(ok.map(r => r.precision)))} | `
        + `${fmt(mean(defined(ok.map(r => r.strictRecall))))} | ${fmt(mean(defined(ok.map(r => r.strictPrecision))))} | `
        + `${rows.filter(r => r.failed).length} | ${rows.filter(r => r.notPlace).length} | `
        + `${noPlace.filter(r => r.falsePositive).length}/${noPlace.length} | ${fmt(mean(rows.map(r => r.seconds)), 1)} | `
        + `${located.filter(r => !r.failed && r.recall === 1).length}/${located.length} |`;
}

// 장소 없음 영상은 출력 0개·처리 실패를 recall 1로, 오탐을 0으로 본다(판정용). 장소 있는 영상의 처리 실패는 0.
const hit = r => r.noPlace ? (r.falsePositive ? 0 : 1) : r.failed ? 0 : r.recall;
const prec = r => r.noPlace ? (r.falsePositive ? 0 : 1) : r.failed ? 0 : r.precision;

// locations = {addresses: 영상 번호→정답 주소, coords: {answers, names}}. 없으면 loadExpected가 들고 온 위치 채점 영상은
// '장소 없음'으로 채점하지 않고 '위치 채점 대기'로 뺀다.
function summarize(runs, currentExpected, locations) {
    const pick = r => !currentExpected || currentExpected.has(caseNo(r.case));
    const afterCases = new Set(runs.after.filter(pick).map(r => r.case));
    const common = new Set(runs.before.filter(pick).map(r => r.case).filter(c => afterCases.has(c)));
    const addresses = locations ? locations.addresses : currentExpected && currentExpected.addresses;
    const locationOf = c => {
        const address = addresses && addresses.get(caseNo(c));
        return address ? {address, coords: locations && locations.coords} : undefined;
    };
    const byLabel = {};
    for (const label of ['before', 'after']) {
        byLabel[label] = new Map(runs[label].filter(r => common.has(r.case))
            .map(r => [r.case, scored(r, currentExpected && currentExpected.get(caseNo(r.case)), locationOf(r.case))]));
    }
    // 좌표 캐시가 덜 찬 위치 채점 영상은 전후 모두 비교에서 빼고 따로 적는다(0점으로 섞지 않는다).
    const pending = [...common].filter(c => byLabel.before.get(c).locationError || byLabel.after.get(c).locationError);
    const pendingNote = pending.map(c => `${caseNo(c)}(${byLabel.before.get(c).locationError || byLabel.after.get(c).locationError})`);
    for (const c of pending) {
        common.delete(c);
        byLabel.before.delete(c);
        byLabel.after.delete(c);
    }
    const lines = [`비교한 영상: ${common.size}개 (전 ${runs.before.length}, 후 ${runs.after.length} 기록)`];
    if (pending.length) {
        lines.push(`위치 채점 대기 ${pending.length}개(좌표 없음 — 카카오 키로 location_coords.py를 돌린 뒤 다시 채점, `
            + `실패로 세지 않고 비교에서 뺌): ${pendingNote.join(', ')}`);
    }
    lines.push('',
        '| 구분 | 전/후 | 영상 | recall | precision | strict recall | strict precision | 처리 실패 | 장소 영상 아님 | 장소 없음 오탐 | 평균 시간(초) | 위치 채점 맞음 |',
        '|---|---|---|---|---|---|---|---|---|---|---|---|');
    for (const group of ['쇼츠', '릴스', '전체']) {
        for (const label of ['before', 'after']) {
            const rows = [...byLabel[label].values()].filter(r => group === '전체' || kind(r) === group);
            lines.push(row(label === 'before' ? '전(main)' : '후', group, rows));
        }
    }
    lines.push('', '본 표 숫자는 이름 채점 영상만이다. 마지막 칸(위치 채점 맞음 = 200m 안 출력이 있는 영상/위치 채점 영상, 처리 실패·위치 못 찾음은 틀림)은 '
        + '따로 센다 — 위치 채점은 같은 건물·시장의 다른 가게도 맞음이 될 수 있는 근사치다.');
    lines.push('', '바뀐 영상(기존 recall 기준, 처리 실패는 0, 장소 없음 영상은 출력 0개·처리 실패=1·오탐=0, 위치 채점은 200m 안 1곳=1):', '',
        '| 영상 | 정답 | 전 출력 | 후 출력 | 전 recall | 후 recall | 판정 |', '|---|---|---|---|---|---|---|');
    const changed = [];
    for (const c of [...common].sort((a, b) => Number(caseNo(a)) - Number(caseNo(b)))) {
        const b = byLabel.before.get(c), a = byLabel.after.get(c);
        const br = hit(b), ar = hit(a), bp = prec(b), ap = prec(a);
        if (br === ar && bp === ap && b.failed === a.failed) continue;
        const verdict = ar > br ? '새로 맞춤' : ar < br ? '새로 틀림' : ap > bp ? '오탐 줄어듦' : ap < bp ? '오탐 늘어남' : '실패 여부만 바뀜';
        changed.push({no: caseNo(c), verdict});
        const show = r => r.failed ? `실패: ${(r.error || '').slice(0, 60)}`
            : (r.location ? '위치 채점 ' : '') + (r.notPlace ? '장소 아님 ' : '') + JSON.stringify(r.output)
                + (r.notFound && r.notFound.length ? ` 위치 못 찾음: ${r.notFound.join(', ')}` : '');
        lines.push(`| ${caseNo(c)} | ${JSON.stringify(a.expected)} | ${show(b)} | ${show(a)} | ${fmt(br, 2)} | ${fmt(ar, 2)} | ${verdict} |`);
    }
    const missed = [...byLabel.after.values()].filter(r => !r.noPlace && hit(r) < 1)
        .sort((a, b) => Number(caseNo(a.case)) - Number(caseNo(b.case)));
    lines.push('', '후에서도 정답을 다 찾지 못한 영상(기존 recall < 1 또는 처리 실패):', '');
    for (const group of ['쇼츠', '릴스']) {
        const list = missed.filter(r => kind(r) === group).map(r => caseNo(r.case) + (r.location ? '(위치 채점)' : ''));
        lines.push(`- ${group} ${list.length}개: ${list.join(', ') || '없음'}`);
    }
    return {markdown: lines.join('\n'), byLabel, changed, missed: missed.map(r => caseNo(r.case)), pending: pending.map(caseNo)};
}

exports.loadExpected = loadExpected;
exports.loadAddresses = loadAddresses;
exports.locationScore = locationScore;
exports.haversineM = haversineM;
exports.scored = scored;
exports.summarize = summarize;

if (require.main === module) {
    const read = file => fs.existsSync(file)
        ? fs.readFileSync(file, 'utf8').split('\n').filter(l => l.trim()).map(l => JSON.parse(l)) : [];
    const json = file => fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, 'utf8')) : {};
    const dir = process.argv[2];
    const runs = {before: read(path.join(dir, 'before.jsonl')), after: read(path.join(dir, 'after.jsonl'))};
    const config = fs.readFileSync(CONFIG, 'utf8');
    const locations = {addresses: loadAddresses(config), coords: {answers: json(ANSWER_COORDS), names: json(NAME_COORDS)}};
    console.log(summarize(runs, loadExpected(config), locations).markdown);
}
