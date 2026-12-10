// compare_summary.cjs 회귀 검사(#623). 실행: node eval/place-extract/test_compare_summary.cjs (API 호출 없음)
const assert = require('node:assert/strict');
const {loadExpected, scored, summarize} = require('./compare_summary.cjs');

const rec = (no, output, expected, extra = {}) => ({case: `${no}-youtube_shorts-테스트`, output,
    expected: JSON.stringify(expected), seconds: 10, notPlace: false, ...extra});

// jsonl의 expected는 JSON 문자열이다 — 두 번 인코딩하지 않고 채점한다(전에는 모든 영상에서 멈췄다).
const normal = scored(rec(1, ['가야랜드'], ['가야랜드']));
assert.equal(normal.recall, 1);
assert.equal(normal.strictRecall, 1);

// 출력이 빈 배열이어도 멈추지 않는다.
const empty = scored(rec(2, [], ['가야랜드']));
assert.equal(empty.failed, false);
assert.equal(empty.recall, 0);
assert.equal(empty.precision, 1);

// 정답 0개('장소 없음'): 출력도 0개면 맞음, 아니면 오탐. recall 평균에는 넣지 않는다.
assert.deepEqual([scored(rec(3, [], [])).noPlace, scored(rec(3, [], [])).falsePositive], [true, false]);
assert.equal(scored(rec(3, ['부산'], [])).falsePositive, true);
assert.equal(scored(rec(3, ['부산'], [])).recall, undefined);

// 처리 실패(출력 null)는 채점하지 않는다.
assert.equal(scored(rec(4, null, [])).failed, true);

// 빈 이름이 섞이면 엄격 채점만 빼고 기존 채점은 남긴다.
const blank = scored(rec(5, ['가야랜드', ''], ['가야랜드']));
assert.equal(blank.strictError, true);
assert.equal(blank.recall, 1);

// 정답은 현재 promptfooconfig에서 영상 번호로 찾는다 — jsonl의 옛 정답(79번 '장소 없음')을 덮어쓴다.
const config = [
    '  - description: "79-youtube_shorts-순천"',
    '    vars: {url: "https://www.youtube.com/shorts/x", expected: "[\\"순고후문호떡\\"]"}',
    '  - description: "40-youtube_shorts-강릉"',
    '    vars: {url: "https://www.youtube.com/shorts/y", expected: "[]"}',
].join('\n');
const current = loadExpected(config);
assert.deepEqual(current.get('79'), ['순고후문호떡']);
assert.deepEqual(current.get('40'), []);
const runs = {
    before: [rec(79, [], []), rec(40, [], []), rec(56, ['어딘가'], [])],
    after: [rec(79, ['순고후문호떡'], []), rec(40, ['강릉'], []), rec(56, ['어딘가'], [])],
};
const summary = summarize(runs, current);
assert.equal(summary.byLabel.after.get('79-youtube_shorts-테스트').recall, 1);
assert.equal(summary.byLabel.after.has('56-youtube_shorts-테스트'), false);  // 지금 정답 목록에 없는 영상은 뺀다
assert.deepEqual(summary.changed, [{no: '40', verdict: '새로 틀림'}, {no: '79', verdict: '새로 맞춤'}]);
assert.deepEqual(summary.missed, []);  // 장소 없음 영상의 오탐은 '놓친 영상'이 아니라 오탐 칸에 센다
assert.deepEqual(summarize({before: [rec(79, [], [])], after: [rec(79, null, [])]}, current).missed, ['79']);
assert.match(summary.markdown, /\| 쇼츠 \| 후 \| 2 \| 1\.000 \| 1\.000 \| 1\.000 \| 1\.000 \| 0 \| 0 \| 1\/1 \|/);

// T76 빈 정답('장소 없음', 71·75·77·84·85·86 등): 출력 0개 = 맞음, 장소 아님(NOT_PLACE → 빈 출력) = 맞음, 장소를 내면 오탐.
assert.deepEqual([scored(rec(71, [], [])).noPlace, scored(rec(71, [], [])).falsePositive], [true, false]);
const notPlace = scored(rec(75, [], [], {notPlace: true}));
assert.deepEqual([notPlace.failed, notPlace.noPlace, notPlace.falsePositive], [false, true, false]);
assert.equal(scored(rec(77, ['통영중앙시장'], [])).falsePositive, true);
// 사용자 결정(2026-12-10, "분석을 못 하면 결국엔 성공"): 장소 없음 영상의 처리 실패도 맞음(오탐 아님).
// 단 처리 실패 칸에는 그대로 센다(숨기지 않음).
const failedNoPlace = scored(rec(84, null, []));
assert.deepEqual([failedNoPlace.failed, failedNoPlace.noPlace, failedNoPlace.falsePositive], [true, true, false]);
const npConfig = [
    '  - description: "84-youtube_shorts-a"', '    vars: {url: "u", expected: "[]"}',
    '  - description: "85-youtube_shorts-b"', '    vars: {url: "u", expected: "[\\"가야랜드\\"]"}',
].join('\n');
const npSummary = summarize({before: [rec(84, [], []), rec(85, ['가야랜드'], [])],
    after: [rec(84, null, []), rec(85, null, [])]}, loadExpected(npConfig));
// 처리 실패 2(84·85 둘 다), 장소 없음 오탐 0/1(84는 맞음), recall 평균은 85(처리 실패)를 빼고 없음.
assert.match(npSummary.markdown, /\| 쇼츠 \| 후 \| 2 \| - \| - \| - \| - \| 2 \| 0 \| 0\/1 \|/);
assert.deepEqual(npSummary.missed, ['85']);  // 장소 있는 영상의 처리 실패는 지금처럼 틀림
// 84는 전(출력 0개)·후(처리 실패) 모두 맞음 — 판정은 그대로, 실패 여부만 바뀜.
assert.deepEqual(npSummary.changed, [{no: '84', verdict: '실패 여부만 바뀜'}, {no: '85', verdict: '새로 틀림'}]);

// T76 위치 채점(주소만 정답, 56·90·95·96·98): 가짜 좌표 캐시로.
const {loadAddresses, locationScore, haversineM} = require('./compare_summary.cjs');
const ANSWER = [36.3320, 127.4340];
const coords = {
    answers: {'대전 동구 역전시장길 54': ANSWER, '못찾는주소': null},
    names: {
        '역전시장': [36.3320 + 0.0010, 127.4340],  // 약 111m — 200m 안
        '대전역': [36.3320 + 0.0030, 127.4340],   // 약 334m — 200m 밖
        '없는가게': null,                          // 카카오 결과 없음
    },
};
assert.ok(Math.abs(haversineM(ANSWER, coords.names['역전시장']) - 111) < 2);
const inside = locationScore(['역전시장'], '대전 동구 역전시장길 54', coords);
assert.deepEqual([inside.recall, inside.precision, inside.strictRecall, inside.strictPrecision], [1, 1, 1, 1]);
const outside = locationScore(['대전역'], '대전 동구 역전시장길 54', coords);
assert.deepEqual([outside.recall, outside.precision], [0, 0]);
const mixed = locationScore(['역전시장', '대전역'], '대전 동구 역전시장길 54', coords);
assert.deepEqual([mixed.recall, mixed.precision], [1, 0.5]);
const twoNear = locationScore(['역전시장', '역전시장'], '대전 동구 역전시장길 54', coords);
assert.deepEqual([twoNear.precision, twoNear.strictPrecision], [1, 0.5]);  // 정답 1곳 — 엄격은 1번만 대응
const noKakao = locationScore(['없는가게'], '대전 동구 역전시장길 54', coords);
assert.deepEqual([noKakao.recall, noKakao.precision, noKakao.locationError], [0, 0, undefined]);
assert.deepEqual([locationScore([], '대전 동구 역전시장길 54', coords).recall, locationScore([], '대전 동구 역전시장길 54', coords).precision], [0, 1]);
assert.match(locationScore(['처음보는이름'], '대전 동구 역전시장길 54', coords).locationError, /출력 이름 좌표 없음/);
assert.match(locationScore(['역전시장'], '캐시에없는주소', coords).locationError, /정답 주소 좌표 없음/);
assert.match(locationScore(['역전시장'], '못찾는주소', coords).locationError, /정답 주소를 찾지 못함/);

const locConfig = [
    '  - description: "56-youtube_shorts-대전"',
    '    vars: {url: "https://www.youtube.com/shorts/a", expected: "[]", answer_address: "대전 동구 역전시장길 54"}',
    '  - description: "1-youtube_shorts-김해"',
    '    vars: {url: "https://www.youtube.com/shorts/b", expected: "[\\"가야랜드\\"]"}',
    '  - description: "71-youtube_shorts-전주"',
    '    vars: {url: "https://www.youtube.com/shorts/c", expected: "[]"}',
].join('\n');
const locExpected = loadExpected(locConfig);
assert.deepEqual([...locExpected.keys()], ['56', '1', '71']);
assert.deepEqual([...loadAddresses(locConfig)], [['56', '대전 동구 역전시장길 54']]);
const locations = {addresses: loadAddresses(locConfig), coords};
const locRuns = {
    before: [rec(56, ['대전역'], []), rec(1, ['가야랜드'], []), rec(71, [], [])],
    after: [rec(56, ['역전시장'], []), rec(1, ['가야랜드'], []), rec(71, [], [])],
};
const locSummary = summarize(locRuns, locExpected, locations);
const loc56 = locSummary.byLabel.after.get('56-youtube_shorts-테스트');
assert.deepEqual([loc56.location, loc56.noPlace, loc56.recall], [true, false, 1]);  // 빈 정답('장소 없음')으로 채점하지 않는다
assert.deepEqual(locSummary.changed, [{no: '56', verdict: '새로 맞춤'}]);
// 위치 채점 영상도 recall 평균에 합친다(56: 1, 1: 1 → 1.000), 위치 채점 맞음 칸 1/1, 장소 없음 0/1.
assert.match(locSummary.markdown, /\| 쇼츠 \| 후 \| 3 \| 1\.000 \| 1\.000 \| 1\.000 \| 1\.000 \| 0 \| 0 \| 0\/1 \| 10\.0 \| 1\/1 \|/);
assert.match(locSummary.markdown, /\| 쇼츠 \| 전\(main\) \| 3 \| 0\.500 \| 0\.500 \| .* \| 0\/1 \|$/m);
assert.match(locSummary.markdown, /\| 56 \| \["\(주소\) 대전 동구 역전시장길 54"\] \| 위치 채점 \["대전역"\] \| 위치 채점 \["역전시장"\]/);
// 좌표 캐시가 없으면(카카오 키 없음 등) 0점·실패로 섞지 않고 비교에서 빼서 '위치 채점 대기'로 적는다.
const pendingSummary = summarize({before: [rec(56, ['처음보는이름'], [])], after: [rec(56, ['역전시장'], [])]}, locExpected, locations);
assert.deepEqual(pendingSummary.pending, ['56']);
assert.equal(pendingSummary.byLabel.after.size, 0);
assert.match(pendingSummary.markdown, /위치 채점 대기 1개\(.*\): 56\(출력 이름 좌표 없음/);
assert.match(pendingSummary.markdown, /\| 쇼츠 \| 후 \| 0 \| .* \| 0 \| 0 \| 0\/0 \| - \| 0\/0 \|/);  // 처리 실패 0
// 캐시 파일이 아예 없을 때(키 없이 location_coords.py를 못 돌림): 정답 주소 좌표도 없음 → 대기.
const noCache = summarize(locRuns, locExpected, {addresses: loadAddresses(locConfig), coords: {answers: {}, names: {}}});
assert.deepEqual(noCache.pending, ['56']);
assert.match(noCache.markdown, /위치 채점 대기 1개\(.*\): 56\(정답 주소 좌표 없음/);
// 위치 정보를 넘기지 않으면(옛 호출) 기존처럼 이름 채점이다.
assert.equal(summarize(locRuns, locExpected).byLabel.after.get('56-youtube_shorts-테스트').noPlace, true);
console.log('compare_summary checks passed');
