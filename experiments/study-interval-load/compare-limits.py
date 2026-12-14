"""Run the bounded mixed HTTP fixture on disposable MySQL/RabbitMQ containers."""
import json
import math
import os
from pathlib import Path
import random
import statistics
import shutil
import subprocess
import tempfile
import time
import hashlib
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "experiments/study-interval-load/limit-comparison.json"
NAME = "com.runnershigh.service.observations.EndReportHttpMysqlTest"
TEST = "measuresAClassEndingWhileBothQueuesAreActive"
SEED = 20261210
rng = random.Random(SEED)
plan = [(n, slots, 4, 5) for n in (64, 128, 256) for slots in (80, 160)]
evidence = {"seed": SEED, "method": "one fresh test JVM and two fresh containers per trial",
            "base": "f97a64395e9635ff7ca03c9f89d08460669a74d2",
            "varianceRule": "max inclusive IQR of 128-student report p95s exceeds absolute difference between medians",
            "runs": []}
temp = Path(tempfile.mkdtemp(prefix="interval-trials-"))

fixture = Path(tempfile.mkdtemp(prefix="interval-synthetic-data-"))

def save():
    dest = OUT.with_suffix(".json.tmp")
    dest.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n")
    dest.replace(OUT)

def run(phase, batch, condition):
    n, slots, workers, db = condition
    key = f"{phase}-{batch}-{n}-{slots}-{workers}-{db}"
    print("Starting", key, flush=True)
    row = {"phase": phase, "round": batch, "students": n, "limit": slots, "workers": workers, "pool": db}
    outfile = temp / (key + ".json")
    env = dict(os.environ, RHV_END_REPORT_BURST="1", RHV_END_REPORT_BURST_STUDENTS=str(n),
               RHV_STUDY_INTERVAL_MQ_MAX_IN_FLIGHT=str(slots), RHV_STUDY_INTERVAL_MQ_ADMISSION_WORKERS=str(workers),
               RHV_STUDY_MAX_CONCURRENT_END_REQUESTS="128", RHV_MESSAGING_PUBLISH_CONCURRENCY="8",
               RHV_LIMIT_COMPARISON="gate" if phase == "gate" else "measure",
               RHV_LIMIT_OUTPUT=str(outfile), RHV_LIMIT_FIXTURE_DIR=str(fixture), RHV_LIMIT_DB_POOL=str(db), RHV_END_REPORT_BURST_PHOTOS="0",
               RHV_END_REPORT_CHROME="0")
    start_ns = time.time_ns()
    with (temp / (key + ".log")).open("w") as log:
        result = subprocess.run([str(ROOT/"backend/gradlew"), "-p", str(ROOT/"backend"), "--offline", "--daemon",
                                 "--max-workers=2", "test", "--rerun", "--tests", NAME + "." + TEST],
                                env=env, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
    row["gradleExit"] = result.returncode
    if outfile.exists():
        row["measurement"] = json.loads(outfile.read_text())
    xml = ROOT / ("backend/build/test-results/test/TEST-" + NAME + ".xml")
    if xml.is_file() and xml.stat().st_mtime_ns >= start_ns:
        tree = ET.parse(xml)
        lines = (tree.findtext("system-out") or "").splitlines()
        for prefix, field in [("BURST_503_GATE ", "parity"), ("END_BURST_RESULT ", "burst"), ("END_BURST_INTEGRITY ", "integrity")]:
            for line in lines:
                if line.startswith(prefix):
                    row[field] = json.loads(line[len(prefix):])
        failure = tree.find(".//failure")
        if failure is not None:
            row["failure"] = failure.get("message", "")[:1200]
    row["durationSeconds"] = round((time.time_ns() - start_ns) / 1e9, 2)
    row["passed"] = result.returncode == 0 and "parity" in row and "integrity" in row
    evidence["runs"].append(row)
    save()
    if not row["passed"]:
        raise SystemExit("Stopped on failed trial: " + key)
    if phase == "gate":
        if not row["parity"]["submit"]:
            raise SystemExit("No positive submission 503 in parity check")
    else:
        m = row["measurement"]
        assert (m["students"], m["limit"], m["server"]["workers"], m["server"]["dbPool"]) == condition
        assert len(m["liveAcceptedMs"]) == 4
    print("Passed", key, flush=True)

def series(phase, batch, conditions):
    shuffled = list(conditions)
    rng.shuffle(shuffled)
    for condition in shuffled:
        run(phase, batch, condition)

def p95(values):
    return sorted(values)[math.ceil(0.95*len(values))-1]

def reports(slots):
    return [p95(r["measurement"]["reportMs"]) for r in evidence["runs"]
            if r["phase"] == "main" and r["students"] == 128 and r["limit"] == slots]

def variable():
    a,b=reports(80),reports(160)
    def iqr(values):
        q=statistics.quantiles(values, n=4, method="inclusive")
        return q[2]-q[0]
    return max(iqr(a), iqr(b)) > abs(statistics.median(a)-statistics.median(b))

if __name__ == "__main__":
    if OUT.exists():
        raise SystemExit("Result file exists. Preserve it before starting a new series.")
    evidence["testSourceSha256"] = {
        str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in sorted((ROOT/"backend/src").rglob("*.java"))
        if p.name in {"StudyAdmissionMetrics.java","StudyIntervalBodyFilter.java","StudyBodyFilter.java",
                      "CurrentAccountFilter.java","SessionStoreFailureFilter.java","StudyIntervalController.java","StudyIntervalErrors.java",
                      "StudyIntervalQueue.java","StudyEndQueue.java","StudyController.java","StudyErrors.java",
                      "EndReportHttpMysqlTest.java","IntervalLimitFixture.java","IntervalLimitProbe.java"}
    }
    try:
        run("gate", 0, (256,80,4,5))
        series("warmup", 0, plan)
        for batch in range(1,6):
            series("main", batch, plan)
        if variable():
            for batch in range(6,11):
                series("main", batch, plan)
        if statistics.median(reports(160)) > 0.8*statistics.median(reports(80)):
            for batch in range(1,6):
                series("workers", batch, [(128,80,4,5),(128,80,8,5),(128,80,8,10)])
        evidence["finished"] = True
        save()
    finally:
        shutil.rmtree(fixture)
