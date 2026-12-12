// 서버 메모리 아끼기 7단계(T83) 단계 부하 — 조회 사용자 + 사진 새 검색(실제 카카오 + Gemini). 영상 분석 접수는 실행기(run_t83.py)가 한다.
// r28·r29(운영 릴스 분석 + 조회 사용자)와 같은 조합을 복제에서: 조회 화면은 monitoring/limit/load.js(운영 부하에 쓴 화면 목록)를 따른다.
// 외부 API를 부르는 화면(여행 장소 상세·빈 시간 추천·대안 장소·저장 장소 사진 = Google)은 넣지 않는다 — Google 0회.
// 사진은 실제 국내 장소(places 1~40)의 /api/places/{id}/photos 하나씩(회차 안에서 같은 장소를 두 번 새로 찾지 않음).
// 실행기는 분석이 다 끝나면 k6 REST(/v1/status)로 멈춘다. DURATION은 그래도 안 끝날 때의 상한.
// env: BASE, USERS, DURATION, PHOTOS, PHOTO_FIRST, PHOTO_START, PHOTO_READY_CAP_S, LABEL
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const tokens = JSON.parse(open('/private/tokens.json'));
const BASE = __ENV.BASE || 'http://app:8080';
const USERS = parseInt(__ENV.USERS || '10', 10);
const PHOTOS = parseInt(__ENV.PHOTOS || '0', 10);
const PHOTO_FIRST = parseInt(__ENV.PHOTO_FIRST || '1', 10);
const DURATION = __ENV.DURATION || '20m';

// 운영 부하(load.js)의 화면 비율. TRIP = 자기 여행 상세.
const SCREENS = ['/api/places', '/api/places', '/api/places', '/api/trips', '/api/trips', 'TRIP', 'TRIP',
  '/api/bookmarks', '/api/bookmarks/folders', '/api/notifications', '/api/places/pending', '/api/auth/me', '/api/users/me'];

const KINDS = ['browse', 'photo'];
const n = {};
const lat = {};
for (const k of KINDS) {
  for (const c of ['ok', 'c503', 'c5xx', 'timeout', 'other', 'retry_after']) n[`${k}_${c}`] = new Counter(`n_${k}_${c}`);
  lat[k] = new Trend(`lat_${k}`, true);
}

const scenarios = {};
if (USERS > 0) {
  scenarios.browse = { executor: 'constant-vus', exec: 'browse', vus: USERS, duration: DURATION, gracefulStop: '30s' };
} else if (PHOTOS <= 0) {
  // 조용한 단계(T87: 사용자 0·사진 0, 분석만): constant-vus는 vus 0을 받지 않고 시나리오가 없으면 k6가 시작하지 않는다.
  // 요청 없이 기다리기만 하는 1 VU를 둬서 실행기가 REST로 멈출 때까지(또는 DURATION) 살아 있게 한다. 조회 수는 0으로 남는다.
  scenarios.idle = { executor: 'constant-vus', exec: 'idle', vus: 1, duration: DURATION, gracefulStop: '5s' };
}
if (PHOTOS > 0) {
  scenarios.photo = { executor: 'shared-iterations', exec: 'photo', vus: PHOTOS, iterations: PHOTOS,
    startTime: __ENV.PHOTO_START || '20s', maxDuration: '10m', gracefulStop: '30s' };
}
export const options = { scenarios, summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  insecureSkipTLSVerify: false, discardResponseBodies: true };

function count(kind, r) {
  lat[kind].add(r.timings.duration);
  if (r.status === 0) n[`${kind}_timeout`].add(1);
  else if (r.status === 503) {
    n[`${kind}_c503`].add(1);
    if (r.headers['Retry-After']) n[`${kind}_retry_after`].add(1);
  } else if (r.status >= 500) n[`${kind}_c5xx`].add(1);
  else if (r.status >= 200 && r.status < 300) n[`${kind}_ok`].add(1);
  else n[`${kind}_other`].add(1);
}

function auth(user) {
  return { headers: { Authorization: `Bearer ${tokens[user - 1]}` } };
}

export function browse() {
  const user = 1 + ((exec.vu.idInTest - 1) % 100); // 조회 사용자 1~100
  let path = SCREENS[Math.floor(Math.random() * SCREENS.length)];
  if (path === 'TRIP') path = `/api/trips/${user}`;
  const r = http.get(`${BASE}${path}`, Object.assign(auth(user), { timeout: '30s', tags: { name: path.replace(/\/\d+$/, '/{id}') } }));
  count('browse', r);
  sleep(1 + Math.random() * 2);
}

export function idle() {
  sleep(5);
}

// 결과 JSON: /out/k6-<LABEL>.json. REST로 멈춰도 handleSummary는 불린다(멈춘 시점까지의 수).
export function handleSummary(data) {
  const out = { stdout: '' };
  out[`/out/k6-${__ENV.LABEL || 'run'}.json`] = JSON.stringify(data);
  return out;
}

// 사진 준비 시간: 첫 요청부터 Retry-After를 따라 다시 물어 처음 2xx를 받기까지(ADR 0066: 503이면 검색은 뒤에서 끝나 저장된다).
// ABBA 1차는 한 번만 다시 물어(첫 요청 + 8초 뒤) 4/4가 503이었지만, 그 검색은 0.125 CPU에서 20~75초 걸려 끝나 저장됐다 —
// "사진 성공 0"이 "사진이 끝내 안 나옴"이 아니었다. 그래서 상한(PHOTO_READY_CAP_S)까지 따라가 준비 시간을 잰다.
const PHOTO_READY_CAP_S = parseInt(__ENV.PHOTO_READY_CAP_S || '120', 10);
const photoReady = new Trend('lat_photo_ready', true);
const photoFirstOk = new Counter('n_photo_first_ok');
const photoReadyCount = new Counter('n_photo_ready');
const photoNotReady = new Counter('n_photo_not_ready');

export function photo() {
  const i = exec.scenario.iterationInTest;
  const placeId = PHOTO_FIRST + i;
  const user = 101 + (i % 100); // 사진 사용자 101~200(조회 사용자와 따로 — 사용자 한도가 섞이지 않게)
  const params = Object.assign(auth(user), { timeout: '30s', tags: { name: '/api/places/{id}/photos' } });
  const started = Date.now();
  let r = http.get(`${BASE}/api/places/${placeId}/photos`, params);
  count('photo', r);
  if (r.status >= 200 && r.status < 300) photoFirstOk.add(1);
  while (r.status === 503) {
    // 앱처럼 Retry-After만큼 기다렸다 다시(상한 30초씩). 전체 상한을 넘을 것 같으면 멈춘다.
    const wait = Math.min(30, parseInt(r.headers['Retry-After'] || '5', 10) || 5);
    if ((Date.now() - started) / 1000 + wait > PHOTO_READY_CAP_S) break;
    sleep(wait);
    r = http.get(`${BASE}/api/places/${placeId}/photos`, params);
    count('photo', r);
  }
  if (r.status >= 200 && r.status < 300) {
    photoReadyCount.add(1);
    photoReady.add(Date.now() - started);
  } else {
    photoNotReady.add(1);
  }
}
