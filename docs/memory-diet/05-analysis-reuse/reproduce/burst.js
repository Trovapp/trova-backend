// 5단계(T67, #613) 복사본: 4단계 burst.js와 다른 점은 share()의 SHARE_TAG 한 줄뿐이다.
// 서버 메모리 아끼기 4단계(T59, #599) — 같은 순간에 몰리는 부하. 3단계 flow.js(사용자 흐름)와 달리 생각 시간·흩어 들어오기가 없다.
//
// MODE=click: N명(USERS)이 같은 순간(per-vu-iterations, 모두 같은 startTime)에 같은 화면을 한 번 연다.
//   CASE=home        사용자마다 자기 홈(앱 열기 = 8개 동시 요청, flow.js와 같은 목록). 사용자 1..N.
//   CASE=trip        모두 같은 여행(TRIP_ID, 사용자 1..100이 멤버) 상세 = 5개 동시 요청(flow.js와 같은 목록).
//   CASE=photo       모두 같은 장소 사진(PLACE_ID) 하나. 앱처럼 10초 시간 초과. 캐시 없음/있음은 run_burst.py가 장소를 골라 정한다.
//   CASE=coedit      모두 같은 여행을 동시에 고친다. 홀수 VU = 같은 장소(EDIT_PLACE_ID) 메모, 짝수 VU = day1 장소 순서 바꾸기.
//                    setup()이 여행 상세를 한 번 읽어 장소 버전을 If-Match로 붙인다(모두 같은 화면을 보고 있던 상황). 409는 따로 센다.
//   probe 시나리오: 몰림과 상관없는 사용자(PROBE_USER) 한 명이 1초마다 /api/trips를 부른다. 몰림 PRE_S초 전부터 PROBE_S초 동안.
//     5초 창마다 p95·최대·결과 종류를 남겨, 몰림 전(기준)·몰림 중·몰림 뒤 30초 회복을 본다.
// MODE=share: 영상 공유 K개(USERS)를 같은 순간에 보낸다(POST /api/shares 한 번씩, 분석 완료는 run_burst.py가 DB로 본다).
//   SHARE_KIND=distinct  사용자 SHARE_USER0+0..K-1이 서로 다른 영상. 홀수 번째 인스타그램 릴스, 짝수 번째 유튜브 쇼츠(flow.js와 같은 번갈아).
//   SHARE_KIND=dup_same_user   사용자 SHARE_USER0 한 명이 같은 영상을 K번 동시에.
//   SHARE_KIND=dup_many_users  사용자 SHARE_USER0+0..K-1이 같은 영상을 동시에.
// 결과 JSON: /out/k6-<LABEL>.json(handleSummary). 토큰은 0단계 make_tokens.py가 만든 격리용(운영 값 아님).
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const tokens = JSON.parse(open('/private/tokens.json'));
const MODE = __ENV.MODE || 'click';
const CASE = __ENV.CASE || 'home';
const USERS = Number(__ENV.USERS || 1);
const LABEL = __ENV.LABEL || 'burst';
const TRIP_ID = Number(__ENV.TRIP_ID || 1);
const PLACE_ID = Number(__ENV.PLACE_ID || 7);
const EDIT_PLACE_ID = Number(__ENV.EDIT_PLACE_ID || 1);
const PRE_S = Number(__ENV.PRE_S || 10);
const PROBE_S = Number(__ENV.PROBE_S || 115);
const PROBE_USER = Number(__ENV.PROBE_USER || 300);
const WINDOW_S = 5;
const WINDOWS = Math.ceil(PROBE_S / WINDOW_S);
const SHARE_KIND = __ENV.SHARE_KIND || 'distinct';
const SHARE_USER0 = Number(__ENV.SHARE_USER0 || 201);
const BASE = 'http://app:8080';

const CLASSES = ['ok', 'c409', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout'];
const burstLat = new Trend('lat_burst', true);
const burstCnt = {};
for (const c of CLASSES) burstCnt[c] = new Counter('n_burst_' + c);
const shareStatus = {};
for (const s of ['s200', 's202', 's4xx', 's429', 's503', 's5xx', 'timeout']) shareStatus[s] = new Counter('n_share_' + s);
const probeLat = [];
const probeCnt = [];
for (let w = 0; w < WINDOWS; w++) {
  const k = String(w).padStart(2, '0');
  probeLat.push(new Trend('lat_probe_w' + k, true));
  probeCnt.push({ok: new Counter('n_probe_w' + k + '_ok'), bad: new Counter('n_probe_w' + k + '_bad')});
}
const probeAll = new Trend('lat_probe_all', true);

const scenarios = {};
if (MODE === 'click') {
  // per-vu-iterations: VU를 모두 먼저 만들고 startTime에 함께 출발한다 — "같은 순간에 같은 화면".
  // 홈 8개는 k6 기본 호스트당 6개라 두 번에 나뉜다(각 30초 시간 초과) → 최대 약 60초. 넉넉히 75초.
  scenarios.burst = {executor: 'per-vu-iterations', exec: 'click', vus: USERS, iterations: 1, startTime: `${PRE_S}s`, maxDuration: '75s', gracefulStop: '5s'};
  scenarios.probe = {executor: 'constant-vus', exec: 'probe', vus: 1, duration: `${PROBE_S}s`, gracefulStop: '12s'};
} else {
  scenarios.burst = {executor: 'per-vu-iterations', exec: 'share', vus: USERS, iterations: 1, startTime: '1s', maxDuration: '60s', gracefulStop: '5s'};
}
export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  setupTimeout: '120s',
};

function classify(status) {
  if (status === 0) return 'timeout';
  if (status < 400) return 'ok';
  if (status === 409) return 'c409';
  if (status === 429) return 'c429';
  if (status === 503) return 'c503';
  if (status >= 500) return 'c5xx';
  return 'c4xx';
}

function params(u, timeout, extra) {
  return {
    headers: Object.assign({Authorization: `Bearer ${tokens[u - 1]}`, 'Content-Type': 'application/json'}, extra || {}),
    timeout: timeout || '30s', responseType: 'none',
  };
}

function rec(r) {
  burstCnt[classify(r.status)].add(1);
  burstLat.add(r.timings.duration);
}

export function setup() {
  if (MODE !== 'click' || CASE !== 'coedit') return {};
  // 몰림 전에 여행 상세를 한 번 읽어 장소 버전을 받는다(VU 모두가 같은 화면을 보고 있었다는 가정).
  const r = http.get(`${BASE}/api/trips/${TRIP_ID}`, Object.assign(params(1, '100s'), {responseType: 'text'}));
  const versions = {};
  let day1 = [];
  try {
    const t = JSON.parse(r.body);
    for (const d of t.days || []) {
      for (const p of d.places || []) versions[p.id] = p.version;
      if (d.day === 1) day1 = (d.places || []).map((p) => p.id);
    }
  } catch (e) {
    // 읽지 못하면 If-Match 없이 보낸다(마지막 쓰기 우선). summary에 setup_status로 남는다.
  }
  return {versions, day1, setupStatus: r.status};
}

export function click(data) {
  const i = exec.scenario.iterationInTest; // 0..USERS-1, VU마다 한 번
  const u = (i % 100) + 1;
  if (CASE === 'home') {
    const hu = (i % 299) + 1; // 사용자 1..N(PROBE_USER 300은 빼고)
    const list = ['/api/auth/me', '/api/me/analytics-consent', '/api/notifications', '/api/bookmarks', '/api/trips',
      '/api/trip-drafts/auto', '/api/places', '/api/places/pending'];
    const res = http.batch(list.map((p) => ['GET', BASE + p, null, params(hu)]));
    res.forEach(rec);
  } else if (CASE === 'trip') {
    const list = [`/api/trips/${TRIP_ID}`, `/api/trips/${TRIP_ID}/share-link`, '/api/bookmarks', '/api/bookmarks/folders',
      `/api/trips/${TRIP_ID}/days/1/gap-recommendations`];
    const res = http.batch(list.map((p) => ['GET', BASE + p, null, params(u)]));
    res.forEach(rec);
  } else if (CASE === 'photo') {
    // 앱 시간 초과 10초. 캐시를 미리 채울 때(run_burst.py prime)만 PHOTO_TIMEOUT을 길게 준다.
    rec(http.get(`${BASE}/api/trip-places/${PLACE_ID}/photos`, params(u, __ENV.PHOTO_TIMEOUT || '10s')));
  } else if (CASE === 'coedit') {
    const versions = (data && data.versions) || {};
    const ifMatch = (pid) => (versions[pid] !== undefined ? {'If-Match': `"${versions[pid]}"`} : {});
    if (i % 2 === 0) {
      rec(http.patch(`${BASE}/api/trip-places/${EDIT_PLACE_ID}/details`, JSON.stringify({memo: `t59-${LABEL}-u${u}`}),
        params(u, '30s', ifMatch(EDIT_PLACE_ID))));
    } else {
      const day1 = (data && data.day1 && data.day1.length) ? data.day1 : [EDIT_PLACE_ID];
      const pid = day1[i % day1.length];
      rec(http.patch(`${BASE}/api/trip-places/${pid}/order`, JSON.stringify({direction: i % 4 === 1 ? 'UP' : 'DOWN'}),
        params(u, '30s', ifMatch(pid))));
    }
  }
}

export function probe() {
  const t0 = Date.now();
  const r = http.get(`${BASE}/api/trips`, params(PROBE_USER, '10s'));
  // 창은 요청을 보낸 시각 기준(시나리오 시작부터 5초 단위). 몰림은 PRE_S초에 출발한다.
  const w = Math.min(WINDOWS - 1, Math.floor((t0 - exec.scenario.startTime) / 1000 / WINDOW_S));
  probeLat[w].add(r.timings.duration);
  probeAll.add(r.timings.duration);
  (r.status > 0 && r.status < 400 ? probeCnt[w].ok : probeCnt[w].bad).add(1);
  const rest = 1 - (Date.now() - t0) / 1000;
  if (rest > 0) sleep(rest);
}

export function share() {
  const i = exec.scenario.iterationInTest;
  let u = SHARE_USER0 + i;
  let url;
  // 5단계(#613): SHARE_TAG를 주면 영상 주소를 그 라벨로 만든다 — 늦게 공유(dup_many_users_late)가 앞 경우와 같은 영상을 보내게.
  const tag = (__ENV.SHARE_TAG || LABEL).replace(/[^A-Za-z0-9]/g, '');
  if (SHARE_KIND === 'distinct') {
    url = i % 2 === 0 ? `https://www.instagram.com/reel/t59${tag}v${i}/` : `https://www.youtube.com/shorts/t59${tag}v${i}`;
  } else {
    if (SHARE_KIND === 'dup_same_user') u = SHARE_USER0;
    url = `https://www.youtube.com/shorts/t59${tag}same`;
  }
  const r = http.post(`${BASE}/api/shares`, JSON.stringify({url}), params(u, '30s'));
  rec(r);
  const s = r.status;
  const k = s === 0 ? 'timeout' : s === 200 ? 's200' : s === 202 ? 's202' : s === 429 ? 's429' : s === 503 ? 's503' : s >= 500 ? 's5xx' : 's4xx';
  shareStatus[k].add(1);
}

export function handleSummary(data) {
  const out = {};
  out[`/out/k6-${LABEL}.json`] = JSON.stringify(Object.assign({setup: data.setup_data || null}, data));
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  out.stdout = `${LABEL}: mode=${MODE} case=${CASE} n=${USERS} reqs=${CLASSES.reduce((a, c) => a + v('n_burst_' + c, 'count'), 0)} ` +
    `p95=${v('lat_burst', 'p(95)').toFixed(0)}ms max=${v('lat_burst', 'max').toFixed(0)}ms ok=${v('n_burst_ok', 'count')} ` +
    `409=${v('n_burst_c409', 'count')} 503=${v('n_burst_c503', 'count')} 5xx=${v('n_burst_c5xx', 'count')} timeout=${v('n_burst_timeout', 'count')} ` +
    `probe_p95=${v('lat_probe_all', 'p(95)').toFixed(0)}ms\n`;
  return out;
}
