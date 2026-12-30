// 지난 시험의 features.js(고치지 않음)를 그대로 쓰고 난수 씨앗만 고정한다(#712).
// k6 2.2.0은 options.randomSeed를 받지 않는다(모르는 항목 경고). 그래서 VU마다 Math.random을 씨앗 있는 생성기(mulberry32)로 바꾼다.
// 씨앗 = SEED(-e SEED=712, 기본 712)와 VU 번호(__VU). 같은 VU는 묶음마다 같은 순서의 값을 받는다(세션 선택, 생각 시간, 장소 고르기).
// 응답 시간에 따라 VU가 도는 횟수는 달라질 수 있어 묶음 전체 요청 순서까지 같지는 않다(README 4.6).
import * as F from '../../2026-12-30-all-features/tools/features.js';

function mulberry32(a) {
  return function () {
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
const SEED = Number(__ENV.SEED || 712);
Math.random = mulberry32((SEED * 1000003 + __VU * 7919) | 0);

export const options = F.options;
export const solo = F.solo;
export const burst = F.burst;
export const analysis = F.analysis;
export const mix = F.mix;
export const mixSse = F.mixSse;
export const mixAdmin = F.mixAdmin;
export const handleSummary = F.handleSummary;
