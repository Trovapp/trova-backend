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
console.log('compare_summary checks passed');
