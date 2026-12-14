#!/usr/bin/env python3
"""T89: 영상별 채점(score.json per_run)과 운영 품질 로그 줄을 job id로 맞춰, 어떤 지표가 오답과 같이 움직이는지 본다.

레포에 남긴 사본이다. 실제 실행본과 다른 점: 측정 폴더를 인자로 받는다(score.json, quality-lines.txt, raw/가 있는 폴더).
사용: python t89_join.py <측정 폴더>
"""
import json, re, sys
from collections import Counter
from pathlib import Path

D = Path(sys.argv[1])
score = {r['video_no']: r for r in json.loads((D / 'score.json').read_text())['per_run']}
raw = {json.loads(f.read_text())['video_no']: json.loads(f.read_text()) for f in (D / 'raw').glob('*.json')}
q = {}
for line in (D / 'quality-lines.txt').read_text(encoding='utf-8').splitlines():
    m = re.match(r'ProcessingJob (\d+) 품질: (.*)', line)
    if m:
        q[int(m.group(1))] = dict(kv.split('=', 1) for kv in m.group(2).split())

rows = []
for no, r in sorted(raw.items()):
    s = score.get(no, {})
    qq = q.get(r.get('job_id'), {})
    ans = s.get('tp', 0) + s.get('fn', 0)
    rows.append({'no': no, 'platform': r.get('platform'), 'answers': ans, 'tp': s.get('tp', 0), 'fp': s.get('fp', 0),
                 'fn': s.get('fn', 0), 'amb': s.get('ambiguous', 0), 'outcome': qq.get('outcome', '?'),
                 'places': int(qq['places']) if qq.get('places', '').isdigit() else 0, 'cand': int(qq.get('candidates', -1)) if qq.get('candidates', '').lstrip('-').isdigit() else None,
                 'dropped': int(qq.get('dropped', -1)) if qq.get('dropped', '').lstrip('-').isdigit() else None,
                 'mismatch': int(qq.get('nameMismatch', 0)) if qq.get('nameMismatch', '').isdigit() else None})
(D / 'joined.json').write_text(json.dumps(rows, ensure_ascii=False, indent=1))

print('품질 줄 매칭', sum(1 for r in rows if r['outcome'] != '?'), '/', len(rows))
print('outcome 분포', Counter(r['outcome'] for r in rows))

# 1) 영상 단위 놓침: 정답에 장소가 있는데 하나도 못 맞춤(tp=0, answers>0)
miss = [r for r in rows if r['answers'] > 0 and r['tp'] == 0]
zero = [r for r in rows if r['outcome'] != 'places']
print('\n[영상 통째 놓침] 정답 있는데 0곳 맞춤:', len(miss), [(r['no'], r['outcome'], r['places']) for r in miss])
print('outcome≠places 영상:', len(zero), [(r['no'], r['outcome'], r['answers']) for r in zero])
caught = [r for r in miss if r['outcome'] != 'places']
print('놓침 중 outcome으로 잡힌 것:', len(caught), '/', len(miss))
false_alarm = [r for r in zero if r['answers'] == 0]
print('outcome≠places 인데 정답도 0(맞는 판정):', len(false_alarm))


# 2) 부분 놓침(fn) vs dropped
def rate(group, key):
    g = [r for r in group]
    if not g:
        return '-'
    fn = sum(r['fn'] for r in g); ans = sum(r['answers'] for r in g)
    return f"{len(g)}개 영상, 놓침 {fn}/{ans} ({fn / ans:.0%})" if ans else f'{len(g)}개'


ok = [r for r in rows if r['outcome'] == 'places']
print('\n[후보 탈락 dropped 와 놓침]')
print(' dropped=0 :', rate([r for r in ok if r['dropped'] == 0], 'fn'))
print(' dropped>=1:', rate([r for r in ok if r['dropped'] and r['dropped'] >= 1], 'fn'))
print(' dropped>=3:', rate([r for r in ok if r['dropped'] and r['dropped'] >= 3], 'fn'))


# 3) 이름 불일치 vs 오탐(fp)
def fprate(g):
    fp = sum(r['fp'] for r in g); pl = sum(r['places'] for r in g if r['places'] > 0)
    return f"{len(g)}개 영상, 오탐 {fp}/{pl} ({fp / pl:.0%})" if pl else f'{len(g)}개'


print('\n[카카오 이름 불일치와 오탐]')
print(' mismatch=0 :', fprate([r for r in ok if r['mismatch'] == 0]))
print(' mismatch>=1:', fprate([r for r in ok if r['mismatch'] and r['mismatch'] >= 1]))
tot_mm = sum(r['mismatch'] or 0 for r in ok); tot_fp = sum(r['fp'] for r in ok)
print(' 전체 불일치', tot_mm, '건 / 전체 오탐', tot_fp, '건')

# 플랫폼별
for p in ('youtube_shorts', 'instagram_reel'):
    g = [r for r in rows if r['platform'] == p]
    tp = sum(r['tp'] for r in g); fn = sum(r['fn'] for r in g); fp = sum(r['fp'] for r in g)
    print(f'\n{p}: 영상 {len(g)}, 재현율 {tp / (tp + fn):.3f}, 정밀도 {tp / (tp + fp):.3f}, outcome', Counter(r['outcome'] for r in g))
