"""Check independently keyed artifacts, condition counts, trace completeness, and decision summaries."""
import argparse,csv,gzip,json,statistics
from collections import Counter,defaultdict
from pathlib import Path

def rows(p):
    op=gzip.open if p.suffix=='.gz' else open
    with op(p,'rt') as inp: return list(csv.DictReader(inp,delimiter='\t'))
def payload(p):
    with gzip.open(p,'rt') as inp:return list(map(json.loads,inp))
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('root',type=Path);p.add_argument('--partial',action='store_true')
 a=p.parse_args();root=a.root; runs=rows(root/'plan-switch-wait.tsv'); chunks=rows(root/'plan-switch-chunks.tsv.gz')
 transitions=rows(root/'plan-switch-trace-transitions.tsv') if (root/'plan-switch-trace-transitions.tsv').exists() else []
 updates=rows(root/'plan-switch-stats-updates.tsv') if (root/'plan-switch-stats-updates.tsv').exists() else []
 groups=defaultdict(list)
 byrun=defaultdict(list)
 for row in chunks:byrun[row['run']].append(row)
 # Distinguish the plan of the diagnostic EXPLAIN from that of the actual SELECT.
 raw=payload(root/'plan-switch-trace-optimizer.jsonl.gz')
 ex=payload(root/'plan-switch-trace-explain.jsonl.gz')
 keys=lambda arr:{(r['run'],int(r['poll'])) for r in arr}
 assert len(keys(raw))==len(raw)==len(ex) and keys(raw)==keys(ex)
 assert keys(raw)=={(x['run'],int(x['poll'])) for x in chunks if x['chosenFirst']}
 for r in runs:
    grp=(r['mode'],int(r['delaySeconds']));groups[grp].append(r); rec=byrun[r['run']];q=[x for x in rec if x['rowsExamined']]
    assert len(q)==int(r['calls']) and sum(int(x['rowsExamined']) for x in q)==int(r['rowsExamined'])
    assert sum(int(x['changed']) for x in rec)==12600 and int(r['deadlocks'])==int(r['retries'])==0
    planned=[x for x in q if x['chosenFirst']]
    assert len(planned)==int(r['tracedCalls'])
    assert all(x['reportCostType'] in {'two-table','prefix-only','prefix-pruned'} and x['confirmationCostType'] in {'two-table','prefix-only','prefix-pruned'} for x in planned)
    if grp==('full',0): assert len(planned)==len(q)
    if grp==('sparse',0):
        expected={int(x['poll']) for x in q if int(x['poll'])==1 or 39<=int(x['poll'])<=52 or int(x['poll'])%16==0}
        assert expected=={int(x['poll']) for x in planned}
    if grp[0]=='control': assert not planned
 if not a.partial:
    for g in [('control',0),('control',15),('control',60),('full',0),('sparse',0)]:assert len(groups[g])==5,(g,len(groups[g]))
 for group,rr in groups.items():
    ms=lambda k:[float(x[k]) for x in rr]
    print('GROUP',group,len(rr), 'drain_ms_med_min_max',tuple(round(f(ms('drainMs')),3) for f in (statistics.median,min,max)),
          'examined_med_min_max',tuple(f(ms('rowsExamined')) for f in (statistics.median,min,max)),
          'query_ms_median',round(statistics.median(ms('queryMs')),3),'max_query_ms_median',round(statistics.median(ms('queryMaxMs')),3),
          'first_100k',Counter(x['first100kPollProductiveFacility'] for x in rr),'first_chosen_confirmation',Counter(x['firstConfirmationPlanPollProductiveFacility'] for x in rr),
          'pre_Cest',[x['preConfirmRows'] for x in rr],'pre_Cdistinct',[x['preConfirmPrimaryDistinct1'] for x in rr])
 for r in runs:
    if r['mode']!='full':continue
    rec=byrun[r['run']]
    tr=[x for x in transitions if x['run']==r['run'] and x['comparison']=='same-facility' and x['afterChosenFirst']=='confirmation']
    diff=Counter(x['beforeStatsFingerprint']!=x['afterStatsFingerprint'] for x in tr)
    ds=[(u['table'],u['beforePoll'],u['afterPoll'],u['afterNRows']) for u in updates if u['run']==r['run']]
    print('RUN',r['run'],'plan_counts',Counter(x['chosenFirst'] for x in rec if x['chosenFirst']),
          'switches_to_C',len(tr),'persistent_changed',diff,'updates',ds[:20],
          'EXPLAIN_trace_disagreements',sum(x['chosenFirst']!=x['explainFirst'] for x in rec if x['chosenFirst']))
    for x in tr[:2]:
        print('SWITCH',x['afterFacility'],*[x[k] for k in ('beforePoll','afterPoll','beforeReportFirstCost','beforeConfirmationFirstCost','afterReportFirstCost','afterConfirmationFirstCost','beforeRemainingConfirmations','afterRemainingConfirmations','beforeFacilityExpired','afterFacilityExpired','beforeRowsExamined','afterRowsExamined','beforeQueryServerMs','afterQueryServerMs')])
if __name__=='__main__':main()
