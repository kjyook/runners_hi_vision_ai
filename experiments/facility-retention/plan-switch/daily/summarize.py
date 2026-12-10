"""Roll up the ten-day independent DB runs; leave original per-query/per-publish rows untouched."""
from pathlib import Path
from collections import defaultdict
import csv
import math
import statistics
import sys

def table(p):
    with p.open() as f:
        return list(csv.DictReader(f, delimiter="\t"))

def readrows(out, variant, pct, rep, kind):
    return table(out/f"plan-switch-daily-{variant}-{pct}-r{rep}-{kind}.tsv")

def p95(vals):
    return sorted(vals)[math.ceil(len(vals)*.95)-1]

def main():
    out=Path(sys.argv[1])
    report=[]
    facilities=[]
    for pct in (100,10):
        for rep in range(1,4):
            for variant in ("original","fixed"):
                days=readrows(out,variant,pct,rep,"rows")
                queries=readrows(out,variant,pct,rep,"queries")
                pubs=readrows(out,variant,pct,rep,"publish")
                assert len(days)==10 and len(pubs)==240
                assert len(queries)==sum(int(d["queryN"]) for d in days)
                assert all(d["identityAudit"]=="pass" and int(d["deadlocks"])==0 for d in days)
                waits=[float(d["drainMs"]) for d in days]
                before=[float(p["durationMs"]) for p in pubs if p["startedBeforeDrain"]=="true"]
                active=[float(p["durationMs"]) for p in pubs if p["overlappedWake"]=="true"]
                orders=[q["plan"] for q in queries]
                assert "unclassified" not in orders
                by_facility=defaultdict(list)
                for q in sorted(queries,key=lambda q:(q["facility"],int(q["day"]),int(q["wake"]),int(q["ordinal"]))):
                    by_facility[q["facility"]].append(q["plan"])
                switches=0
                for facility, seq in sorted(by_facility.items()):
                    count=sum(a!=b for a,b in zip(seq,seq[1:]))
                    facilities.append([pct,rep,variant,facility,len(seq),seq.count("report-first"),seq.count("confirmation-first"),count])
                    switches+=count
                report.append([pct,rep,variant,len(days),len(queries),sum(float(q["queryMs"]) for q in queries)/len(queries),
                    sum(int(q["rowsExamined"]) for q in queries)/len(queries),statistics.median(waits),max(waits),
                    statistics.median(int(d["wakes"]) for d in days),orders.count("report-first"),orders.count("confirmation-first"),
                    sum(a!=b for a,b in zip(orders,orders[1:])),sum(int(d["switchesWithinFacilityDay"]) for d in days),switches,
                    len(before),p95(before),max(before),len(active),p95(active) if active else "",max(active,default="")])
    with (out/"plan-switch-daily-summary.tsv").open("w") as f:
        w=csv.writer(f,delimiter="\t",lineterminator="\n")
        w.writerow("confirmationPercent round variant days queries queryMeanMs rowsExaminedPerQuery drainMedianMs drainMaxMs wakesMedian reportFirst confirmationFirst consecutiveSwitches withinFacilityDaySwitches withinFacilityAcrossDaysSwitches publishBeforeDrain publishP95Ms publishMaxMs publishOverlappingWake activePublishP95Ms activePublishMaxMs".split())
        w.writerows(report)
    with (out/"plan-switch-daily-facilities.tsv").open("w") as f:
        w=csv.writer(f,delimiter="\t",lineterminator="\n")
        w.writerow("confirmationPercent round variant facility queries reportFirst confirmationFirst switchesWithinFacilityAcrossDays".split())
        w.writerows(facilities)
    with (out/"plan-switch-daily-control-summary.tsv").open("w") as f:
        w=csv.writer(f,delimiter="\t",lineterminator="\n")
        w.writerow("confirmationPercent variant instrumentation round days queries queryMeanMs examinedPerQuery wakesSum drainMedianMs publishBeforeDrain publishP95Ms publishMaxMs publishOverlapWake activeP95Ms activeMaxMs".split())
        for pct in (100,10):
            for variant in ("original","fixed"):
                for mode,rep in [("control",1)]+[("trace",r) for r in range(1,4)]:
                    run=("control-" if mode=="control" else "")+variant
                    days=readrows(out,run,pct,rep,"rows")[:2]
                    q=[r for r in readrows(out,run,pct,rep,"queries") if int(r["day"])<=2]
                    pubs=[r for r in readrows(out,run,pct,rep,"publish") if int(r["day"])<=2]
                    before=[float(p["durationMs"]) for p in pubs if p["startedBeforeDrain"]=="true"]
                    active=[float(p["durationMs"]) for p in pubs if p["overlappedWake"]=="true"]
                    assert len(days)==2 and len(pubs)==48 and all(d["identityAudit"]=="pass" and int(d["verifiedEndBindings"])==24 and int(d["deadlocks"])==0 for d in days)
                    w.writerow([pct,variant,mode,rep,len(days),len(q),sum(float(x["queryMs"]) for x in q)/len(q),
                        sum(int(x["rowsExamined"]) for x in q)/len(q),sum(int(d["wakes"]) for d in days),
                        statistics.median(float(d["drainMs"]) for d in days),len(before),p95(before),max(before),
                        len(active),p95(active) if active else "",max(active,default="")])

if __name__=="__main__":
    main()
