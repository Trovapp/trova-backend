// T107(2026-12-25)은 12월 15일 T91 flow.js를 복사해 기록만 더했다. 요청·비율·순서·생각 시간·시간 초과는 그대로다.
//  - 홈 요청 8개를 요청별로도 잰다(lat_home_<이름>, n_home_<이름>_<분류>). 묶음(lat_home)은 그대로 남긴다.
//  - 상태 0(응답 없음)을 k6 오류 코드로 나눠 센다: 1050(요청 시간 초과)은 n_status0_timeout, 나머지(연결 끊김 등)는 n_status0_other.
//    판정의 '응답 없음'은 12월 15일처럼 상태 0 전체다. 나눈 값은 원인을 읽는 데만 쓴다.
//
// 10단계(T88)는 1단계 파일(01-jvm-flags/reproduce/flow.js)을 복사해 한 곳만 바꿨다: 흐름 안 영상 공유 비율을 SHARE_RATIO
// (기본 0.05 = 1단계 그대로)로 뺐다. 10단계 측정은 SHARE_RATIO=0으로 흐름 안 공유를 끄고, 영상 분석은 단계마다 사용자 10명당
// 1개(최대 5)를 burst.js로 같은 순간에 보낸다(분석 수를 단계마다 고정하려고). 그 밖의 비율·순서·시간 초과는 1단계와 같다.
//
// 서버 메모리 아끼기 1단계(T55) — '진짜 사람 같은' 사용자 흐름 부하. 단위는 VU가 아니라 동시 접속 사용자 수(USERS)다.
//
// 근거(README "부하 — 사용자 흐름"):
//  - 화면 순서와 화면마다 부르는 API: 앱 레포 origin/main(f7addea)의 HomeScreen(useQuery 5개), MainTabs(pending 폴링 5초),
//    useTripDetailState(여행·공유 링크·북마크·폴더·빈 시간 추천), tripStream(SSE), usePlacePhotos(사진 10초 시간 초과).
//  - 기능 비율: PostHog 30일(사용자 3명·26건 — 표본이 매우 적어 보조로만): 대안 열기 6·검색 5, 대화 4, 영상 분석 1, 공유 링크 1.
//  - 운영 Grafana uri 비율은 쓰지 않았다: 7일 53.7만 건 중 52.5만 건이 7개 시간대(부하 시험)에 몰린 places·bookmarks·trips 조회다.
//  - 생각 시간 3~15초, 세션 사이 5~20초, 세션당 장소 1~3곳: 추정(실측 근거 없음).
//
// 사용자 한 명(= VU 하나)의 세션:
//  앱 열기(홈 API 8개 동시) → 생각 → [85%] 여행 상세(5개 동시) → 장소 1~3곳(상세+사진 동시, 30% 메모 수정, 10% 순서 바꾸기)
//  → [20%, 일수 2일 이상] 다른 날 빈 시간 추천 → [15%] 대안 찾기 → [5%] 영상 공유 + 진행 목록 폴링 3번(5초)
//  → 세션 끝, 5~20초 뒤 다시 앱을 연다.
// SSE(/api/trips/{id}/events)는 여행 화면을 열었는지와 상관없이 별도 시나리오 'sse'가 USERS×SSE_RATIO 연결을 20~90초씩 유지·재연결한다.
// HEAVY=0(예열): 사진·장소 상세(요약)·대안·공유를 빼고 조회·메모만.
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

// T91(운영)에서 바꾼 곳은 네 가지뿐이다: 주소(BASE), 토큰 파일(TOKENS, 레포 밖 600 파일), 결과 폴더(OUT),
// 여행 id(운영은 사용자 번호와 여행 id가 다르므로 토큰 파일의 tripId). 비율·순서·생각 시간·시간 초과는 T88과 같다.
const tokenRows = JSON.parse(open(__ENV.TOKENS));
const tokens = tokenRows.map((r) => r.token);
const trips = tokenRows.map((r) => r.tripId);
const USERS = Number(__ENV.USERS || 1);
const SSE_RATIO = Number(__ENV.SSE_RATIO || 0.6);
const SSE_USERS = Math.max(0, Math.round(USERS * SSE_RATIO));
const HEAVY = (__ENV.HEAVY || '1') === '1';
const LABEL = __ENV.LABEL || 'stage';
const OFFSET = Number(__ENV.OFFSET || 0);
const DURATION = __ENV.DURATION || '120s';
const RAMP_S = Number(__ENV.RAMP_S || 30);
const SHARE_RATIO = Number(__ENV.SHARE_RATIO === undefined ? 0.05 : __ENV.SHARE_RATIO);
// T91: 대안 찾기 비율(기본 0.15 = T88 그대로). 운영 측정은 ALT_RATIO=0으로 끈다(캐시 없는 Google 근처 검색, README 참고).
const ALT_RATIO = Number(__ENV.ALT_RATIO === undefined ? 0.15 : __ENV.ALT_RATIO);
const BASE = __ENV.BASE;
const OUT = __ENV.OUT;

const STEPS = ['home', 'trip', 'place_detail', 'photo', 'memo', 'order', 'gap', 'alternatives', 'share', 'pending'];
const CLASSES = ['ok', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout'];
const lat = {};
const cnt = {};
for (const s of STEPS) {
  lat[s] = new Trend('lat_' + s, true);
  for (const c of CLASSES) cnt[s + '_' + c] = new Counter('n_' + s + '_' + c);
}
// 홈 요청 8개의 요청별 기록(T107). 이름은 run_prod_capacity.py HOME_REQUESTS와 같아야 한다.
const HOME = ['me', 'consent', 'notifications', 'bookmarks', 'trips', 'drafts', 'places', 'pending'];
const homeLat = {};
const homeCnt = {};
for (const h of HOME) {
  homeLat[h] = new Trend('lat_home_' + h, true);
  for (const c of CLASSES) homeCnt[h + '_' + c] = new Counter('n_home_' + h + '_' + c);
}
const status0Timeout = new Counter('n_status0_timeout');
const status0Other = new Counter('n_status0_other');
const all = new Trend('lat_all', true);
const total = {};
for (const c of CLASSES) total[c] = new Counter('n_' + c);
const retryAfter = new Counter('n_retry_after');
const over30s = new Counter('n_over_30s');
const sessions = new Counter('n_sessions');
const sseHeld = new Counter('n_sse_held');
const sseBad = {};
for (const c of CLASSES) sseBad[c] = new Counter('n_sse_' + c);

const scenarios = {
  users: {executor: 'constant-vus', exec: 'user', vus: USERS, duration: DURATION, gracefulStop: '15s'},
};
if (SSE_USERS > 0) scenarios.sse = {executor: 'constant-vus', exec: 'sse', vus: SSE_USERS, duration: DURATION, gracefulStop: '5s'};
export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  // 응답 본문은 여행 상세에서만 쓴다(장소 id). 나머지는 버려 k6 메모리를 아낀다.
  discardResponseBodies: true,
};

function classify(status) {
  if (status === 0) return 'timeout';
  if (status < 400) return 'ok';
  if (status === 429) return 'c429';
  if (status === 503) return 'c503';
  if (status >= 500) return 'c5xx';
  return 'c4xx';
}

function think(min, max) {
  sleep(min + Math.random() * (max - min));
}

function userId(vu) {
  return ((OFFSET + vu - 1) % tokens.length) + 1;
}

function req(step, method, path, body, u, timeout, keepBody, home) {
  return {
    method, url: BASE + path, body: body ? JSON.stringify(body) : null,
    params: {
      headers: {Authorization: `Bearer ${tokens[u - 1]}`, 'Content-Type': 'application/json'},
      timeout: timeout || '30s', tags: {step}, responseType: keepBody ? 'text' : 'none',
    },
    step, home,
  };
}

function homeReq(name, path, u) {
  return req('home', 'GET', path, null, u, undefined, false, name);
}

function record(step, r, home) {
  const c = classify(r.status);
  total[c].add(1);
  cnt[step + '_' + c].add(1);
  if (home) {
    homeLat[home].add(r.timings.duration);
    homeCnt[home + '_' + c].add(1);
  }
  if (r.status === 0) (r.error_code === 1050 ? status0Timeout : status0Other).add(1);
  if ((r.status === 429 || r.status === 503) && r.headers['Retry-After']) retryAfter.add(1);
  if (r.timings.duration >= 30000) over30s.add(1);
  lat[step].add(r.timings.duration);
  all.add(r.timings.duration);
}

// 앱처럼 한 화면의 요청을 동시에 보낸다.
function batch(list) {
  const res = http.batch(list.map((x) => [x.method, x.url, x.body, x.params]));
  for (let i = 0; i < list.length; i++) record(list[i].step, res[i], list[i].home);
  return res;
}

function one(x) {
  const r = http.request(x.method, x.url, x.body, x.params);
  record(x.step, r);
  return r;
}

function tripPlaces(res) {
  try {
    const t = JSON.parse(res.body);
    return (t.days || []).map((d) => ({day: d.day, places: (d.places || []).map((p) => p.id)}));
  } catch (e) {
    return [];
  }
}

function pick(arr) {
  return arr[Math.floor(Math.random() * arr.length)];
}

export function user() {
  const vu = exec.vu.idInTest;
  const u = userId(vu);
  const it = exec.vu.iterationInScenario;
  // 사람들은 한꺼번에 앱을 열지 않는다. 단계 시작 뒤 0~RAMP_S초 사이에 흩어서 들어온다(첫 실행은 전원이 0초에 동시에 시작).
  if (it === 0 && RAMP_S > 0) sleep(Math.random() * RAMP_S);
  sessions.add(1);
  // 1. 앱 열기 → 홈(HomeScreen useQuery 5개 + 시작 때 사용자·동의·알림)
  batch([
    homeReq('me', '/api/auth/me', u), homeReq('consent', '/api/me/analytics-consent', u),
    homeReq('notifications', '/api/notifications', u), homeReq('bookmarks', '/api/bookmarks', u),
    homeReq('trips', '/api/trips', u), homeReq('drafts', '/api/trip-drafts/auto', u),
    homeReq('places', '/api/places', u), homeReq('pending', '/api/places/pending', u),
  ]);
  think(3, 15);
  if (Math.random() < 0.85) {
    // 2. 여행 상세(useTripDetailState) — 사용자마다 자기 여행(일수·장소 수가 다름)
    const res = batch([
      req('trip', 'GET', `/api/trips/${trips[u - 1]}`, null, u, '30s', true), req('trip', 'GET', `/api/trips/${trips[u - 1]}/share-link`, null, u),
      req('trip', 'GET', '/api/bookmarks', null, u), req('trip', 'GET', '/api/bookmarks/folders', null, u),
      req('trip', 'GET', `/api/trips/${trips[u - 1]}/days/1/gap-recommendations`, null, u),
    ]);
    const days = tripPlaces(res[0]);
    const day1 = days.length ? days[0].places : [];
    const visits = 1 + Math.floor(Math.random() * 3);
    for (let i = 0; i < visits && day1.length; i++) {
      think(3, 15);
      const pid = pick(day1);
      // 3. 장소 상세 + 사진(usePlacePhotos, 앱 시간 초과 10초)
      if (HEAVY) {
        batch([req('place_detail', 'GET', `/api/trip-places/${pid}/details`, null, u),
          req('photo', 'GET', `/api/trip-places/${pid}/photos`, null, u, '10s')]);
      }
      // 4. 메모 수정·순서 바꾸기
      if (Math.random() < 0.3) {
        think(3, 15);
        one(req('memo', 'PATCH', `/api/trip-places/${pid}/details`, {memo: `t55-${LABEL}-${u}-${it}-${i}`}, u));
      }
      if (Math.random() < 0.1) {
        think(2, 6);
        one(req('order', 'PATCH', `/api/trip-places/${pid}/order`, {direction: Math.random() < 0.5 ? 'UP' : 'DOWN'}, u));
      }
    }
    // 5. 다른 날 보기(빈 시간 추천은 날마다 자동 조회)
    if (days.length > 1 && Math.random() < 0.2) {
      think(3, 10);
      one(req('gap', 'GET', `/api/trips/${trips[u - 1]}/days/${pick(days.slice(1)).day}/gap-recommendations`, null, u));
    }
    // 6. 대안 찾기(PostHog에서 가장 많이 쓴 기능)
    if (HEAVY && day1.length && Math.random() < ALT_RATIO) {
      think(3, 15);
      one(req('alternatives', 'GET', `/api/trip-places/${pick(day1)}/alternatives`, null, u));
    }
  }
  // 7. 가끔 영상 공유 → 진행 목록 폴링(MainTabs 5초)
  if (HEAVY && Math.random() < SHARE_RATIO) {
    think(3, 10);
    const id = `t55${LABEL.replace(/[^A-Za-z0-9]/g, '')}u${u}i${it}`;
    one(req('share', 'POST', '/api/shares', {url: it % 2 ? `https://www.youtube.com/shorts/${id}` : `https://www.instagram.com/reel/${id}/`}, u));
    for (let k = 0; k < 3; k++) {
      sleep(5);
      one(req('pending', 'GET', '/api/places/pending', null, u));
    }
  }
  think(5, 20);
}

// SSE 연결(사용자 수 × SSE_RATIO개, user 시나리오와 별도라 여행 화면을 열었는지와 상관없이 연결). 앱(네이티브)처럼 Authorization 헤더로 연결하고 20~90초 유지한 뒤 끊고 3~15초 뒤 다시 연다.
export function sse() {
  // k6는 두 시나리오의 VU 번호를 한 줄로 나눠 준다(보통 users 1..USERS, sse 그 뒤). USERS로 나눈 나머지로 앞쪽 사용자에 붙인다.
  const j = ((exec.vu.idInTest - 1) % USERS) + 1;
  const u = userId(j);
  if (exec.vu.iterationInScenario === 0 && RAMP_S > 0) sleep(Math.random() * RAMP_S);
  const hold = 20 + Math.random() * 70;
  const r = http.get(`${BASE}/api/trips/${trips[u - 1]}/events`, {
    headers: {Authorization: `Bearer ${tokens[u - 1]}`, Accept: 'text/event-stream'},
    timeout: `${hold.toFixed(1)}s`, tags: {step: 'sse'}, responseType: 'none',
  });
  // 연결이 유지되다 우리 쪽 시간 초과로 끝나면 정상(held). 일찍 끝나면 상태로 분류(429 슬롯 초과 등).
  if (r.timings.duration >= hold * 1000 - 1500) sseHeld.add(1);
  else sseBad[classify(r.status)].add(1);
  think(3, 15);
}

export function handleSummary(data) {
  const out = {};
  out[`${OUT}/k6-${LABEL}.json`] = JSON.stringify(data);
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  out.stdout = `${LABEL}: users=${USERS} sse=${SSE_USERS} sessions=${v('n_sessions', 'count')} reqs=${CLASSES.reduce((a, c) => a + v('n_' + c, 'count'), 0)} ` +
    `p95=${v('lat_all', 'p(95)').toFixed(0)}ms ok=${v('n_ok', 'count')} 4xx=${v('n_c4xx', 'count')} 429=${v('n_c429', 'count')} ` +
    `503=${v('n_c503', 'count')} 5xx=${v('n_c5xx', 'count')} timeout=${v('n_timeout', 'count')} sse_held=${v('n_sse_held', 'count')}\n`;
  return out;
}
