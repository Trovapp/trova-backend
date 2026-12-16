// S2 몰림: 같은 순간 N명이 같은 여행 상세와 같은 장소 사진을 누른다(PRD 5절, 20·50·100명).
// - 여행은 seed의 몰림 여행(id = 사용자 수 + 1, 사용자 1이 주인, 나머지 모두 EDITOR). 장소는 그 여행 첫 장소.
// - setup()이 시작 시각(지금 + START_DELAY_S초)을 정하고, VU마다 그 시각까지 기다린 뒤 한 번에 보낸다.
//   앱처럼 한 화면 요청을 동시에(batch): 여행 상세 묶음 5개 → 장소 상세 + 사진(앱 시간 초과 10초).
// - 장소는 seed에서 사진·요약이 이미 저장된 곳이라 외부 API를 부르지 않는다(DB·앱만 잰다).
// 사용: k6 run -e BASE=http://<서버>:18080 -e TOKENS=<tokens.json> -e OUT=<폴더> -e USERS=50 -e CROWD_TRIP=301 -e LABEL=s2-u50 s2_crowd.js
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const rows = JSON.parse(open(__ENV.TOKENS));
const USERS = Number(__ENV.USERS || 20);
const BASE = __ENV.BASE;
const OUT = __ENV.OUT;
const LABEL = __ENV.LABEL || `s2-u${USERS}`;
const CROWD_TRIP = Number(__ENV.CROWD_TRIP || rows.length + 1);
const START_DELAY_S = Number(__ENV.START_DELAY_S || 10);

const CLASSES = ['ok', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout'];
// 여행 묶음 5개는 경로별(trip_detail·share_link·bookmarks·folders·gap)로도 잰다(T92). trip은 다섯을 합친 값(이전 회차와 비교용).
const TRIP_STEPS = ['trip_detail', 'share_link', 'bookmarks', 'folders', 'gap'];
const STEPS = ['trip', ...TRIP_STEPS, 'place_detail', 'photo'];
const lat = {};
const cnt = {};
for (const s of STEPS) {
  lat[s] = new Trend('lat_' + s, true);
  for (const c of CLASSES) cnt[s + '_' + c] = new Counter('n_' + s + '_' + c);
}
const all = new Trend('lat_all', true);
const total = {};
for (const c of CLASSES) total[c] = new Counter('n_' + c);
const skew = new Trend('start_skew_ms');

export const options = {
  scenarios: {crowd: {executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '120s'}},
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  setupTimeout: '60s',
};

function classify(status) {
  if (status === 0) return 'timeout';
  if (status < 400) return 'ok';
  if (status === 429) return 'c429';
  if (status === 503) return 'c503';
  if (status >= 500) return 'c5xx';
  return 'c4xx';
}

function auth(u) {
  return {Authorization: `Bearer ${rows[u - 1].token}`, 'Content-Type': 'application/json'};
}

export function setup() {
  // 주인(사용자 1)으로 몰림 여행의 첫 장소를 찾는다.
  const r = http.get(`${BASE}/api/trips/${CROWD_TRIP}`, {headers: auth(1), timeout: '30s'});
  if (r.status !== 200) throw new Error(`crowd trip ${CROWD_TRIP} status ${r.status}`);
  const trip = JSON.parse(r.body);
  const place = (((trip.days || [])[0] || {}).places || [])[0];
  if (!place) throw new Error('crowd trip has no place');
  return {placeId: place.id, startAt: Date.now() + START_DELAY_S * 1000};
}

function send(list) {
  const res = http.batch(list.map((x) => ['GET', BASE + x.path, null,
    {headers: auth(x.u), timeout: x.timeout || '30s', tags: {step: x.step}, responseType: 'none'}]));
  for (let i = 0; i < list.length; i++) {
    const c = classify(res[i].status);
    const steps = TRIP_STEPS.includes(list[i].step) ? ['trip', list[i].step] : [list[i].step];
    total[c].add(1);
    for (const s of steps) {
      cnt[s + '_' + c].add(1);
      lat[s].add(res[i].timings.duration);
    }
    all.add(res[i].timings.duration);
  }
}

export default function (data) {
  const u = ((exec.vu.idInTest - 1) % rows.length) + 1;
  const wait = data.startAt - Date.now();
  if (wait > 0) sleep(wait / 1000);
  skew.add(Date.now() - data.startAt);
  send([
    {step: 'trip_detail', u, path: `/api/trips/${CROWD_TRIP}`},
    {step: 'share_link', u, path: `/api/trips/${CROWD_TRIP}/share-link`},
    {step: 'bookmarks', u, path: '/api/bookmarks'}, {step: 'folders', u, path: '/api/bookmarks/folders'},
    {step: 'gap', u, path: `/api/trips/${CROWD_TRIP}/days/1/gap-recommendations`},
  ]);
  send([
    {step: 'place_detail', u, path: `/api/trip-places/${data.placeId}/details`},
    {step: 'photo', u, path: `/api/trip-places/${data.placeId}/photos`, timeout: '10s'},
  ]);
}

export function handleSummary(data) {
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  const out = {};
  out[`${OUT}/k6-${LABEL}.json`] = JSON.stringify(data);
  out.stdout = `${LABEL}: users=${USERS} reqs=${CLASSES.reduce((a, c) => a + v('n_' + c, 'count'), 0)} ` +
    `p95=${v('lat_all', 'p(95)').toFixed(0)}ms trip_p95=${v('lat_trip', 'p(95)').toFixed(0)}ms ` +
    TRIP_STEPS.map((s) => `${s}_p95=${v('lat_' + s, 'p(95)').toFixed(0)}ms ${s}_503=${v('n_' + s + '_c503', 'count')}`)
      .join(' ') + ' ' +
    `photo_p95=${v('lat_photo', 'p(95)').toFixed(0)}ms ok=${v('n_ok', 'count')} 4xx=${v('n_c4xx', 'count')} ` +
    `429=${v('n_c429', 'count')} 503=${v('n_c503', 'count')} 5xx=${v('n_c5xx', 'count')} timeout=${v('n_timeout', 'count')} ` +
    `start_skew_p95=${v('start_skew_ms', 'p(95)').toFixed(0)}ms\n`;
  return out;
}
