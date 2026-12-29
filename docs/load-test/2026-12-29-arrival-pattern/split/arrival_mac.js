// 요청 도착 모양 시험(#698), 두 대 구성의 맥 쪽 k6 스크립트(k6 2.2.0에서 돌린다). run_mac.sh가 부른다.
// 응답을 기다리지 않고 정한 시각에 보낸다.
//   MODE=rate   초당 RATE건을 DURATION_S초 동안 고르게(constant-arrival-rate). 버티는 초당 요청 수 찾기.
//   MODE=shape  N건을 WINDOW_MS 안에 고르게. constant-arrival-rate는 duration이 1초 이상이어야 해서(한 대 시험에서 거절됨)
//               ramping-arrival-rate로 같은 일을 한다: 시작 속도 = 목표 속도 = N / WINDOW_MS, 단계는 창 + 100ms로 두고
//               N번째 뒤 반복은 보내지 않는다. 처음에는 단계를 5%만 길게 뒀는데, 맥 본 측정에서 k6가 5~37ms 늦게 출발해
//               100ms 창(단계 105ms)의 뒤쪽 번호가 잘렸다(496건 중 379~493건, 2026-12-29). 창 + 100ms면 늦은 출발을 덮는다.
//     RETRY=none|sync|jitter  503을 받으면 다시 보내지 않음 | 정확히 RETRY_S초 뒤 한 번 | RETRY_S + 0..JITTER_S초 사이 흩어 한 번.
//     RETRY=server(#703)       서버가 준 Retry-After를 앱처럼 지켜 한 번: 정수 초만 읽고 30초를 넘으면 30초. 정수가 아니면 RETRY_S.
//     요청마다 받은 Retry-After 원래 값(정수면 그 수, 없거나 정수가 아니면 빈 값)을 ra 태그로 남긴다.
//     probe: 몰림과 상관없는 사용자(PROBE_USER) 한 명이 1초마다 /api/trips(0.5초 어긋나게 시작, 응답을 기다리지 않음).
// 대상: GET /api/notifications(사용자 1..749. 입장 상한에 묶이고 외부 API를 부르지 않으며 목록 재사용 캐시가 없다).
// 요청마다 주소에 ?t=<LABEL>&i=<번호>&a=<시도>를 붙인다(앱은 무시). 서버 접근 기록에서 이 경우의 도착 시각을 골라내려고.
// 요청마다 req·probe_req 점(태그: 보낸 시각 sent = 출발 기준 ms, 예정과의 차이 lag, 상태 st, 시도 att, 걸린 시간 dur,
// 연결 맺기 conn·막힘 blk ms, 보낸 벽시계 ts)을 남긴다.
// analyze.py가 --out json에서 이 점과 dropped_iterations만 골라 CSV로 줄인다. 토큰은 시험 앱 전용(운영 값 아님).
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const rows = JSON.parse(open(__ENV.TOKENS));
const BASE = __ENV.BASE;
const MODE = __ENV.MODE || 'shape';
const LABEL = __ENV.LABEL || 'arrival';
const RATE = Number(__ENV.RATE || 10);
const DURATION_S = Number(__ENV.DURATION_S || 30);
const N = Number(__ENV.N || 100);
const WINDOW_MS = Number(__ENV.WINDOW_MS || 1000);
const PRE_S = Number(__ENV.PRE_S || 10);
const PROBE_S = Number(__ENV.PROBE_S || 60);
const USERS = Number(__ENV.USERS || 750);
const PROBE_USER = Number(__ENV.PROBE_USER || USERS);
const RETRY = __ENV.RETRY || 'none';
const RETRY_S = Number(__ENV.RETRY_S || 5);
const JITTER_S = Number(__ENV.JITTER_S || 5);
const VUS = Number(__ENV.VUS || 0); // 0이면 넉넉히. S4(부하 발생기가 못 따라감)를 만들 때만 작게 준다.
const TIMEOUT = __ENV.TIMEOUT || '30s';
const PATH = '/api/notifications';
const RETRY_AFTER_CAP_S = 30; // 앱과 같게(#703): 정수만 읽고 30초를 넘으면 30초

// Retry-After 정수 초. 없거나 정수가 아니면(HTTP 날짜 등) null.
function retryAfterOf(r) {
  const v = r.headers['Retry-After'];
  return v !== undefined && /^\d+$/.test(String(v).trim()) ? Number(String(v).trim()) : null;
}

const req = new Trend('req', true);
const probeReq = new Trend('probe_req', true);
const baseReq = new Trend('base_req', true);
const sent = new Counter('n_sent');
// 스트레스: 초당 수 목록(STRESS_RATES, 예 "120,150,200,50")을 차례로 HOLD_S초씩. 단계 사이 1초 동안 다음 값으로 오른다.
// 마지막 값은 R 아래(회복 보기). 앱 health가 3번 잇달아 실패하면 시험을 멈춘다(그 단계를 한계로 적는다).
const STRESS_RATES = (__ENV.STRESS_RATES || '').split(',').filter((x) => x).map(Number);
const HOLD_S = Number(__ENV.HOLD_S || 60);
// 몰림 전 데우기(#702): WARM_URL이 있으면 몰림 전 PRE_S - 1초 동안 초당 WARM_RATE건을 그 주소로 보낸다(새 연결, 결과는 남기지 않음).
const WARM_URL = __ENV.WARM_URL || '';
const WARM_RATE = Number(__ENV.WARM_RATE || 300);
// 스파이크: 몰림 모양(shape)에 평소 부하(BASE_RATE, 초당)를 깐다. 0이면 몰림만.
const BASE_RATE = Number(__ENV.BASE_RATE || 0);

const scenarios = {};
let intervalMs;
if (MODE === 'rate') {
  intervalMs = 1000 / RATE;
  // 응답이 최대 10초 줄에서 기다려도 빠지지 않게 초당 수 × 12, 너무 크면 3,000에서 자른다(그 위는 어차피 거절로 실패).
  const vus = VUS || Math.min(3000, Math.max(20, Math.ceil(RATE * 12)));
  scenarios.main = {executor: 'constant-arrival-rate', exec: 'main', rate: RATE, timeUnit: '1s', duration: `${DURATION_S}s`,
    preAllocatedVUs: vus, maxVUs: vus, gracefulStop: '35s'};
} else if (MODE === 'stress') {
  const stages = [];
  for (const r of STRESS_RATES) {
    stages.push({target: r, duration: '1s'});
    stages.push({target: r, duration: `${HOLD_S}s`});
  }
  const vus = VUS || Math.min(3000, Math.max(20, Math.ceil(Math.max(...STRESS_RATES) * 12)));
  scenarios.main = {executor: 'ramping-arrival-rate', exec: 'main', startRate: STRESS_RATES[0], timeUnit: '1s', stages,
    preAllocatedVUs: vus, maxVUs: vus, gracefulStop: '35s'};
  scenarios.watch = {executor: 'constant-arrival-rate', exec: 'watch', rate: 1, timeUnit: '1s',
    duration: `${STRESS_RATES.length * (HOLD_S + 1)}s`, preAllocatedVUs: 1, maxVUs: 1, gracefulStop: '5s'};
} else {
  intervalMs = WINDOW_MS / N;
  const vus = VUS || N + 20;
  scenarios.main = {executor: 'ramping-arrival-rate', exec: 'main', startRate: N, timeUnit: `${WINDOW_MS}ms`,
    stages: [{target: N, duration: `${WINDOW_MS + 100}ms`}],
    preAllocatedVUs: vus, maxVUs: vus, startTime: `${PRE_S}s`, gracefulStop: '60s'};
  if (PROBE_S > 0) { // #702 한 대 시험은 탐침 없이(PROBE_S=0) 몰림만 본다
    scenarios.probe = {executor: 'constant-arrival-rate', exec: 'probe', rate: 1, timeUnit: '1s', duration: `${PROBE_S}s`,
      preAllocatedVUs: 40, maxVUs: 40, startTime: '500ms', gracefulStop: '35s'};
  }
  if (WARM_URL) {
    // #702 한 대 구성: 몰림 시작 약 16ms 뒤 k6가 10~35ms 한 번 멈췄다. 몰림 전에 다른 주소(앱이 아님)로 요청을 보내
    // Go 힙·고루틴 스택·연결 버퍼를 미리 키워 둔다. 몰림 1초 전에 끝난다. 앱 카운터에는 들어가지 않는다.
    scenarios.warm = {executor: 'constant-arrival-rate', exec: 'warm', rate: WARM_RATE, timeUnit: '1s',
      duration: `${Math.max(1, PRE_S - 1)}s`, preAllocatedVUs: N + 20, maxVUs: N + 20, startTime: '0s', gracefulStop: '0s'};
  }
  if (BASE_RATE > 0) {
    scenarios.base = {executor: 'constant-arrival-rate', exec: 'base', rate: BASE_RATE, timeUnit: '1s', duration: `${PROBE_S}s`,
      preAllocatedVUs: Math.min(1500, BASE_RATE * 12 + 20), maxVUs: Math.min(1500, BASE_RATE * 12 + 20), startTime: '500ms',
      gracefulStop: '35s'};
  }
}
export const options = {
  scenarios,
  setupTimeout: '60s',
  systemTags: ['scenario'],
};

function params(u) {
  return {headers: {Authorization: `Bearer ${rows[u - 1].token}`}, timeout: TIMEOUT, responseType: 'none'};
}

// #702: timings.duration은 보내기·기다리기·받기만 더한다. 새 연결의 SYN이 버려져 1초 뒤 다시 가면 그 1초는 connecting에 들어가
// duration에 안 보인다. 그래서 연결 맺기(conn)·막힘(blk, 연결 자리 기다림과 이름 풀기)과 보낸 벽시계 시각(ts, epoch ms)을 함께 남긴다.
// ts는 같은 도커 가상 머신 안 서버 접근 기록 시각과 바로 뺄 수 있다(한 대 구성. 두 대면 시계가 달라 쓰지 않는다).
function timingTags(r, t) {
  return {conn: r.timings.connecting.toFixed(3), blk: r.timings.blocked.toFixed(3), ts: String(t)};
}

function stageOf(elapsedMs) {
  return Math.min(STRESS_RATES.length - 1, Math.floor(elapsedMs / 1000 / (HOLD_S + 1)));
}

function send(u, startMs, i, att, scheduledMs) {
  const t = Date.now();
  const stg = MODE === 'stress' ? stageOf(t - startMs) : -1;
  const tag = MODE === 'stress' ? `${LABEL}-s${stg}` : LABEL;
  const r = http.get(`${BASE}${PATH}?t=${tag}&i=${i}&a=${att}`, params(u));
  const ra = retryAfterOf(r);
  req.add(r.timings.duration, {sent: String(t - startMs), lag: scheduledMs === null ? '' : String(t - scheduledMs),
    st: String(r.status), att: String(att), i: String(i), dur: String(Math.round(r.timings.duration)), stg: String(stg),
    ra: ra === null ? '' : String(ra), ...timingTags(r, t)});
  return {st: r.status, ra};
}

function retryWaitS(ra) {
  if (RETRY === 'jitter') return RETRY_S + Math.random() * JITTER_S;
  if (RETRY === 'server') return ra === null ? RETRY_S : Math.min(ra, RETRY_AFTER_CAP_S);
  return RETRY_S;
}

let watchFails = 0;
export function watch() {
  const r = http.get(`${BASE}/actuator/health`, {timeout: '3s', responseType: 'none'});
  watchFails = r.status === 200 ? 0 : watchFails + 1;
  if (watchFails >= 3) exec.test.abort('앱 health 3번 잇달아 실패');
}

export function base() {
  const i = exec.scenario.iterationInTest;
  const burstStart = exec.scenario.startTime + PRE_S * 1000 - 500;
  const t = Date.now();
  const u = (i % (USERS - 1)) + 1;
  const r = http.get(`${BASE}${PATH}?t=${LABEL}-base&i=${i}&a=1`, params(u));
  baseReq.add(r.timings.duration, {sent: String(t - burstStart), st: String(r.status), ...timingTags(r, t)});
}

export function warm() {
  http.get(WARM_URL, {timeout: '2s', responseType: 'none', tags: {name: 'warm'}});
}

export function main() {
  const i = exec.scenario.iterationInTest;
  // shape: 5% 길게 둔 단계의 덤 반복. rate: constant-arrival-rate가 끝 시각에 한 건 더 보낸다(k6 2.2.0 가짜 서버 확인, 50/s × 12s = 601).
  if (MODE === 'shape' ? i >= N : MODE === 'rate' ? i >= RATE * DURATION_S : false) return;
  const startMs = exec.scenario.startTime;
  const scheduled = MODE === 'stress' ? null : startMs + i * intervalMs;
  sent.add(1);
  const u = (i % (USERS - 1)) + 1; // 사용자 1..USERS-1(탐침 사용자는 빼고)
  const first = send(u, startMs, i, 1, scheduled);
  if (MODE !== 'shape' || RETRY === 'none' || first.st !== 503) return;
  sleep(retryWaitS(first.ra)); // 앱처럼 503을 받은 때부터 센다
  send(u, startMs, i, 2, null);
}

export function probe() {
  const burstStart = exec.scenario.startTime + PRE_S * 1000 - 500;
  const t = Date.now();
  const k = Math.round((t - burstStart) / 1000);
  const r = http.get(`${BASE}/api/trips?t=${LABEL}-probe&i=${k}`, params(PROBE_USER));
  probeReq.add(r.timings.duration, {sent: String(t - burstStart), st: String(r.status), ...timingTags(r, t)});
}

export function handleSummary(data) {
  // 숫자는 analyze.py가 --out json에서 다시 센다. 여기는 화면 한 줄뿐이고, 요약 모양이 달라도 멈추지 않게 감싼다.
  let line = `${LABEL}: mode=${MODE}`;
  try {
    const m = data.metrics;
    const v = (k, f) => (m[k] && m[k].values && m[k].values[f] !== undefined ? m[k].values[f] : 0);
    line += ` sent=${v('n_sent', 'count')} dropped=${v('dropped_iterations', 'count')} p95=${Number(v('req', 'p(95)')).toFixed(0)}ms`;
  } catch (e) {
    line += ' (요약 읽기 실패)';
  }
  return {stdout: line + '\n'};
}
