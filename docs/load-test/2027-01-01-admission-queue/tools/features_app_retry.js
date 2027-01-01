// 입장 대기 줄 비교(#735)용 사본. 원본 docs/load-test/2026-12-30-all-features/tools/features.js(고치지 않음)에서 바꾼 것은 세 곳뿐이다.
//   1) catalog.json을 원본 폴더에서 읽는다.
//   2) call()과 batch()의 다시 시도를 앱 main(8ce14ec) withServerBusyRetry 규칙으로 바꿨다(README 4.3).
//      503이면서 본문 code가 SERVER_BUSY일 때만, GET·HEAD는 최대 2번 더(합 3번), 그 밖은 1번 더(합 2번).
//      Retry-After가 없거나 정수가 아니거나 1 미만이면 5초, 30초보다 크면 30초. 첫 시도 직전부터 (지난 시간 + 이번 기다림)이 15초를 넘으면
//      기다리지 않고 실패로 끝낸다(딱 15초는 보냄). 요청마다 따로 센다(화면의 동시 요청을 묶지 않음). 시도마다 시간 제한을 새로 잡는다.
//      원본은 call()만 한 번 다시 보냈고 batch()(홈·여행·장소 화면)는 다시 보내지 않았다.
//   3) 요청 하나가 끝났을 때(성공, 다시 시도 없는 실패, 다시 시도를 다 쓰거나 15초 규칙으로 멈춤) fin 점을 하나 남긴다.
//      값 = 첫 시도를 보내기 직전부터 마지막 응답까지 ms(기다린 시간 포함). 태그 n(시도 수), st(마지막 상태), why(끝난 까닭).
// 아래는 원본 머리말 그대로다.
// 모든 기능 부하 시험(#700) k6 스크립트(k6 2.2.0). 맥 run_mac.sh와 윈도우 smoke.py가 부른다.
//   MODE=solo     FEATURE 하나를 RATE회/초로 DURATION_S초(constant-arrival-rate). S1(낮은 부하)과 기능별 단독 부하.
//   MODE=mix      섞은 사용자 흐름. STAGES="10:120,30:120,..."(사용자 수:초). 한 VU = 사용자 한 명(T91 flow.js 세션 + 추정 비율 기능).
//                 ANALYSIS_N > 0이면 같은 시각에 영상 분석 N개를 STAGES 시작 ANALYSIS_AT_S초 뒤 시작(S4).
//   MODE=burst    쓰기 기능 하나(BURST)를 N건, WINDOW_MS 안에 몰아서(S3). 정한 시각에 보낸다(ramping-arrival-rate, T16과 같은 방법).
//   MODE=analysis 영상 분석 N개를 같은 순간 시작하고 끝날 때까지 진행 목록을 5초마다 본다(동시 영상 분석).
// 응답 시간: 요청마다 req 점의 값 = 연결 맺기(connecting) + 막힘(blocked) + 보내기·기다리기·받기(duration). #702 교훈.
//   태그: api(카탈로그 key), f(기능), st(상태), att(시도), prep(1이면 준비 요청: 기능 표에서 빼고 API 표에는 넣음),
//   dur(duration ms), conn, blk, lag(예정과의 차이 ms, 정한 시각에 보내는 모드만), ra(받은 Retry-After), lab(이름표).
// 503을 받으면 앱처럼 Retry-After(정수 초, 30초 상한)를 지켜 한 번 다시 보낸다(att=2).
// 요청 주소에 ?t7=<이름표>&k=<API 번호>를 붙인다(앱은 무시). 서버 접근 기록에서 이 시험의 요청과 API를 골라내려고.
// 토큰은 k6가 T89·T16과 같은 격리 시험 전용 공개 값(make_tokens.py, run_mac.sh·smoke.py가 읽어 TEST_JWT_SECRET로 넘김)으로 그때그때 만든다. 토큰 파일을 쓰지 않고 값을 출력하지 않는다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import {sleep} from 'k6';
import {Trend, Counter} from 'k6/metrics';

const BASE = __ENV.BASE;
const SECRET = __ENV.TEST_JWT_SECRET;
const MODE = __ENV.MODE || 'solo';
const LABEL = __ENV.LABEL || 'x';
const FEATURE = __ENV.FEATURE || 'home';
const RATE = Number(__ENV.RATE || 1);
const DURATION_S = Number(__ENV.DURATION_S || 20);
const VUS = Number(__ENV.VUS || 0);
const N = Number(__ENV.N || 50);
const WINDOW_MS = Number(__ENV.WINDOW_MS || 100);
const BURST = __ENV.BURST || 'bookmark_create';
const ANALYSIS_N = Number(__ENV.ANALYSIS_N || 0);
const ANALYSIS_AT_S = Number(__ENV.ANALYSIS_AT_S || 30);
const STAGES = (__ENV.STAGES || '10:60').split(',').map((s) => s.split(':').map(Number));
const SSE_RATIO = Number(__ENV.SSE_RATIO || 0.6);
const SSE_HOLD_S = Number(__ENV.SSE_HOLD_S || 30);
const RUN_ID = __ENV.RUN_ID || String(Date.now());
const RETRY_AFTER_CAP_S = 30;
const CATALOG = JSON.parse(open('../../2026-12-30-all-features/tools/catalog.json'));
const APP_TIMEOUT = '20s'; // 앱: 시도마다 20초(AI를 거치는 API는 60초, 원본이 60초 이상을 준 호출은 그 값 그대로)
const APP_RETRY_WINDOW_MS = 15000;
const fin = new Trend('fin', true);
const API_NO = {};
CATALOG.apis.forEach((a, i) => { API_NO[a.key] = i + 1; });

// 사용자 나누기(seed prod10x: 사용자 1..750, 사용자 n의 여행 n, 3일, 하루 4곳, 완료된 분석 작업 n, 폴더 n, 알림 5개).
// 섞은 흐름 1..400 / 기능별 쓰기 시험은 기능마다 30명씩 401..700 / 탈퇴 701..710 / 관리자 조치 대상 711..720 /
// 공유 참여자 721..740 / 관리자 741..745 / 섞은 흐름 공유 참여자 746..749 / 750은 비움.
const BLOCKS = {
  places_edit: 401, trip_edit: 431, trip_place_edit: 461, bookmarks: 491, settings: 521, push_reg: 551, trip_share: 581,
  drafts: 611, replan: 641, video_plan: 671,
};
const READ_USERS = 400;
const ADMINS = [741, 742, 743, 744, 745];
const POOL = 60; // 사진·요약이 저장된 장소 1..60(google_place_id t89-pool-<n>)
const EXTRA_PLACE_FIRST = 61;
const EXTRA_PLACES = 26180;
const G_POINT = 'BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU'; // P-256 생성점(공개 상수)

let CURRENT_SCHED = 0; // burst에서 이 반복의 예정 시각(ms)
const req = new Trend('req', true);
const sent = new Counter('n_sent');
const itLag = new Trend('it_lag', true); // 반복 시작 - 예정 시각(ms). 발생기 판정용
const analysisDone = new Trend('analysis_s', false);

function b64url(s) { return encoding.b64encode(s, 'rawurl'); }
function jwt(sub, admin) {
  const now = Math.floor(Date.now() / 1000);
  const body = {sub: String(sub), iat: now, exp: now + (admin ? 3000 : 6 * 3600)};
  if (admin) body.aud = ['admin-web'];
  const signing = b64url(JSON.stringify({alg: 'HS256', typ: 'JWT'})) + '.' + b64url(JSON.stringify(body));
  return signing + '.' + crypto.hmac('sha256', SECRET, signing, 'base64rawurl');
}
const tokenCache = {};
function token(u) {
  const t = tokenCache[u];
  if (t && t.at > Date.now() - 3600 * 1000) return t.v;
  const v = jwt(u, false);
  tokenCache[u] = {v, at: Date.now()};
  return v;
}

function retryAfterOf(r) {
  const v = r.headers['Retry-After'];
  return v !== undefined && /^\d+$/.test(String(v).trim()) ? Number(String(v).trim()) : null;
}

// 요청 하나. o: {u(사용자), admin, noauth, f(기능), prep, timeout, scheduled, body, sse}
function call(key, method, path, o) {
  const no = API_NO[key];
  if (!no) throw new Error('카탈로그에 없는 API: ' + key);
  const sep = path.indexOf('?') >= 0 ? '&' : '?';
  const url = `${BASE}${path}${sep}t7=${LABEL}&k=${no}`;
  const headers = {};
  if (!o.noauth) headers.Authorization = 'Bearer ' + (o.admin ? jwt(o.u, true) : token(o.u));
  let body = null;
  if (o.body !== undefined) { headers['Content-Type'] = 'application/json'; body = JSON.stringify(o.body); }
  if (o.headers) Object.assign(headers, o.headers);
  // 본문은 SERVER_BUSY인지 보려고 늘 받는다(원본은 keepBody일 때만). 시간 제한은 앱처럼 20초, 원본이 60초 이상이나 SSE면 그 값.
  const params = {headers, timeout: appTimeout(o), responseType: 'text', tags: {name: key}};
  let r;
  if (o.scheduled === undefined && CURRENT_SCHED) o.scheduled = CURRENT_SCHED;
  const start = Date.now();
  const max = o.noRetry ? 1 : appMaxAttempts(method);
  let why = 'ok';
  let att = 0;
  for (;;) {
    att++;
    const t0 = Date.now();
    r = http.request(method, url, body, params);
    const tm = r.timings;
    const total = tm.duration + tm.connecting + tm.blocked;
    const ra = retryAfterOf(r);
    const st = o.sse && r.status === 0 && r.error_code === 1050 && tm.waiting > 0 ? 200 : r.status;
    req.add(total, {api: key, f: o.f || '-', st: String(st), att: String(att), prep: o.prep ? '1' : '0',
      dur: tm.duration.toFixed(1), conn: tm.connecting.toFixed(1), blk: tm.blocked.toFixed(1), ttfb: tm.waiting.toFixed(1),
      lag: o.scheduled ? String(t0 - o.scheduled) : '', ra: ra === null ? '' : String(ra), lab: LABEL,
      err: r.error_code ? String(r.error_code) : ''});
    why = appNext(r, att, max, start);
    if (why !== 'retry') { addFin(key, o.f || '-', o.prep, st, att, why, Date.now() - start); break; }
    sleep(appWaitS(r));
  }
  return r;
}

// ---- 앱 다시 시도 규칙(앱 main 8ce14ec, src/lib/api/errors.ts withServerBusyRetry) ----
function appTimeout(o) {
  if (o.sse) return o.timeout || APP_TIMEOUT;
  const s = o.timeout ? Number(String(o.timeout).replace('s', '')) : 0;
  return s >= 60 ? o.timeout : APP_TIMEOUT;
}
function appMaxAttempts(method) { return method === 'GET' || method === 'HEAD' ? 3 : 2; }
function appServerBusy(r) { return r.status === 503 && typeof r.body === 'string' && r.body.indexOf('SERVER_BUSY') >= 0; }
function appWaitS(r) {
  const v = r.headers['Retry-After'];
  const s = v === undefined ? '' : String(v).trim();
  if (!/^\d+$/.test(s) || Number(s) < 1) return 5;
  return Math.min(Number(s), RETRY_AFTER_CAP_S);
}
// 다음에 할 일: 'retry'(기다렸다 다시), 또는 끝난 까닭 ok(503 SERVER_BUSY 아님)·max(횟수를 다 씀)·window(15초 규칙)
function appNext(r, att, max, start) {
  if (!appServerBusy(r)) return 'ok';
  if (att >= max) return 'max';
  if (Date.now() - start + appWaitS(r) * 1000 > APP_RETRY_WINDOW_MS) return 'window';
  return 'retry';
}
function addFin(key, f, prep, st, n, why, ms) {
  fin.add(ms, {api: key, f, prep: prep ? '1' : '0', st: String(st), n: String(n), why, lab: LABEL});
}
function json(r) {
  try { return r.body ? JSON.parse(r.body) : null; } catch (e) { return null; }
}
function uuid() {
  const h = () => Math.floor(Math.random() * 0x10000).toString(16).padStart(4, '0');
  return `${h()}${h()}-${h()}-4${h().slice(1)}-a${h().slice(1)}-${h()}${h()}${h()}`;
}
function pick(a) { return a[Math.floor(Math.random() * a.length)]; }
function tripPlaceId(u, day, slot) { return ((u - 1) * 3 + (day - 1)) * 4 + slot; }
function extraPlace(i) { return EXTRA_PLACE_FIRST + ((i * 7919) % EXTRA_PLACES); }

// VU마다 사용자별로 한 번 읽어 둔 값(저장 장소 id, 알림 id 등).
const cache = {};
function savedIds(u, f) {
  if (!cache['sp' + u]) {
    const r = call('GET /api/places', 'GET', '/api/places', {u, f, prep: true, keepBody: true});
    const rows = json(r) || [];
    cache['sp' + u] = rows.map((x) => x.id).filter((x) => x);
  }
  return cache['sp' + u];
}
function dayPlaces(u, tripId, day, f) {
  const r = call('GET /api/trips/{id}', 'GET', `/api/trips/${tripId}`, {u, f, prep: true, keepBody: true});
  const t = json(r);
  const it = t && (t.itineraries || t.days || []).find((d) => d.day === day);
  return it ? it.places.map((p) => p.id) : [];
}

// ---- 기능별 한 번의 동작(solo 반복 하나). i = 반복 번호, u = 사용자 ----
const F = {};
F.home = (i, u) => {
  const f = 'home';
  const list = [
    ['GET /api/auth/me', '/api/auth/me'], ['GET /api/users/me', '/api/users/me'],
    ['GET /api/me/analytics-consent', '/api/me/analytics-consent'],
    ['GET /api/me/analytics-consent [expectedRevision]', '/api/me/analytics-consent?expectedRevision=0'],
    ['GET /api/me/consents', '/api/me/consents'], ['GET /api/notifications', '/api/notifications'],
    ['GET /api/trip-drafts/auto', '/api/trip-drafts/auto'], ['GET /api/booking-links', '/api/booking-links', true],
    ['GET /api/share-key', '/api/share-key'], ['GET /api/push/public-key', '/api/push/public-key'],
  ];
  const [key, path, noauth] = list[i % list.length];
  call(key, 'GET', path, {u, f, noauth});
};
F.places_read = (i, u) => {
  const f = 'places_read';
  const k = i % 8;
  if (k === 0) return call('GET /api/places', 'GET', '/api/places', {u, f});
  if (k === 1) return call('GET /api/places/pending', 'GET', '/api/places/pending', {u, f});
  if (k === 3) return call('GET /api/places/videos/{jobId}/analysis-result', 'GET', `/api/places/videos/${u}/analysis-result`, {u, f});
  if (k === 4) return call('GET /api/places/videos/{jobId}/history', 'GET', `/api/places/videos/${u}/history`, {u, f});
  if (k === 5) return call('GET /api/places/videos/{jobId}/history/{resultId}', 'GET', `/api/places/videos/${u}/history/${u}`, {u, f});
  if (k === 6) return call('GET /api/places/videos/{jobId}/trip', 'GET', `/api/places/videos/${u}/trip`, {u, f});
  const ids = savedIds(u, f);
  const sid = ids[i % Math.max(1, ids.length)];
  if (k === 2) return call('GET /api/places/{id}', 'GET', `/api/places/${sid}`, {u, f});
  return call('GET /api/saved-places/{id}/details', 'GET', `/api/saved-places/${sid}/details`, {u, f});
};
F.places_edit = (i, u) => {
  const f = 'places_edit';
  const ids = savedIds(u, f);
  if (!ids.length) return;
  const sid = ids[i % ids.length];
  call('PATCH /api/places/{id}/day', 'PATCH', `/api/places/${sid}/day`, {u, f, body: {dayNumber: 1 + (i % 2)}});
  call('PATCH /api/places/{id}/order', 'PATCH', `/api/places/${sid}/order`, {u, f, body: {direction: i % 2 ? 'UP' : 'DOWN'}});
  call('PATCH /api/places/{id}/location', 'PATCH', `/api/places/${sid}/location`, {u, f, body: {placeId: 1 + (i % POOL)}});
  if (i % 10 === 9) { // 저장 장소 지우기(되돌릴 수 없음). 기대: saved_places가 성공 수만큼 준다.
    const r = call('DELETE /api/places/{id}', 'DELETE', `/api/places/${sid}`, {u, f});
    if (r.status === 204 || r.status === 200) cache['sp' + u] = ids.filter((x) => x !== sid);
  }
};
F.video_plan = (i, u) => {
  const f = 'video_plan';
  call('POST /api/places/videos/{jobId}/itinerary', 'POST', `/api/places/videos/${u}/itinerary`, {u, f, body: {}, timeout: '120s'});
  call('POST /api/places/videos/{jobId}/days/{day}/optimize-route', 'POST', `/api/places/videos/${u}/days/1/optimize-route`, {u, f, body: {}});
  if (i % 3 === 2) {
    const r = call('POST /api/places/videos/{jobId}/confirm-trip', 'POST', `/api/places/videos/${u}/confirm-trip`,
      {u, f, keepBody: true, body: {title: `t700 영상 여행 ${i}`, startDate: '2027-03-01'}});
    const t = json(r);
    if (t && t.id) call('DELETE /api/trips/{id}', 'DELETE', `/api/trips/${t.id}`, {u, f, prep: true});
  }
};
F.share = (i, u) => {
  const f = 'share';
  const id = `t7${RUN_ID.slice(-6)}${String(u).padStart(3, '0')}${String(i).padStart(5, '0')}`.slice(0, 11);
  const r = call('POST /api/shares', 'POST', '/api/shares', {u, f, keepBody: true, body: {url: `https://www.youtube.com/shorts/${id}`}});
  const j = json(r);
  call('GET /api/places/pending', 'GET', '/api/places/pending', {u, f, prep: true});
  if (j && j.jobId && i % 2 === 1) { // 절반은 진행 중 작업 지우기(취소)
    call('DELETE /api/places/pending/{jobId}', 'DELETE', `/api/places/pending/${j.jobId}`, {u, f});
  }
  return j;
};
F.trip_read = (i, u) => {
  const f = 'trip_read';
  const k = i % 5;
  if (k === 0) return call('GET /api/trips', 'GET', '/api/trips', {u, f});
  if (k === 1) return call('GET /api/trips/{id}', 'GET', `/api/trips/${u}`, {u, f});
  if (k === 2) return call('GET /api/trips/{id}/members', 'GET', `/api/trips/${u}/members`, {u, f});
  if (k === 3) return call('GET /api/trips/{id}/share-link', 'GET', `/api/trips/${u}/share-link`, {u, f});
  return call('GET /api/trip-places/{id}/details', 'GET', `/api/trip-places/${tripPlaceId(u, 1 + (i % 3), 1 + (i % 4))}/details`, {u, f});
};
F.trip_edit = (i, u) => {
  const f = 'trip_edit';
  const r = call('POST /api/trips', 'POST', '/api/trips', {u, f, keepBody: true,
    body: {title: `t700 새 여행 ${i}`, startDate: '2027-04-01', endDate: '2027-04-03'}});
  const t = json(r);
  if (t && t.id) {
    call('PATCH /api/trips/{id}/dates', 'PATCH', `/api/trips/${t.id}/dates`, {u, f, body: {startDate: '2027-04-02'}});
    call('PATCH /api/trips/{id}/title', 'PATCH', `/api/trips/${t.id}/title`, {u, f, body: {title: `t700 바꾼 이름 ${i}`}});
    call('DELETE /api/trips/{id}', 'DELETE', `/api/trips/${t.id}`, {u, f});
  }
  const day = 1 + (i % 3);
  const r2 = call('POST /api/trips/{tripId}/days/{day}/optimize-route', 'POST', `/api/trips/${u}/days/${day}/optimize-route`,
    {u, f, keepBody: true, body: {}});
  const before = json(r2);
  if (Array.isArray(before) && before.length) {
    const places = before.map((p) => ({id: p.id, visitStartTime: p.visitStartTime || null, visitEndTime: p.visitEndTime || null}));
    call('POST /api/trips/{tripId}/days/{day}/restore', 'POST', `/api/trips/${u}/days/${day}/restore`, {u, f, body: {places}});
  }
};
F.trip_place_edit = (i, u) => {
  const f = 'trip_place_edit';
  const add = call('POST /api/trips/{tripId}/days/{day}/places', 'POST', `/api/trips/${u}/days/2/places`, {u, f, keepBody: true,
    body: {googlePlaceId: `t89-pool-${1 + (i % POOL)}`, fitRoute: false, allowOtherDay: true}});
  const a = json(add);
  if (a && a.id) {
    call('PATCH /api/trip-places/{id}/order', 'PATCH', `/api/trip-places/${a.id}/order`, {u, f, body: {direction: 'UP'}});
    call('PATCH /api/trip-places/{id}/details', 'PATCH', `/api/trip-places/${a.id}/details`, {u, f, body: {memo: `t700 메모 ${i}`}});
    const ins = call('POST /api/trip-places/insert', 'POST', '/api/trip-places/insert', {u, f, keepBody: true,
      body: {afterTripPlaceId: a.id, googlePlaceId: `t89-pool-${1 + ((i + 7) % POOL)}`}});
    const b = json(ins);
    call('POST /api/trip-places/{id}/replace', 'POST', `/api/trip-places/${a.id}/replace`, {u, f,
      body: {googlePlaceId: `t89-pool-${1 + ((i + 13) % POOL)}`}});
    call('DELETE /api/trip-places/{id}', 'DELETE', `/api/trip-places/${a.id}`, {u, f});
    if (b && b.id) call('DELETE /api/trip-places/{id}', 'DELETE', `/api/trip-places/${b.id}`, {u, f});
  }
  const ids = savedIds(u, f);
  if (ids.length) {
    const v = call('POST /api/trips/{tripId}/days/{day}/video-places', 'POST', `/api/trips/${u}/days/3/video-places`, {u, f,
      keepBody: true, body: {savedPlaceId: ids[i % ids.length], allowOtherDay: true}});
    const vp = json(v);
    if (vp && vp.id) call('DELETE /api/trip-places/{id}', 'DELETE', `/api/trip-places/${vp.id}`, {u, f});
  }
};
F.search = (i, u) => {
  const f = 'search';
  const k = i % 3;
  if (k === 0) return call('GET /api/places/search', 'GET', `/api/places/search?query=${encodeURIComponent('합성 카페 ' + (i % 50))}`, {u, f});
  if (k === 1) { // 절반은 요약이 저장된 장소, 절반은 처음 여는 장소(Google 상세 + 리뷰 요약)
    const pid = i % 2 ? 1 + (i % POOL) : extraPlace(i);
    return call('GET /api/places/{id}/details', 'GET', `/api/places/${pid}/details`, {u, f, timeout: '60s'});
  }
  return call('POST /api/recommendations', 'POST', '/api/recommendations', {u, f,
    body: {latitude: 37.55 + (i % 10) * 0.003, longitude: 126.97 + (i % 7) * 0.003, radiusMeters: 1500}});
};
F.alternatives = (i, u) => {
  const f = 'alternatives';
  const k = i % 3;
  if (k === 0) return call('GET /api/trip-places/{id}/alternatives', 'GET', `/api/trip-places/${tripPlaceId(u, 1, 1 + (i % 4))}/alternatives`, {u, f, timeout: '30s'});
  if (k === 1) return call('GET /api/trips/{tripId}/days/{day}/gap-recommendations', 'GET', `/api/trips/${u}/days/${1 + (i % 3)}/gap-recommendations`, {u, f, timeout: '30s'});
  return call('POST /api/trips/{tripId}/days/{day}/weather-check', 'POST', `/api/trips/${u}/days/1/weather-check`, {u, f, body: {}});
};
F.photos = (i, u) => {
  const f = 'photos';
  const k = i % 3;
  if (k === 0) { // 4번에 1번은 사진이 없는 장소(새 검색: 무거운 일 제한)
    const pid = i % 4 === 0 ? extraPlace(i) : 1 + (i % POOL);
    return call('GET /api/places/{id}/photos', 'GET', `/api/places/${pid}/photos`, {u, f, timeout: '10s'});
  }
  if (k === 1) return call('GET /api/trip-places/{id}/photos', 'GET', `/api/trip-places/${tripPlaceId(u, 1 + (i % 3), 1 + (i % 4))}/photos`, {u, f, timeout: '10s'});
  const ids = savedIds(u, f);
  return call('GET /api/saved-places/{id}/photos', 'GET', `/api/saved-places/${ids[i % Math.max(1, ids.length)]}/photos`, {u, f, timeout: '10s'});
};
F.bookmarks = (i, u) => {
  const f = 'bookmarks';
  call('GET /api/bookmarks', 'GET', '/api/bookmarks', {u, f});
  call('GET /api/bookmarks/folders', 'GET', '/api/bookmarks/folders', {u, f});
  const fr = call('POST /api/bookmarks/folders', 'POST', '/api/bookmarks/folders', {u, f, keepBody: true, body: {name: `t700 폴더 ${i}`, color: '#10B981'}});
  const folder = json(fr);
  const br = call('POST /api/bookmarks', 'POST', '/api/bookmarks', {u, f, keepBody: true,
    body: {placeId: extraPlace(i * 31 + u), folderId: folder && folder.id}});
  const bm = json(br);
  if (bm && bm.id) call('PATCH /api/bookmarks/{id}', 'PATCH', `/api/bookmarks/${bm.id}`, {u, f, body: {folderId: u}});
  const ids = savedIds(u, f);
  const sr = call('POST /api/bookmarks/saved-place', 'POST', '/api/bookmarks/saved-place', {u, f, keepBody: true,
    body: {savedPlaceId: ids[i % Math.max(1, ids.length)], folderId: folder && folder.id}});
  const sb = json(sr);
  if (bm && bm.id) call('DELETE /api/bookmarks/{id}', 'DELETE', `/api/bookmarks/${bm.id}`, {u, f});
  if ((sr.status === 200 || sr.status === 201) && sb && sb.id) call('DELETE /api/bookmarks/{id}', 'DELETE', `/api/bookmarks/${sb.id}`, {u, f});
  if (folder && folder.id) call('DELETE /api/bookmarks/folders/{id}', 'DELETE', `/api/bookmarks/folders/${folder.id}`, {u, f});
};
F.settings = (i, u) => {
  const f = 'settings';
  const cur = json(call('GET /api/me/analytics-consent', 'GET', '/api/me/analytics-consent', {u, f, prep: true, keepBody: true})) || {};
  call('PUT /api/me/analytics-consent', 'PUT', '/api/me/analytics-consent', {u, f,
    body: {consentVersion: cur.consentVersion, expectedRevision: cur.revision === undefined ? 0 : cur.revision, usageConsent: false,
      transferConsent: false}});
  if (i % 4 === 3) call('DELETE /api/me/analytics-consent', 'DELETE', '/api/me/analytics-consent', {u, f});
  const c = json(call('GET /api/me/consents', 'GET', '/api/me/consents', {u, f, prep: true, keepBody: true})) || {};
  call('POST /api/me/consents', 'POST', '/api/me/consents', {u, f, body: {termsVersion: c.termsVersion, privacyVersion: c.privacyVersion, ageOver14: true}});
  const notes = json(call('GET /api/notifications', 'GET', '/api/notifications', {u, f, prep: true, keepBody: true})) || [];
  if (notes.length) call('POST /api/notifications/{id}/dismiss', 'POST', `/api/notifications/${notes[i % notes.length].id}/dismiss`, {u, f});
  call('POST /api/share-key', 'POST', '/api/share-key', {u, f});
  call('DELETE /api/share-key', 'DELETE', '/api/share-key', {u, f});
};
F.push_reg = (i, u, keep) => {
  const f = 'push_reg';
  const expo = `ExponentPushToken[t700u${u}r${RUN_ID.slice(-5)}x]`;
  const endpoint = `https://fcm.googleapis.com/fcm/send/t700-${u}-${RUN_ID.slice(-5)}`;
  call('POST /api/push/expo-tokens', 'POST', '/api/push/expo-tokens', {u, f, body: {token: expo}});
  call('POST /api/push/subscriptions', 'POST', '/api/push/subscriptions', {u, f,
    body: {endpoint, keys: {p256dh: G_POINT, auth: b64url('t700-auth-' + String(u).padStart(6, '0'))}}});
  if (keep) return;
  call('DELETE /api/push/expo-tokens', 'DELETE', '/api/push/expo-tokens', {u, f, body: {token: expo}});
  call('DELETE /api/push/subscriptions', 'DELETE', '/api/push/subscriptions', {u, f, body: {endpoint}});
};
F.trip_share = (i, u) => {
  const f = 'trip_share';
  const v = 721 + (i % 20); // 참여자(721..740)
  const s = json(call('POST /api/trips/{id}/share-link', 'POST', `/api/trips/${u}/share-link`, {u, f, keepBody: true, body: {}}));
  if (!s || !s.token) return;
  call('GET /api/public/trips/{token}', 'GET', `/api/public/trips/${s.token}`, {u, f, noauth: true});
  const j = call('POST /api/public/trips/{token}/join', 'POST', `/api/public/trips/${s.token}/join`, {u: v, f, body: {}});
  if (j.status < 300) call('DELETE /api/trips/{id}/members/{userId}', 'DELETE', `/api/trips/${u}/members/${v}`, {u, f});
  const c = json(call('POST /api/public/trips/{token}/copy', 'POST', `/api/public/trips/${s.token}/copy`, {u: v, f, keepBody: true, body: {}}));
  if (c && c.tripId) call('DELETE /api/trips/{id}', 'DELETE', `/api/trips/${c.tripId}`, {u: v, f, prep: true});
  call('POST /api/trips/{id}/share-link/rotate', 'POST', `/api/trips/${u}/share-link/rotate`, {u, f, body: {}});
  call('DELETE /api/trips/{id}/share-link', 'DELETE', `/api/trips/${u}/share-link`, {u, f});
};
F.sse = (i, u, holdS) => {
  const f = 'sse';
  const t = json(call('POST /api/trips/{id}/events/ticket', 'POST', `/api/trips/${u}/events/ticket`, {u, f, keepBody: true, body: {}}));
  if (!t || !t.ticket) return;
  // 연결을 holdS초 붙잡는다(시간 초과로 끝남). 응답 시간은 ttfb 태그(첫 바이트)로 본다.
  call('GET /api/trips/{id}/events [sse]', 'GET', `/api/trips/${u}/events?ticket=${encodeURIComponent(t.ticket)}`,
    {u, f, noauth: true, timeout: `${holdS || 10}s`, noRetry: true, sse: true});
};
F.chat = (i, u) => {
  const f = 'chat';
  const sid = `t700-${RUN_ID.slice(-6)}-${u}-${i}`;
  const tp = tripPlaceId(u, 1, 1 + (i % 4));
  const msg = {message: '조용한 실내 카페로 바꿔 줘', tripId: u, tripPlaceId: tp};
  if (i % 2 === 0) call('POST /api/conversations/{sessionId}/messages', 'POST', `/api/conversations/${sid}/messages`, {u, f, body: msg, timeout: '60s'});
  else call('POST /api/conversations/{sessionId}/messages/stream [sse]', 'POST', `/api/conversations/${sid}/messages/stream`, {u, f, body: msg, timeout: '60s'});
  call('DELETE /api/conversations/{sessionId}', 'DELETE', `/api/conversations/${sid}`, {u, f});
};
F.drafts = (i, u) => {
  const f = 'drafts';
  const key = uuid();
  const body = {jobIds: [u], message: '2박 3일 여행'};
  const c = call('POST /api/trip-drafts', 'POST', '/api/trip-drafts', {u, f, keepBody: true, body, headers: {'Idempotency-Key': key}});
  const d = json(c) || {};
  const id = d.draftId || d.activeDraftId;
  call('POST /api/trip-drafts/replay', 'POST', '/api/trip-drafts/replay', {u, f, body, headers: {'Idempotency-Key': key}});
  if (!id) return;
  let st = null;
  for (let k = 0; k < 8; k++) {
    sleep(3);
    st = json(call('GET /api/trip-drafts/{id}', 'GET', `/api/trip-drafts/${id}`, {u, f, keepBody: true}));
    if (st && st.status && !/PENDING|RUNNING|GENERATING/.test(st.status)) break;
  }
  if (st && st.status === 'WAITING') call('POST /api/trip-drafts/{id}/answer', 'POST', `/api/trip-drafts/${id}/answer`, {u, f, body: {choice: 'ALL', jobIds: [u]}});
  if (i % 2 === 0) {
    const ap = json(call('POST /api/trip-drafts/{id}/approve', 'POST', `/api/trip-drafts/${id}/approve`, {u, f, keepBody: true, body: {title: `t700 초안 여행 ${i}`}}));
    if (ap && ap.tripId) call('DELETE /api/trips/{id}', 'DELETE', `/api/trips/${ap.tripId}`, {u, f, prep: true});
  } else {
    call('POST /api/trip-drafts/{id}/dismiss', 'POST', `/api/trip-drafts/${id}/dismiss`, {u, f, body: {}});
  }
};
F.replan = (i, u) => {
  const f = 'replan';
  const r = json(call('POST /api/trips/{tripId}/replan', 'POST', `/api/trips/${u}/replan`, {u, f, keepBody: true,
    body: {indoorOnly: i % 2 === 0, allPlaces: false}}));
  const id = r && (r.jobId || r.id);
  if (!id) return;
  for (let k = 0; k < 6; k++) {
    sleep(2);
    const s = json(call('GET /api/trips/{tripId}/replan/{jobId}', 'GET', `/api/trips/${u}/replan/${id}`, {u, f, keepBody: true}));
    if (s && s.status && !/PENDING|RUNNING|QUEUED/.test(s.status)) break;
  }
};
const ADMIN_GETS = [
  ['GET /api/admin/actions', '/api/admin/actions'], ['GET /api/admin/ai-metrics', '/api/admin/ai-metrics'],
  ['GET /api/admin/dashboard/ai', '/api/admin/dashboard/ai'], ['GET /api/admin/dashboard/funnel', '/api/admin/dashboard/funnel'],
  ['GET /api/admin/dashboard/pipeline', '/api/admin/dashboard/pipeline'], ['GET /api/admin/dashboard/server', '/api/admin/dashboard/server'],
  ['GET /api/admin/dashboard/summary', '/api/admin/dashboard/summary'], ['GET /api/admin/dashboard/usage', '/api/admin/dashboard/usage'],
  ['GET /api/admin/users', '/api/admin/users?q=t89-1'], ['GET /api/admin/users/{id}', '/api/admin/users/12'],
  ['GET /api/admin/analytics/dashboard', '/api/admin/analytics/dashboard'], ['GET /api/admin/analytics/server', '/api/admin/analytics/server'],
  ['GET /api/admin/analytics/server/status', '/api/admin/analytics/server/status'], ['GET /api/admin/analytics/status', '/api/admin/analytics/status'],
];
F.admin_read = (i) => {
  const [key, path] = ADMIN_GETS[i % ADMIN_GETS.length];
  call(key, 'GET', path, {u: ADMINS[i % ADMINS.length], admin: true, f: 'admin_read'});
};
F.admin_write = (i) => {
  const f = 'admin_write';
  const a = ADMINS[i % 4]; // 745는 로그아웃 전용
  const target = 711 + (Math.floor(i / 3) % 10);
  const k = i % 3;
  if (k === 2) return call('POST /api/admin/push/test', 'POST', '/api/admin/push/test', {u: a, admin: true, f, body: {kind: i % 2 ? 'draft' : 'rain'}});
  const action = k === 0 ? 'SUSPEND_USER' : 'UNSUSPEND_USER';
  const p = json(call('POST /api/admin/actions/{action}/preview', 'POST', `/api/admin/actions/${action}/preview`,
    {u: a, admin: true, f, keepBody: true, body: {targetId: target}}));
  if (p && p.confirmToken) {
    call('POST /api/admin/actions/{action}/execute', 'POST', `/api/admin/actions/${action}/execute`, {u: a, admin: true, f,
      body: {confirmToken: p.confirmToken, reason: 't700 부하 시험(지어낸 사용자)', confirmText: p.confirmText || String(target)}});
  }
};
F.admin_once = () => { // S1에서 한 번씩만
  const f = 'admin_write';
  call('POST /api/admin/backfill-embeddings', 'POST', '/api/admin/backfill-embeddings', {u: 744, admin: true, f, body: {}, timeout: '600s', noRetry: true});
  call('POST /api/admin/logout', 'POST', '/api/admin/logout', {u: 745, admin: true, f, body: {}});
};
F.auth_exchange = (i) => {
  const f = 'auth_exchange';
  if (i % 2 === 0) call('POST /api/auth/exchange', 'POST', '/api/auth/exchange', {u: 1, noauth: true, f, body: {code: `t700-invalid-${i}`}, noRetry: true});
  else call('POST /api/auth/web-exchange', 'POST', '/api/auth/web-exchange', {u: 1, noauth: true, f, body: {code: `t700-invalid-${i}`}, noRetry: true});
};
F.withdraw = (i) => {
  call('DELETE /api/users/me', 'DELETE', '/api/users/me', {u: 701 + i, f: 'withdraw'});
};

function soloUser(feature, i) {
  if (BLOCKS[feature]) return BLOCKS[feature] + (i % 30);
  return 1 + (i % READ_USERS);
}

// ---- 섞은 흐름 세션(T91 flow.js의 순서·비율 + 추정 비율 기능) ----
// 실측 근거(T91, PostHog 30일·앱 화면 코드): 홈 8개, 여행 상세 85%, 장소 1~3곳(상세+사진, 메모 30%, 순서 10%), 빈 시간 20%, 대안 15%,
// 영상 공유 5%, SSE 60%, 생각 시간 3~15초, 세션 사이 5~20초. 아래 EST는 추정(근거 없음, README 3절 표).
const EST = {places_read: 0.10, places_edit: 0.05, search: 0.04, chat: 0.03, bookmarks: 0.03, drafts: 0.02, trip_edit: 0.02,
  trip_place_edit: 0.02, replan: 0.01, trip_share: 0.01, video_plan: 0.01, settings: 0.01, push_reg: 0.01};
function think(a, b) { sleep(a + Math.random() * (b - a)); }
// 화면 하나의 동시 요청. 요청마다 따로 앱 규칙으로 다시 보낸다: 다시 보낼 때가 된 요청끼리 다시 한꺼번에 보내고, 남은 요청은 그 시각까지 기다린다.
function batch(list, u, f) {
  const items = list.map(([key, path]) => ({key, att: 0, start: 0, due: 0, done: false,
    req: {method: 'GET', url: `${BASE}${path}${path.indexOf('?') >= 0 ? '&' : '?'}t7=${LABEL}&k=${API_NO[key]}`,
      params: {headers: {Authorization: 'Bearer ' + token(u)}, timeout: APP_TIMEOUT, responseType: 'text', tags: {name: key}}}}));
  for (;;) {
    const open = items.filter((x) => !x.done);
    if (!open.length) break;
    const now = Date.now();
    const due = open.filter((x) => x.due <= now);
    if (!due.length) { sleep(Math.max(0, Math.min(...open.map((x) => x.due)) - now) / 1000); continue; }
    const sentAt = Date.now();
    due.forEach((x) => { if (!x.start) x.start = sentAt; });
    const rs = http.batch(due.map((x) => x.req));
    rs.forEach((r, k) => {
      const x = due[k];
      x.att++;
      const tm = r.timings;
      const ra = retryAfterOf(r);
      req.add(tm.duration + tm.connecting + tm.blocked, {api: x.key, f, st: String(r.status), att: String(x.att), prep: '0',
        dur: tm.duration.toFixed(1), conn: tm.connecting.toFixed(1), blk: tm.blocked.toFixed(1), ttfb: tm.waiting.toFixed(1), lag: '',
        ra: ra === null ? '' : String(ra), lab: LABEL, err: r.error_code ? String(r.error_code) : ''});
      // 응답을 받은 시각: 묶음 안 요청마다 다르다. 보낸 시각 + 이 요청의 걸린 시간으로 본다.
      const got = sentAt + tm.duration + tm.connecting + tm.blocked;
      const why = appNextAt(r, x.att, 3, x.start, got);
      if (why === 'retry') { x.due = got + appWaitS(r) * 1000; return; }
      x.done = true;
      addFin(x.key, f, false, r.status, x.att, why, got - x.start);
    });
  }
}
function appNextAt(r, att, max, start, got) {
  if (!appServerBusy(r)) return 'ok';
  if (att >= max) return 'max';
  if (got - start + appWaitS(r) * 1000 > APP_RETRY_WINDOW_MS) return 'window';
  return 'retry';
}
function session(u, it) {
  batch([['GET /api/auth/me', '/api/auth/me'], ['GET /api/me/analytics-consent', '/api/me/analytics-consent'],
    ['GET /api/notifications', '/api/notifications'], ['GET /api/bookmarks', '/api/bookmarks'], ['GET /api/trips', '/api/trips'],
    ['GET /api/trip-drafts/auto', '/api/trip-drafts/auto'], ['GET /api/places', '/api/places'], ['GET /api/places/pending', '/api/places/pending']], u, 'mix_home');
  think(3, 15);
  if (Math.random() < 0.85) {
    batch([['GET /api/trips/{id}', `/api/trips/${u}`], ['GET /api/trips/{id}/share-link', `/api/trips/${u}/share-link`],
      ['GET /api/bookmarks', '/api/bookmarks'], ['GET /api/bookmarks/folders', '/api/bookmarks/folders'],
      ['GET /api/trips/{tripId}/days/{day}/gap-recommendations', `/api/trips/${u}/days/1/gap-recommendations`]], u, 'mix_trip');
    const n = 1 + Math.floor(Math.random() * 3);
    for (let k = 0; k < n; k++) {
      think(3, 15);
      const tp = tripPlaceId(u, 1 + Math.floor(Math.random() * 3), 1 + Math.floor(Math.random() * 4));
      batch([['GET /api/trip-places/{id}/details', `/api/trip-places/${tp}/details`], ['GET /api/trip-places/{id}/photos', `/api/trip-places/${tp}/photos`]], u, 'mix_place');
      if (Math.random() < 0.3) call('PATCH /api/trip-places/{id}/details', 'PATCH', `/api/trip-places/${tp}/details`, {u, f: 'mix_memo', body: {memo: `t700-${LABEL}-${u}-${it}-${k}`}});
      if (Math.random() < 0.1) call('PATCH /api/trip-places/{id}/order', 'PATCH', `/api/trip-places/${tp}/order`, {u, f: 'mix_order', body: {direction: Math.random() < 0.5 ? 'UP' : 'DOWN'}});
    }
    if (Math.random() < 0.2) { think(3, 15); call('GET /api/trips/{tripId}/days/{day}/gap-recommendations', 'GET', `/api/trips/${u}/days/${2 + Math.floor(Math.random() * 2)}/gap-recommendations`, {u, f: 'mix_gap'}); }
    if (Math.random() < 0.15) { think(3, 15); call('GET /api/trip-places/{id}/alternatives', 'GET', `/api/trip-places/${tripPlaceId(u, 1, 1 + Math.floor(Math.random() * 4))}/alternatives`, {u, f: 'mix_alt'}); }
  }
  if (Math.random() < 0.05) {
    think(3, 15);
    F.share(it * 1000 + u, u);
    for (let k = 0; k < 3; k++) { sleep(5); call('GET /api/places/pending', 'GET', '/api/places/pending', {u, f: 'mix_pending'}); }
  }
  for (const [name, p] of Object.entries(EST)) {
    if (Math.random() < p) { think(3, 15); F[name](it * 1000 + u, u); }
  }
}

// ---- 시나리오 ----
const scenarios = {};
if (MODE === 'solo') {
  const vus = VUS || Math.min(400, Math.max(10, Math.ceil(RATE * 40)));
  scenarios.main = {executor: 'constant-arrival-rate', exec: 'solo', rate: RATE, timeUnit: '1s', duration: `${DURATION_S}s`,
    preAllocatedVUs: vus, maxVUs: vus, gracefulStop: FEATURE === 'admin_once' ? '600s' : '90s'}; // 한 번짜리 관리자 작업은 오래 걸릴 수 있다
} else if (MODE === 'burst') {
  scenarios.main = {executor: 'ramping-arrival-rate', exec: 'burst', startRate: N, timeUnit: `${WINDOW_MS}ms`,
    stages: [{target: N, duration: `${WINDOW_MS + 100}ms`}], preAllocatedVUs: N + 20, maxVUs: N + 20, startTime: '2s', gracefulStop: '90s'};
} else if (MODE === 'analysis') {
  scenarios.main = {executor: 'per-vu-iterations', exec: 'analysis', vus: N, iterations: 1, maxDuration: '15m'};
} else if (MODE === 'mix') {
  const stages = [];
  let total = 0;
  for (const [users, secs] of STAGES) { stages.push({target: users, duration: '10s'}, {target: users, duration: `${secs}s`}); total += 10 + secs; }
  scenarios.main = {executor: 'ramping-vus', exec: 'mix', startVUs: 0, stages, gracefulRampDown: '30s', gracefulStop: '60s'};
  const peak = Math.max(...STAGES.map((s) => s[0]));
  const sseUsers = Math.round(peak * SSE_RATIO);
  if (sseUsers > 0) {
    const sseStages = [];
    for (const [users, secs] of STAGES) { const n = Math.round(users * SSE_RATIO); sseStages.push({target: n, duration: '10s'}, {target: n, duration: `${secs}s`}); }
    scenarios.sse = {executor: 'ramping-vus', exec: 'mixSse', startVUs: 0, stages: sseStages, gracefulRampDown: '5s', gracefulStop: '40s'};
  }
  scenarios.admin = {executor: 'constant-arrival-rate', exec: 'mixAdmin', rate: 12, timeUnit: '1m', duration: `${total}s`,
    preAllocatedVUs: 2, maxVUs: 4, gracefulStop: '30s'};
  if (ANALYSIS_N > 0) {
    scenarios.analysis = {executor: 'per-vu-iterations', exec: 'analysis', vus: ANALYSIS_N, iterations: 1, startTime: `${ANALYSIS_AT_S}s`, maxDuration: '15m'};
  }
}
export const options = {scenarios, setupTimeout: '120s', systemTags: ['scenario', 'status'], discardResponseBodies: false};

export function solo() {
  const i = exec.scenario.iterationInTest;
  if (i >= RATE * DURATION_S) return;
  sent.add(1);
  itLag.add(Date.now() - (exec.scenario.startTime + i * 1000 / RATE));
  const u = soloUser(FEATURE, i);
  if (FEATURE === 'sse') return F.sse(i, u, 10);
  F[FEATURE](i, u);
}

// S3 쓰기 순간 몰림. 같은 데이터에 몰리는 것(같은 여행 순서·메모)과 사용자마다 다른 데이터(만들기)를 나눈다.
const BURSTS = {
  bookmark_create: (i) => { const u = 1 + (i % READ_USERS); return call('POST /api/bookmarks', 'POST', '/api/bookmarks', {u, f: 'burst', body: {placeId: extraPlace(i * 13 + Number(RUN_ID.slice(-3))), folderId: u}}); },
  trip_create: (i) => { const u = 1 + (i % READ_USERS); return call('POST /api/trips', 'POST', '/api/trips', {u, f: 'burst', body: {title: `t700 몰림 여행 ${i}`, startDate: '2027-05-01', endDate: '2027-05-02'}}); },
  // 몰림 여행(751, 사용자 1~750 모두 멤버, 첫날 4곳)에 여러 사람이 동시에
  crowd_order: (i) => call('PATCH /api/trip-places/{id}/order', 'PATCH', `/api/trip-places/${9001 + (i % 4)}/order`, {u: 1 + (i % READ_USERS), f: 'burst', body: {direction: i % 2 ? 'UP' : 'DOWN'}}),
  crowd_memo: (i) => call('PATCH /api/trip-places/{id}/details', 'PATCH', `/api/trip-places/${9001 + (i % 4)}/details`, {u: 1 + (i % READ_USERS), f: 'burst', body: {memo: `t700 몰림 메모 ${i}`}}),
  crowd_add: (i) => call('POST /api/trips/{tripId}/days/{day}/places', 'POST', '/api/trips/751/days/1/places', {u: 1 + (i % READ_USERS), f: 'burst', body: {googlePlaceId: `t89-pool-${1 + (i % POOL)}`, fitRoute: false, allowOtherDay: false}}),
  crowd_insert: (i) => call('POST /api/trip-places/insert', 'POST', '/api/trip-places/insert', {u: 1 + (i % READ_USERS), f: 'burst', body: {afterTripPlaceId: 9001 + (i % 4), googlePlaceId: `t89-pool-${1 + ((i + 5) % POOL)}`}}),
};
export function burst() {
  const i = exec.scenario.iterationInTest;
  if (i >= N) return;
  sent.add(1);
  const scheduled = exec.scenario.startTime + i * (WINDOW_MS / N);
  itLag.add(Date.now() - scheduled);
  CURRENT_SCHED = scheduled;
  BURSTS[BURST](i);
  CURRENT_SCHED = 0;
}

export function analysis() {
  const v = exec.vu.idInTest;
  const u = 1 + ((v * 37) % READ_USERS);
  const t0 = Date.now();
  // 경우(N)마다 다른 영상이어야 앞 경우의 결과를 다시 쓰지 않는다(ADR 0067 재사용). 2026-12-30 밤 측정은 이 줄 전이라 analysis-2~8이 앞 영상을 다시 썼다.
  const id = `t7a${String(N).padStart(2, '0')}${RUN_ID.slice(-3)}${String(v).padStart(3, '0')}`.slice(0, 11);
  const r = call('POST /api/shares', 'POST', '/api/shares', {u, f: 'analysis', keepBody: true, body: {url: `https://www.youtube.com/shorts/${id}`}});
  const j = json(r);
  if (!j || !j.jobId) return;
  for (let k = 0; k < 180; k++) {
    sleep(5);
    const p = json(call('GET /api/places/pending', 'GET', '/api/places/pending', {u, f: 'analysis', prep: true, keepBody: true}));
    const mine = Array.isArray(p) ? p.find((x) => x.jobId === j.jobId || x.id === j.jobId) : null;
    if (!mine) { analysisDone.add((Date.now() - t0) / 1000, {lab: LABEL}); return; }
    if (mine.status === 'FAILED') { analysisDone.add(-1, {lab: LABEL}); return; }
  }
}

export function mix() {
  const u = 1 + ((exec.vu.idInTest - 1) % READ_USERS);
  session(u, exec.vu.iterationInScenario);
  think(5, 20);
}
export function mixSse() {
  const u = 1 + ((exec.vu.idInTest * 7) % READ_USERS);
  F.sse(0, u, 20 + Math.floor(Math.random() * 70));
}
export function mixAdmin() { F.admin_read(exec.scenario.iterationInTest); }

export function handleSummary(data) {
  let line = `${LABEL}: mode=${MODE}`;
  try {
    const m = data.metrics;
    const v = (k, f) => (m[k] && m[k].values && m[k].values[f] !== undefined ? m[k].values[f] : 0);
    line += ` sent=${v('n_sent', 'count')} reqs=${v('req', 'count')} dropped=${v('dropped_iterations', 'count')} p95=${Number(v('req', 'p(95)')).toFixed(0)}ms`;
  } catch (e) { line += ' (요약 읽기 실패)'; }
  return {stdout: line + '\n'};
}
