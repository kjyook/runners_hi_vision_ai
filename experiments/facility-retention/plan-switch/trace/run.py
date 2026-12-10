"""Build and run an isolated copy of the existing 4,200-report experiment (Java 21 / Docker)."""
import argparse
import io
import os
from pathlib import Path
import shutil
import subprocess
import tarfile

HERE = Path(__file__).resolve().parent
BASE = '9aa0f3f5a4a3736e883f5a6d20a95db306803b2c'
REVISION = '07310d73e9f602bbbc17b36e41ae52e658dec2d0'
BENCH = Path('experiments/facility-retention')
PKG = Path('src/main/java/com/runnershigh/service/retention')

def git(root, *args):
    return subprocess.check_output(['git', '-C', str(root), *args])

def prepare(root, work):
    root = root.resolve()
    project = work / 'project'
    project.mkdir(parents=True, exist_ok=True)
    commit = git(root,'rev-parse',BASE).decode().strip()
    with tarfile.open(fileobj=io.BytesIO(git(root,'archive',commit,'backend'))) as archive:
        archive.extractall(project,filter='data')
    backend = project / 'backend'
    cleanup = Path('backend') / PKG / 'StudyRetentionCleanup.java'
    (project / cleanup).write_bytes(git(root,'show',REVISION+':'+str(cleanup)))
    java = work / 'harness'
    java.mkdir(exist_ok=True)
    for name in ('RetentionRevision.java','RetentionProfile.java','FacilityRetentionBenchmark.java'):
        (java / name).write_bytes(git(root,'show',commit+':'+str(BENCH/name)))
    harness = java / 'FacilityRetentionBenchmark.java'
    s = harness.read_text()
    replacements = {
        'var publications = seed(j, tx, scale);': 'PlanSwitchTrace.configure(ds);\n        var publications = seed(j, tx, scale);\n        PlanSwitchTrace.seedEnded();',
        'new RetentionProfile(ds, scale, scenario.variant(), repetition)': 'new PlanSwitchTrace(ds)',
        'new JdbcTemplate(profile.worker)': 'profile.jdbc',
    }
    for old,new in replacements.items():
        if s.count(old) != 1: raise RuntimeError('benchmark hook changed: '+old)
        s = s.replace(old,new)
    harness.write_text(s)
    shutil.copyfile(HERE/'PlanSwitchTrace.java',java/'PlanSwitchTrace.java')
    shutil.copyfile(HERE/'TraceSeries.java',java/'TraceSeries.java')
    (work/'source.txt').write_text(f'base={commit}\noriginal={REVISION}\n')
    subprocess.run([str(backend/'gradlew'),'-p',str(backend),'--offline','-I',str(HERE/'trace.gradle'),
                    '-PtraceSrc='+str(java),'-PtraceWork='+str(work),'prepareTraceClasspath'],check=True)
    print('prepared:',work,flush=True)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('command',choices=['prepare','run'])
    p.add_argument('--work',required=True,type=Path)
    p.add_argument('--repo',type=Path,default=Path.cwd())
    p.add_argument('cases',nargs='*',help='MODE:WAIT_SECONDS:ROUND, e.g. full:0:1')
    a=p.parse_intermixed_args(); work=a.work.resolve()
    if a.command=='prepare':
        prepare(a.repo,work); return
    if not a.cases: p.error('at least one case required')
    java=Path(os.environ['JAVA_HOME'])/'bin/java' if 'JAVA_HOME' in os.environ else 'java'
    cmd=[str(java),'-Xmx768m','-cp',(work/'classpath').read_text(),'-Dbench.timeoutMinutes=5',
         '-Dbench.profileDir='+str(work/'raw'),'com.runnershigh.service.retention.TraceSeries',*a.cases]
    subprocess.run(cmd,check=True,cwd=work)
if __name__=='__main__': main()
