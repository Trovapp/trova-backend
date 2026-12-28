// 서버 메모리 아끼기 0단계(#587) 혼합 부하. 사용자(VU)마다 요청 → 1초 쉼을 반복한다(closed model).
// 비율(추정, 실제 트래픽 분석 아님): 여행 상세 40, 여행 목록 15, 장소 목록 15, 메모 수정 15, 사진(무거움) 12, 영상 공유(무거움) 3.
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const tokens = JSON.parse(open('/private/tokens.json'));
const NAMES = ['detail', 'trips', 'places', 'memo', 'photo', 'share'];
const latency = {};
for (const n of NAMES) latency[n] = new Trend('lat_' + n, true);
const all = new Trend('lat_all', true);
const CLASSES = ['ok', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout'];
const counters = {};
for (const c of CLASSES) counters[c] = new Counter('n_' + c);
const perName = {};
for (const n of NAMES) for (const c of CLASSES) perName[n + '_' + c] = new Counter('n_' + n + '_' + c);
const retryAfter = new Counter('n_retry_after');
const over30s = new Counter('n_over_30s');
const status500 = new Counter('n_status_500');

const LABEL = __ENV.LABEL || 'stage';
const OFFSET = Number(__ENV.OFFSET || 0);
export const options = {
  scenarios: {load: {executor: 'constant-vus', vus: Number(__ENV.VUS || 1), duration: __ENV.DURATION || '60s', gracefulStop: '70s'}},
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
};

// MIX: full(기본, 전부) · light(조회·메모만 — 무거운 일 없음) · photo(light+사진) · share(light+영상 공유).
// 일부만 고르면 남은 것끼리 같은 비율로 나눈다. 예열·보정·대체 회차가 고른다.
const WEIGHTS = {detail: 40, trips: 15, places: 15, memo: 15, photo: 12, share: 3};
const MIX = __ENV.MIX || 'full';
const ACTIVE = NAMES.filter((n) => MIX === 'full' || ['detail', 'trips', 'places', 'memo'].includes(n) || n === MIX);
const TOTAL = ACTIVE.reduce((a, n) => a + WEIGHTS[n], 0);

function pick() {
  let x = Math.random() * TOTAL;
  for (const n of ACTIVE) {
    if (x < WEIGHTS[n]) return n;
    x -= WEIGHTS[n];
  }
  return ACTIVE[ACTIVE.length - 1];
}

function classify(status) {
  if (status === 0) return 'timeout';
  if (status < 400) return 'ok';
  if (status === 429) return 'c429';
  if (status === 503) return 'c503';
  if (status >= 500) return 'c5xx';
  return 'c4xx';
}

export default function () {
  const vu = exec.vu.idInTest;
  const u = ((vu - 1) % tokens.length) + 1;
  const iter = exec.vu.iterationInScenario;
  const name = pick();
  const headers = {Authorization: `Bearer ${tokens[u - 1]}`, 'Content-Type': 'application/json'};
  let method = 'GET', path = `/api/trips/${u}`, body = null;
  if (name === 'trips') path = '/api/trips';
  if (name === 'places') path = '/api/places';
  if (name === 'memo') { method = 'PATCH'; path = `/api/trip-places/${(u - 1) * 4 + 1}/details`; body = JSON.stringify({memo: `memdiet-${LABEL}-${vu}-${iter}`}); }
  if (name === 'photo') path = `/api/places/${1 + ((OFFSET + vu * 1000 + iter) % 20000)}/photos`;
  if (name === 'share') {
    method = 'POST'; path = '/api/shares';
    const id = `m587${LABEL.replace(/[^A-Za-z0-9]/g, '')}v${vu}i${iter}`;
    body = JSON.stringify({url: iter % 2 ? `https://www.youtube.com/shorts/${id}` : `https://www.instagram.com/reel/${id}/`});
  }
  const r = http.request(method, `http://app:8080${path}`, body, {headers, timeout: '60s', tags: {name}});
  const c = classify(r.status);
  counters[c].add(1);
  perName[name + '_' + c].add(1);
  if (r.status === 500) status500.add(1);
  if ((r.status === 429 || r.status === 503) && r.headers['Retry-After']) retryAfter.add(1);
  if (r.timings.duration >= 30000) over30s.add(1);
  latency[name].add(r.timings.duration);
  all.add(r.timings.duration);
  sleep(1);
}

export function handleSummary(data) {
  const out = {};
  out[`/out/k6-${LABEL}.json`] = JSON.stringify(data);
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  out.stdout = `${LABEL}: reqs=${v('http_reqs', 'count')} rps=${v('http_reqs', 'rate').toFixed(2)} p95=${v('lat_all', 'p(95)').toFixed(0)}ms ` +
    `ok=${v('n_ok', 'count')} 4xx=${v('n_c4xx', 'count')} 429=${v('n_c429', 'count')} 503=${v('n_c503', 'count')} ` +
    `5xx=${v('n_c5xx', 'count')} timeout=${v('n_timeout', 'count')}\n`;
  return out;
}
