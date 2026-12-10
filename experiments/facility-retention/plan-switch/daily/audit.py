from collections import Counter,defaultdict
from pathlib import Path
import csv,json,gzip,re,math
import sys
p=Path(sys.argv[1])
def read(key, suffix):
 with (p/f'plan-switch-daily-{key}-{suffix}.tsv').open() as f:
  return list(csv.DictReader(f,delimiter='\t'))
def p95(v): return sorted(v)[math.ceil(.95*len(v))-1]
def close(a,b): assert abs(float(a)-float(b))<.00001,(a,b)
def seq(xs):return sum(a!=b for a,b in zip(xs,xs[1:]))
totals=Counter()
for pct in (100,10):
 for variant in ('original','fixed'):
  for mode,rep in [('trace',i) for i in (1,2,3)]+[('control',1)]:
   key=('' if mode=='trace' else 'control-')+f'{variant}-{pct}-r{rep}'
   dd=read(key,'rows'); qq=read(key,'queries'); ww=read(key,'wakes'); pp=read(key,'publish'); ss=read(key,'stats'); mm={r['key']:r['value'] for r in read(key,'meta')}
   assert len(dd)==(10 if mode=='trace' else 2)
   assert int(mm['seedSettleSeconds'])>=60 and mm['innodb_stats_auto_recalc']=='1'
   snap=[r for r in ss if r['phase']=='settling-seconds' and r['dayIndex']==mm['seedSettleSeconds']]
   assert len(snap)==2 and all(int(r['approxNRows'])>0 and int(r['primaryPrefixCardinality'])>0 for r in snap)
   assert int(mm['batch'])==128
   if mode=='trace':
    with gzip.open(p/f'plan-switch-daily-{key}-trace.jsonl.gz','rt') as z:
     traced=[json.loads(s) for s in z]
    assert len(traced)==len(qq)
    for t,q in zip(traced,qq):
     assert [t['day'],t['wake'],t['ordinal']]==[int(q[k]) for k in ('day','wake','ordinal')]
     raw=json.dumps(t['trace'])
     ix=re.search(r'"refine_plan"\s*:\s*\[\s*\{\s*"table"\s*:\s*"([^"]+)',raw)[1]
     assert q['plan']==('confirmation-first' if 'rhv_report_confirmation' in ix else 'report-first' if 'rhv_report_student_data' in ix else 'BAD'),ix
   else: assert all(q['plan']=='unmeasured' for q in qq)
   assert len({q['event'] for q in qq})==len(qq)
   for r in dd:
    d=r['day'];qs=[q for q in qq if q['day']==d];w=[q for q in ww if q['day']==d];pub=[q for q in pp if q['day']==d]
    assert r['identityAudit']=='pass' and int(r['deadlocks'])==0 and int(r['verifiedEndBindings'])==24
    assert len(qs)==int(r['queryN'])==sum(int(x['queryN']) for x in w)
    assert all(float(b['startMs'])-float(a['finishMs'])>=14999 for a,b in zip(w,w[1:])),(key,d,w)
    assert len(w)==int(r['wakes'])
    assert w[-1]['remainingSummary']==w[-1]['remainingDetail']=='0'
    assert int(r['queryRows'])==sum(int(q['rowsExamined']) for q in qs)
    close(r['queryMs'],sum(float(q['queryMs']) for q in qs))
    assert len(pub)==24 and len({x['roster'] for x in pub})==24
    assert len(set(x['scheduledWake'] for x in pub))>=2
    before=[float(q['durationMs']) for q in pub if float(q['startMs'])<float(r['drainMs'])]
    active=[float(q['durationMs']) for q in pub if any(float(q['startMs'])<float(e['finishMs']) and float(q['startMs'])+float(q['durationMs'])>float(e['startMs']) for e in w)]
    assert len(before)==int(r['publishedStartingBeforeDrain']) and len(active)==int(r['pubOverlappedWake'])
    close(p95(before),r['pubP95Ms']);close(max(before),r['pubMaxMs'])
    if active:close(p95(active),r['pubActiveP95Ms']);close(max(active),r['pubActiveMaxMs'])
   totals[mode+' days']+=len(dd);totals[mode+' queries']+=len(qq);totals[mode+' publications']+=len(pp)
   print(key,'OK')
print('TOTALS',dict(totals))
