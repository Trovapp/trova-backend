import csv,gzip,glob,sys,json
from datetime import datetime
from collections import defaultdict
R=sys.argv[1]; pc=lambda v,q:(sorted(v)[min(len(v)-1,int(q*len(v)))] if v else float('nan'))
order=[('a','before-1'),('a','real-1'),('a','real-2'),('a','before-2'),('b','real-1'),('b','before-1'),('b','before-2'),('b','real-2')]
out=defaultdict(lambda:defaultdict(list))
for n,b in order:
    f=glob.glob(f'{R}/{n}-{b}/requests-*.csv.gz')[0]; rows=[r for r in csv.DictReader(gzip.open(f,'rt'))]
    for r in rows: r['t']=datetime.fromisoformat(r['ts']).timestamp()
    t0=min(r['t'] for r in rows if r['prep']=='0'); side='전' if 'before' in b else '후'
    for i,u in enumerate((50,100,150)):
        w=[r for r in rows if t0+160*i+10<=r['t']<t0+160*(i+1) and r['prep']=='0' and r['f']!='sse' and r['att']=='1']
        ok=[float(r['ms']) for r in w if r['st'][0] in '23']; memo=[float(r['ms']) for r in w if r['st'][0] in '23' and r['api']=='PATCH /api/trip-places/{id}/details']
        o=out[u]; m={'성공p95':pc(ok,.95),'성공p50':pc(ok,.5),'503%':100*sum(r['st']=='503' for r in w)/len(w),'메모p50':pc(memo,.5),'메모p95':pc(memo,.95),'요청':len(w)}
        for k,v in m.items(): o[k].append((side,v))
for u in out:
    print(u,'명')
    for k,v in out[u].items():
        A=[x for s,x in v if s=='전']; B=[x for s,x in v if s=='후']; mA,mB=sum(A)/4,sum(B)/4; sep=max(A)<min(B) or max(B)<min(A); big=abs(mA-mB)>max(max(A)-min(A),max(B)-min(B))
        print('  %-6s 전 %s | 후 %s | 평균 %.1f → %.1f | %s'%(k,' '.join('%.1f'%x for x in A),' '.join('%.1f'%x for x in B),mA,mB,'차이' if sep and big else '확인 못함'))
