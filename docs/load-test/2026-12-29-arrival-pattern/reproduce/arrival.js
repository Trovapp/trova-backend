// 요청 도착 모양 시험(#698). 응답을 기다리지 않고 정한 시각에 보낸다(constant-arrival-rate).
//
// MODE=rate   초당 RATE건을 DURATION 동안 고르게(버티는 초당 요청 수 찾기).
// MODE=shape  N건을 WINDOW_MS 안에 고르게(ramping-arrival-rate, 정한 시각에 보냄)(1000 = 1초에 고르게, 500·100 = 그만큼에 몰아서). 출발은 PRE_S초.
//   RETRY=none   503을 받아도 다시 보내지 않는다.
//   RETRY=sync   503을 받으면 정확히 RETRY_S초 뒤 한 번 다시 보낸다(앱이 Retry-After 5초를 그대로 따를 때).
//   RETRY=jitter 503을 받으면 RETRY_S + 0..JITTER_S초 사이 고르게 흩은 시각에 한 번 다시 보낸다.
//   probe: 몰림과 상관없는 사용자(PROBE_USER) 한 명이 1초마다 /api/trips를 부른다(응답을 기다리지 않음, 0.5초 어긋나게 시작).
// 대상 경로는 GET /api/notifications(사용자 1..299, 입장 상한에 묶이고 외부 API를 부르지 않으며 목록 재사용 캐시가 없다).
// 요청 하나마다 req(본 요청)·probe_req(탐침) 점을 남긴다. 태그: 보낸 시각(sent, 출발 기준 ms)·예정과의 차이(lag)·상태(st)·시도(att).
// run_arrival.py가 --out json에서 이 점만 골라 CSV로 줄인다. 토큰은 0단계 make_tokens.py가 만든 격리용(운영 값 아님).
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const tokens = JSON.parse(open('/private/tokens.json'));
const MODE = __ENV.MODE || 'shape';
const LABEL = __ENV.LABEL || 'arrival';
const RATE = Number(__ENV.RATE || 10);
const DURATION_S = Number(__ENV.DURATION_S || 30);
const N = Number(__ENV.N || 100);
const WINDOW_MS = Number(__ENV.WINDOW_MS || 1000);
const PRE_S = Number(__ENV.PRE_S || 10);
const PROBE_S = Number(__ENV.PROBE_S || 60);
const PROBE_USER = Number(__ENV.PROBE_USER || 300);
const RETRY = __ENV.RETRY || 'none';
const RETRY_S = Number(__ENV.RETRY_S || 5);
const JITTER_S = Number(__ENV.JITTER_S || 5);
const VUS = Number(__ENV.VUS || 0); // 0이면 넉넉히. S4(부하 발생기가 못 따라감)를 만들 때만 작게 준다.
const TIMEOUT = __ENV.TIMEOUT || '30s';
const PATH = '/api/notifications';
const BASE = 'http://app:8080';

const req = new Trend('req', true);
const probeReq = new Trend('probe_req', true);
const lag = new Trend('send_lag_ms', true);
const sent = new Counter('n_sent');
const CLASSES = ['ok', 'c4xx', 'c503', 'c5xx', 'timeout'];
const first = {};
const retry = {};
for (const c of CLASSES) {
  first[c] = new Counter('n_first_' + c);
  retry[c] = new Counter('n_retry_' + c);
}

const scenarios = {};
let intervalMs;
if (MODE === 'rate') {
  intervalMs = 1000 / RATE;
  // 응답이 최대 10초 줄에서 기다려도 빠지지 않게 초당 수 × 12, 너무 크면 1,500에서 자른다(그 위는 어차피 거절로 실패).
  const vus = VUS || Math.min(1500, Math.max(20, Math.ceil(RATE * 12)));
  scenarios.main = {executor: 'constant-arrival-rate', exec: 'main', rate: RATE, timeUnit: '1s', duration: `${DURATION_S}s`,
    preAllocatedVUs: vus, maxVUs: vus, startTime: '0s', gracefulStop: '35s'};
} else {
  intervalMs = WINDOW_MS / N;
  // 창 안의 N건이 모두 서로 다른 VU에서 출발해야 한다(응답·다시 시도 동안 VU가 묶인다). 출발 전에 모두 만들어 둔다.
  const vus = VUS || N + 20;
  // constant-arrival-rate는 duration이 1초 이상이어야 해서(첫 시험 회차에서 거절됨) 같은 일을 하는 ramping-arrival-rate로 쓴다:
  // 시작 속도 = 목표 속도 = N / WINDOW_MS(고른 간격). 단계는 5% 길게 두고 N번째 뒤 반복은 보내지 않고 끝낸다(정확히 N건).
  scenarios.main = {executor: 'ramping-arrival-rate', exec: 'main', startRate: N, timeUnit: `${WINDOW_MS}ms`,
    stages: [{target: N, duration: `${Math.ceil(WINDOW_MS * 1.05)}ms`}],
    preAllocatedVUs: vus, maxVUs: vus, startTime: `${PRE_S}s`, gracefulStop: '60s'};
  scenarios.probe = {executor: 'constant-arrival-rate', exec: 'probe', rate: 1, timeUnit: '1s', duration: `${PROBE_S}s`,
    preAllocatedVUs: 40, maxVUs: 40, startTime: '500ms', gracefulStop: '35s'};
}
export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  setupTimeout: '60s',
  // 점 하나에 붙는 기본 태그를 줄인다(--out json 크기). 상태는 우리 태그(st)로 남긴다.
  systemTags: ['scenario'],
};

function classify(status) {
  if (status === 0) return 'timeout';
  if (status < 400) return 'ok';
  if (status === 503) return 'c503';
  if (status >= 500) return 'c5xx';
  return 'c4xx';
}

function params(u) {
  return {headers: {Authorization: `Bearer ${tokens[u - 1]}`}, timeout: TIMEOUT, responseType: 'none'};
}

function send(u, startMs, att, scheduledMs) {
  const t = Date.now();
  const r = http.get(BASE + PATH, params(u));
  const c = classify(r.status);
  const d = Math.round(r.timings.duration);
  req.add(r.timings.duration, {sent: String(t - startMs), lag: String(scheduledMs === null ? '' : t - scheduledMs),
    st: String(r.status), att: String(att), dur: String(d), wait: String(Math.round(r.timings.waiting))});
  return {c, status: r.status};
}

export function main() {
  const i = exec.scenario.iterationInTest;
  if (MODE === 'shape' && i >= N) return; // 5% 길게 둔 단계의 덤 반복
  const startMs = exec.scenario.startTime;
  const scheduled = startMs + i * intervalMs;
  const now = Date.now();
  lag.add(now - scheduled);
  sent.add(1);
  const u = (i % 299) + 1;
  const r1 = send(u, startMs, 1, scheduled);
  first[r1.c].add(1);
  if (MODE !== 'shape' || RETRY === 'none' || r1.status !== 503) return;
  // 앱처럼 503 응답을 받은 때부터 센다.
  sleep(RETRY === 'jitter' ? RETRY_S + Math.random() * JITTER_S : RETRY_S);
  const r2 = send(u, startMs, 2, null);
  retry[r2.c].add(1);
}

export function probe() {
  // 출발 기준 시각을 본 요청과 맞춘다: 몰림은 PRE_S초, 탐침은 0.5초에 시작한다.
  const burstStart = exec.scenario.startTime + PRE_S * 1000 - 500;
  const t = Date.now();
  const r = http.get(`${BASE}/api/trips`, params(PROBE_USER));
  probeReq.add(r.timings.duration, {sent: String(t - burstStart), st: String(r.status)});
}

export function handleSummary(data) {
  const out = {};
  out[`/out/k6-${LABEL}.json`] = JSON.stringify(data);
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  out.stdout = `${LABEL}: mode=${MODE} n=${MODE === 'rate' ? RATE + '/s' : N} window=${WINDOW_MS} retry=${RETRY} ` +
    `sent=${v('n_sent', 'count')} dropped=${v('dropped_iterations', 'count')} lag_max=${v('send_lag_ms', 'max').toFixed(1)}ms ` +
    `ok=${v('n_first_ok', 'count')} 503=${v('n_first_c503', 'count')} timeout=${v('n_first_timeout', 'count')} ` +
    `retry_ok=${v('n_retry_ok', 'count')} retry_503=${v('n_retry_c503', 'count')} p95=${v('req', 'p(95)').toFixed(0)}ms\n`;
  return out;
}
