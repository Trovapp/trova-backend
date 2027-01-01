// 요청당 앱 CPU 줄이기(#739) M3: 여행 목록(GET /api/trips)만 정한 속도로 보낸다(k6 2.2.0). request_run.py가 부른다.
//   USERS=여행이 있는 사용자 ID(쉼표), RATE(건/초), DURATION_S(초)
// 목록은 사용자마다 20초 재사용한다(ADR 0062). 사용자를 차례로 돌려 한 사용자가 20초 안에 다시 오지 않게 한다(사용자 수 ÷ RATE > 20초).
// 다시 시도 규칙은 넣지 않는다(503이 나면 그대로 센다). 토큰은 지난 시험과 같은 격리 시험 전용 공개 값(TEST_JWT_SECRET)으로 만든다. 값을 출력하지 않는다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import {Trend} from 'k6/metrics';

const BASE = __ENV.BASE;
const SECRET = __ENV.TEST_JWT_SECRET;
const USERS = (__ENV.USERS || '').split(',').filter((x) => x).map(Number);
const RATE = Number(__ENV.RATE || 10);
const DURATION_S = Number(__ENV.DURATION_S || 180);
const req = new Trend('req', true);

export const options = {
  scenarios: {main: {executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${DURATION_S}s`,
    preAllocatedVUs: 40, maxVUs: 40, gracefulStop: '30s'}},
  systemTags: ['status'], discardResponseBodies: true,
};

function b64url(s) { return encoding.b64encode(s, 'rawurl'); }
const tokens = {};
function token(u) {
  if (tokens[u]) return tokens[u];
  const now = Math.floor(Date.now() / 1000);
  const signing = b64url(JSON.stringify({alg: 'HS256', typ: 'JWT'})) + '.' + b64url(JSON.stringify({sub: String(u), iat: now, exp: now + 6 * 3600}));
  tokens[u] = signing + '.' + crypto.hmac('sha256', SECRET, signing, 'base64rawurl');
  return tokens[u];
}

export default function () {
  const i = exec.scenario.iterationInTest;
  const u = USERS[i % USERS.length];
  const r = http.get(`${BASE}/api/trips`, {headers: {Authorization: 'Bearer ' + token(u)}, timeout: '30s', tags: {name: 'GET /api/trips'}});
  req.add(r.timings.duration, {api: 'GET /api/trips', st: String(r.status)});
}
