"""Export the per-poll measurements from completed runs; omit pilots unless requested."""
import argparse
import csv
from collections import defaultdict
from contextlib import ExitStack
import gzip
from hashlib import sha256
import io
import json
from pathlib import Path
import re

def jsons(path):
    with gzip.open(path,'rt') as f:
        yield from map(json.loads,f)

def tsv(path):
    with path.open() as f: return list(csv.DictReader(f,delimiter='\t'))

def find(obj,key):
    if isinstance(obj,dict):
        if key in obj: yield obj[key]
        for v in obj.values(): yield from find(v,key)
    elif isinstance(obj,list):
        for v in obj: yield from find(v,key)

def alias(name):
    if 'rhv_report_confirmation' in name or name=='c': return 'confirmation'
    if 'rhv_report_student_data' in name: return 'report'
    raise ValueError(name)

def fingerprint(obj):
    return sha256(json.dumps(obj,sort_keys=True,separators=(',',':')).encode()).hexdigest()

def trace_info(row):
    trace=row['trace']
    refined=next(find(trace,'refine_plan'))
    selected=alias(refined[0]['table'])
    info=dict(chosenFirst=selected)
    for first in next(find(trace,'considered_execution_plans')):
        table=alias(first['table'])
        info[table+'OuterEstimate']=first.get('rows_for_plan')
        if first.get('rest_of_plan'):
            leaf,=first['rest_of_plan']
            info[table+'FirstCost']=leaf.get('cost_for_plan')
            chosen=[p for p in leaf.get('best_access_path',{}).get('considered_access_paths',[]) if p.get('chosen')]
            if chosen:
                path=chosen[-1]
                info[table+'FirstInnerRows']=path.get('rows',path.get('rows_to_scan',path.get('resulting_rows')))
            info[table+'CostType']='two-table'
        else:
            info[table+'FirstCost']=first.get('cost_for_plan')
            info[table+'CostType']='prefix-pruned' if first.get('pruned_by_cost') else 'prefix-only'
    return info

def explain_info(row):
    t=list(find(row['explain']['query_block'],'table'))
    return dict(explainFirst=alias(t[0]['table_name']),outerEstimatedRows=t[0].get('rows_examined_per_scan'),
                innerEstimatedRows=t[1].get('rows_examined_per_scan'),explainCost=row['explain']['query_block']['cost_info']['query_cost'])

def stats_info(state):
    out={}
    for name,key in [('rhv_report_confirmation','c'),('rhv_report_student_data','s')]:
        table=next((t for t in state['tableStats'] if t['table_name']==name),{})
        primary={t['stat_name']:t.get('stat_value') for t in state['indexStats']
                 if t['table_name']==name and t['index_name']=='PRIMARY'}
        out.update({key+'Rows':table.get('n_rows'),key+'LastUpdate':table.get('last_update'),
                    key+'PrimaryDistinct1':primary.get('n_diff_pfx01'),key+'PrimaryDistinct2':primary.get('n_diff_pfx02')})
    out['statsFingerprint']=fingerprint([state['tableStats'],state['indexStats']])
    return out

def parse_logs(logs):
    res={}
    order=0
    for file in logs:
        current=None
        for line in file.read_text().splitlines():
            if line.startswith('START '):
                _,current,started=line.split()
                order+=1
            if line.startswith('BENCH ') and current:
                if current in res: raise ValueError('duplicate case '+current)
                res[current]=dict(re.findall(r'(\w+)=([^ ]+)',line))
                res[current].update(startedUtc=started,seriesOrder=order)
    return res

class Export:
    def __init__(self, folder, stack):
        folder.mkdir(parents=True,exist_ok=True)
        self.folder=folder
        self.stack=stack
        self.sinks={}
    def stream(self,name):
        path=self.folder/('plan-switch-'+name)
        if path.suffix=='.gz':
            gz=self.stack.enter_context(gzip.GzipFile(filename=str(path),mode='wb',mtime=0))
            return self.stack.enter_context(io.TextIOWrapper(gz,encoding='utf-8',newline=''))
        return self.stack.enter_context(path.open('w',newline=''))
    def row(self,name,data):
        if name not in self.sinks:
            writer=csv.DictWriter(self.stream(name),fieldnames=list(data),delimiter='\t',lineterminator='\n')
            writer.writeheader(); self.sinks[name]=writer
        self.sinks[name].writerow(data)
    def json(self,name,run,data):
        if name not in self.sinks: self.sinks[name]=self.stream(name)
        self.sinks[name].write(json.dumps({'run':run,**data},ensure_ascii=False,separators=(',',':'))+'\n')

def summarize(directory,all_bench,out):
    run=directory.name
    mode,delay,round_id=run.split('-')
    sample={'run':run,'mode':mode,'delaySeconds':delay,'round':round_id.removeprefix('r')}
    if not (directory/'integrity.txt').is_file(): raise ValueError(f'incomplete run {run}')
    queries={int(r['poll']):r for r in tsv(directory/'queries.tsv')}
    chunks=tsv(directory/'chunks.tsv')
    bench=all_bench[run]
    if not all(bench[k]==v for k,v in [('deadlocks','0'),('retries','0'),('rows','12600'),('published','24'),('preserved','32'),('expired','4200')]):
        raise ValueError(f'integrity failure {run}')
    stats={}; pre=None; initial=None; after=None; previous_state=None
    for row in jsons(directory/'stats.jsonl.gz'):
        out.json('stats.jsonl.gz',run,row)
        if previous_state is not None:
            for table in ('rhv_report_confirmation','rhv_report_student_data'):
                def stats_for(s):
                    tbl=next((t for t in s['tableStats'] if t['table_name']==table),{})
                    idx=[t for t in s['indexStats'] if t['table_name']==table]
                    return tbl,idx
                old_tab,old_idx=stats_for(previous_state);new_tab,new_idx=stats_for(row)
                if (old_tab,old_idx)!=(new_tab,new_idx):
                    before_idx={t['index_name']+'/'+t['stat_name']:t for t in old_idx}
                    after_idx={t['index_name']+'/'+t['stat_name']:t for t in new_idx}
                    changed=[k for k in sorted(set(before_idx)|set(after_idx)) if before_idx.get(k)!=after_idx.get(k)]
                    out.row('stats-updates.tsv',dict(**sample,table=table,beforePhase=previous_state['phase'],afterPhase=row['phase'],
                        beforePoll=previous_state['poll'],afterPoll=row['poll'],beforeUtc=previous_state['utc'],afterUtc=row['utc'],
                        beforeMsAfterSeed=round(previous_state['msAfterSeed'],3),afterMsAfterSeed=round(row['msAfterSeed'],3),
                        beforeLastUpdate=old_tab.get('last_update'),afterLastUpdate=new_tab.get('last_update'),
                        beforeNRows=old_tab.get('n_rows'),afterNRows=new_tab.get('n_rows'),changedIndexStats=len(changed),
                        primaryDistinctAfter=next((v.get('stat_value') for k,v in after_idx.items() if k=='PRIMARY/n_diff_pfx01'),None)))
        previous_state=row
        if row['phase']=='beforeSelect': stats[int(row['poll'])]=row
        if row['phase']=='prestart': pre=row
        if row['phase']=='seed': initial=row
        if row['phase']=='postdrain': after=row
    if not pre or not after: raise ValueError(f'missing start/end stats {run}')
    traces={}; plans={}
    for row in jsons(directory/'traces.jsonl.gz'):
        out.json('trace-optimizer.jsonl.gz',run,row)
        traces[int(row['poll'])]=trace_info(row)
    for row in jsons(directory/'plans.jsonl.gz'):
        out.json('trace-explain.jsonl.gz',run,row)
        plans[int(row['poll'])]=explain_info(row)
    assert set(traces)==set(stats)==set(plans)
    if mode=='full': assert set(traces)==set(queries)
    for row in [dict(json.loads((directory/'settings.json').read_text()),integrity=(directory/'integrity.txt').read_text().strip())]:
        out.json('trace-settings.jsonl.gz',run,row)
    prev_global=None;prev_fac={}; switches=0;first_slow=None;first_cf=None;counter=0
    for chunk in chunks:
        n=int(chunk['poll'])
        if int(chunk['changed']): counter+=1
        q=queries.get(n,{})
        if q and int(q['examined'])>=100000 and first_slow is None: first_slow=(n,counter,chunk['facility'])
        inf=traces.get(n,{})
        row=dict(**sample,poll=n,productiveOrdinal=counter if int(chunk['changed']) else '',
                 facility=chunk['facility'],changed=chunk['changed'],workerMs=chunk['workerMs'],phases=chunk['phases'],
                 queryMsAfterSeed=q.get('msAfterSeed'),javaMs=q.get('javaMs'),queryServerMs=q.get('serverMs'),
                 rowsExamined=q.get('examined'),rowsSent=q.get('sent'),workerEventId=q.get('event'))
        fields=['chosenFirst','reportFirstCost','reportCostType','confirmationFirstCost','confirmationCostType',
                'explainFirst','outerEstimatedRows','innerEstimatedRows','explainCost','reportOuterEstimate','confirmationOuterEstimate',
                'reportFirstInnerRows','confirmationFirstInnerRows']
        for key in fields: row[key]=inf.get(key,plans.get(n,{}).get(key))
        state=stats.get(n,{})
        row.update(remainingConfirmations=state.get('remainingConfirmations'),
                   facilityExpired=next((k['expired'] for k in state.get('reportsByFacility',[]) if k['facility_id']==chunk['facility']),None),
                   statsUtc=state.get('utc'))
        values=stats_info(state) if state else {}
        for k in ('cRows','cLastUpdate','cPrimaryDistinct1','cPrimaryDistinct2','sRows','sLastUpdate','sPrimaryDistinct1','statsFingerprint'):
            row[k]=values.get(k)
        out.row('chunks.tsv.gz',row)
        if not inf: continue
        if first_cf is None and row['chosenFirst']=='confirmation': first_cf=(n,counter,chunk['facility'])
        for scope,previous in [('consecutive',prev_global),('same-facility',prev_fac.get(chunk['facility']))]:
            if previous and previous['chosenFirst']!=row['chosenFirst']:
                if scope=='same-facility':switches+=1
                event=dict(**sample,comparison=scope)
                for version,measurement in [('before',previous),('after',row)]:
                    for k in ['poll','productiveOrdinal','facility','chosenFirst','reportFirstCost','reportCostType','confirmationFirstCost','confirmationCostType',
                              'reportOuterEstimate','confirmationOuterEstimate','reportFirstInnerRows','confirmationFirstInnerRows','innerEstimatedRows','rowsExamined','queryServerMs','remainingConfirmations','facilityExpired','statsFingerprint','cLastUpdate','sLastUpdate','statsUtc']:
                        event[version+k[0].upper()+k[1:]]=measurement[k]
                out.row('trace-transitions.tsv',event)
        prev_global=row;prev_fac[chunk['facility']]=row
    def fmt(x):return '' if x is None else '/'.join(map(str,x))
    start=stats_info(pre);end=stats_info(after)
    out.row('wait.tsv',dict(**sample,seriesOrder=bench['seriesOrder'],startedUtc=bench['startedUtc'],seedSnapshotUtc=(initial or {}).get('utc'),prestartUtc=pre['utc'],prestartMsAfterSeed=round(pre['msAfterSeed'],3),
            firstSelectMsAfterSeed=round(float(next(iter(queries.values()))['msAfterSeed']),3),preConfirmRows=start['cRows'],preConfirmUpdate=start['cLastUpdate'],
            preConfirmPrimaryDistinct1=start['cPrimaryDistinct1'],preConfirmPrimaryDistinct2=start['cPrimaryDistinct2'],preReportRows=start['sRows'],preReportUpdate=start['sLastUpdate'],
            postConfirmRows=end['cRows'],postConfirmUpdate=end['cLastUpdate'],postReportRows=end['sRows'],postReportUpdate=end['sLastUpdate'],
            drainMs=bench['drainMs'],calls=len(queries),productiveChunks=bench['chunks'],queryMs=sum(float(x['serverMs']) for x in queries.values()),
            queryMaxMs=max(float(x['serverMs']) for x in queries.values()),rowsExamined=sum(int(x['examined']) for x in queries.values()),
            first100kPollProductiveFacility=fmt(first_slow),firstConfirmationPlanPollProductiveFacility=fmt(first_cf),
            tracedCalls=len(traces),observedSameFacilitySwitches=switches if traces else '',publishP95Ms=bench['publishP95Ms'],concurrentPublications=bench['concurrentPublications'],
            lockWaitMs=bench['lockWaitMs'],lockWaits=bench['lockWaits'],
            changed=bench['rows'],preserved=bench['preserved'],published=bench['published'],retries=bench['retries'],deadlocks=bench['deadlocks']))
def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--raw',type=Path,required=True); parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('logs',nargs='+',type=Path)
    args=parser.parse_args();bench=parse_logs(args.logs)
    with ExitStack() as stack:
        out=Export(args.out,stack)
        for d in sorted(args.raw.iterdir()):
            if d.is_dir() and not d.name.startswith('pilot-'): summarize(d,bench,out)
if __name__=='__main__': main()
