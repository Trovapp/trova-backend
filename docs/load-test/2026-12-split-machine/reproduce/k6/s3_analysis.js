// S3 동시 분석: 영상 분석 N개(1·2·3·5·8)를 같은 순간 시작하고 끝날 때까지 기다린다(PRD 5절).
// - 사용자마다 다른 영상(같은 영상 합류·재사용 ADR 0067이 섞이지 않게). 사용자는 OFFSET+1부터(S1 흐름 사용자와 겹치지 않게).
// - 영상 목록: URLS 파일(한 줄에 하나, #로 시작하는 줄은 무시). 기본은 T83 목록(docs/memory-diet/07-memory-aware-limits/reproduce/urls.txt).
//   URL_START부터 N개를 쓴다. 회차마다 URL_START를 바꾸면 같은 영상의 7일 재사용(alreadyAnalyzed)을 피한다.
// - 접수: POST /api/shares. 끝: GET /api/places/pending을 5초마다 보고, 그 작업이 목록에서 빠지면 DONE, status FAILED면 실패.
// - 실제 외부 API(Gemini)를 쓴다. 서버 쪽 관문이 Gemini 429 한 건에 Gemini를 멈춘다. 실패 이유 AI_QUOTA가 보이면 다음 회차를 멈춘다.
// 사용: k6 run -e BASE=... -e TOKENS=... -e OUT=... -e N=3 -e OFFSET=280 -e URLS=<urls.txt> -e URL_START=0 -e LABEL=s3-n3 s3_analysis.js
import http from 'k6/http';
import {sleep} from 'k6';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';

const rows = JSON.parse(open(__ENV.TOKENS));
const URLS = open(__ENV.URLS).split('\n').map((s) => s.trim()).filter((s) => s && !s.startsWith('#'));
const N = Number(__ENV.N || 1);
const OFFSET = Number(__ENV.OFFSET || 280);
const URL_START = Number(__ENV.URL_START || 0);
const BASE = __ENV.BASE;
const OUT = __ENV.OUT;
const LABEL = __ENV.LABEL || `s3-n${N}`;
const START_DELAY_S = Number(__ENV.START_DELAY_S || 10);
const MAX_WAIT_S = Number(__ENV.MAX_WAIT_S || 900);

const analysis = new Trend('analysis_ms', true);
const submit = new Trend('lat_share', true);
const pendingLat = new Trend('lat_pending', true);
const done = new Counter('n_analysis_done');
const failed = new Counter('n_analysis_failed');
const timedOut = new Counter('n_analysis_timeout');
const reused = new Counter('n_analysis_reused');
const submitBad = new Counter('n_share_bad');
const aiQuota = new Counter('n_ai_quota');

export const options = {
  scenarios: {analysis: {executor: 'per-vu-iterations', vus: N, iterations: 1, maxDuration: `${MAX_WAIT_S + 60}s`}},
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)'],
};

export function setup() {
  if (URL_START + N > URLS.length) throw new Error(`urls: need ${URL_START + N}, have ${URLS.length}`);
  if (OFFSET + N > rows.length) throw new Error(`tokens: need ${OFFSET + N}, have ${rows.length}`);
  return {startAt: Date.now() + START_DELAY_S * 1000};
}

export default function (data) {
  const i = exec.vu.idInTest - 1;
  const u = OFFSET + i + 1;
  const headers = {Authorization: `Bearer ${rows[u - 1].token}`, 'Content-Type': 'application/json'};
  const wait = data.startAt - Date.now();
  if (wait > 0) sleep(wait / 1000);
  const t0 = Date.now();
  const r = http.post(`${BASE}/api/shares`, JSON.stringify({url: URLS[URL_START + i]}), {headers, timeout: '30s', tags: {step: 'share'}});
  submit.add(r.timings.duration);
  if (r.status >= 300) {
    submitBad.add(1);
    console.log(`${LABEL} vu${i + 1}: share status ${r.status}`);
    return;
  }
  const body = JSON.parse(r.body);
  if (body.alreadyAnalyzed) reused.add(1);
  while ((Date.now() - t0) / 1000 < MAX_WAIT_S) {
    sleep(5);
    const p = http.get(`${BASE}/api/places/pending`, {headers, timeout: '30s', tags: {step: 'pending'}});
    pendingLat.add(p.timings.duration);
    if (p.status !== 200) continue;
    const job = JSON.parse(p.body).find((j) => j.jobId === body.jobId);
    if (!job) {
      done.add(1);
      analysis.add(Date.now() - t0);
      return;
    }
    if (job.status === 'FAILED') {
      failed.add(1);
      if (job.failureReason === 'AI_QUOTA') aiQuota.add(1);
      analysis.add(Date.now() - t0);
      console.log(`${LABEL} vu${i + 1}: FAILED ${job.failureReason || ''}`);
      return;
    }
  }
  timedOut.add(1);
}

export function handleSummary(data) {
  const m = data.metrics;
  const v = (k, f) => (m[k] && m[k].values[f] !== undefined ? m[k].values[f] : 0);
  const out = {};
  out[`${OUT}/k6-${LABEL}.json`] = JSON.stringify(data);
  out.stdout = `${LABEL}: n=${N} done=${v('n_analysis_done', 'count')} failed=${v('n_analysis_failed', 'count')} ` +
    `timeout=${v('n_analysis_timeout', 'count')} reused=${v('n_analysis_reused', 'count')} share_bad=${v('n_share_bad', 'count')} ` +
    `ai_quota=${v('n_ai_quota', 'count')} analysis_med=${(v('analysis_ms', 'med') / 1000).toFixed(1)}s ` +
    `analysis_max=${(v('analysis_ms', 'max') / 1000).toFixed(1)}s pending_p95=${v('lat_pending', 'p(95)').toFixed(0)}ms\n`;
  return out;
}
