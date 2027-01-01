// 몰릴 때 앱 CPU를 쓰는 곳 찾기(#737) S1: API 하나를 정한 속도로 따로 보낸다(k6 2.2.0). cpu_run.py가 부른다.
//   API=bookmarks|trip_place_details|trip_place_photos|gap|pending, RATE(건/초), DURATION_S(초)
// 주소와 사용자는 섞은 흐름(2027-01-01-admission-queue/tools/features_app_retry.js의 mix)과 같게 고른다(사용자 1~150, 여행 = 사용자 번호).
// 속도를 앱 CPU 0.35가 차지 않게 낮게 두므로 다시 시도 규칙은 넣지 않는다(503이 나면 그대로 센다).
// 토큰은 지난 시험과 같은 격리 시험 전용 공개 값(TEST_JWT_SECRET)으로 그때그때 만든다. 값을 출력하지 않는다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import {Trend} from 'k6/metrics';

const BASE = __ENV.BASE;
const SECRET = __ENV.TEST_JWT_SECRET;
const API = __ENV.API;
const RATE = Number(__ENV.RATE || 10);
const DURATION_S = Number(__ENV.DURATION_S || 180);
const USERS = 150;
const req = new Trend('req', true);

export const options = {
  scenarios: {main: {executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${DURATION_S}s`,
    preAllocatedVUs: 60, maxVUs: 60, gracefulStop: '30s'}},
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
function tripPlaceId(u, day, slot) { return ((u - 1) * 3 + (day - 1)) * 4 + slot; }

const PATHS = {
  bookmarks: (i, u) => ['GET /api/bookmarks', '/api/bookmarks'],
  trip_place_details: (i, u) => ['GET /api/trip-places/{id}/details', `/api/trip-places/${tripPlaceId(u, 1 + (i % 3), 1 + (i % 4))}/details`],
  trip_place_photos: (i, u) => ['GET /api/trip-places/{id}/photos', `/api/trip-places/${tripPlaceId(u, 1 + (i % 3), 1 + (i % 4))}/photos`],
  gap: (i, u) => ['GET /api/trips/{tripId}/days/{day}/gap-recommendations', `/api/trips/${u}/days/${1 + (i % 3)}/gap-recommendations`],
  pending: (i, u) => ['GET /api/places/pending', '/api/places/pending'],
};

export default function () {
  const i = exec.scenario.iterationInTest;
  const u = 1 + (i % USERS);
  const [key, path] = PATHS[API](i, u);
  const r = http.get(`${BASE}${path}`, {headers: {Authorization: 'Bearer ' + token(u)}, timeout: '30s', tags: {name: key}});
  req.add(r.timings.duration, {api: key, st: String(r.status)});
}
