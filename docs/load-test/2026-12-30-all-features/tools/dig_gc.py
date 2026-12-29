"""gc.log 구간 요약(Young·Full 횟수, 멈춘 시간과 비율, Full GC 뒤 남은 힙). 사용: dig_gc.py <gc.log.gz> <이름:시작:끝>..."""
import gzip, re, sys
from datetime import datetime
L = []
pat = re.compile(r'^\[([^\]]+)\].*GC\(\d+\) Pause (Young|Full) \(([^)]*)\) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms')
for line in gzip.open(sys.argv[1], 'rt', encoding='utf-8', errors='replace'):
    m = pat.search(line)
    if m:
        t = datetime.strptime(m.group(1), '%Y-%m-%dT%H:%M:%S.%f%z').timestamp()
        L.append((t, m.group(2), m.group(3), int(m.group(4)), int(m.group(5)), int(m.group(6)), float(m.group(7))))
for spec in sys.argv[2:]:
    n, a, b = spec.split(':'); a = float(a); b = float(b)
    w = [x for x in L if a <= x[0] <= b]
    full = [x for x in w if x[1] == 'Full']; young = [x for x in w if x[1] == 'Young']
    after = sorted(x[4] for x in full)
    print(n, f'secs={b-a:.0f} young={len(young)} full={len(full)} pause_s={sum(x[6] for x in w)/1000:.1f} ({100*sum(x[6] for x in w)/1000/(b-a):.0f}%)',
          f'full_after_MiB_p50={after[len(after)//2] if after else "-"} max_heap_MiB={max((x[5] for x in w), default="-")}',
          'causes=' + str({c: sum(1 for x in full if x[2] == c) for c in set(x[2] for x in full)}))
