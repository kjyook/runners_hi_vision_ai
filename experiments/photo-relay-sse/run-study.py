from pathlib import Path
import sys, json, random, os, subprocess, datetime, shutil
root=next(p for p in Path(__file__).resolve().parents if (p/'backend/gradlew').is_file())
phase=sys.argv[1]
reference='0c345395624ebc2c0bf06a5f69934a223a51d117'
if (root/'.git').exists():
    actual=subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()
    if actual!=reference:
        raise SystemExit(f'Use the experiment checkout at {reference} as described in protocol.md')
out=root/'experiment-runs'/phase
out.mkdir(parents=True,exist_ok=False)
env=dict(os.environ)
modes=['baseline','oneSecond','sse']
rng=random.Random(20261210)
env.update(JAVA_HOME=os.environ.get('RHV_STUDY_JAVA_HOME','/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home'),
 DOCKER_HOST=os.environ.get('DOCKER_HOST','unix://'+str(Path.home()/'.docker/run/docker.sock')),TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE='/var/run/docker.sock',
 RHV_CHROME_NODE=os.environ.get('RHV_CHROME_NODE',shutil.which('node')),
 RHV_CHROME_PATH=os.environ.get('RHV_CHROME_PATH','/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'),
 RHV_PLAYWRIGHT_MODULE=os.environ.get('RHV_PLAYWRIGHT_MODULE',str(root/'node_modules/playwright/index.mjs')))
command=['./backend/gradlew','-p','backend','--offline','--daemon','--max-workers=1','test','--rerun']
plan=[]
if phase.startswith('browser'):
    env.update(RHV_PHOTO_DOM_TIMING=str(int(phase.endswith('-dom'))),RHV_PHOTO_FALLBACK_BROWSER=str(int(phase=='browser-fallback')),RHV_PHOTO_PREFLIGHT=str(int('preflight' in phase)),RHV_PHOTO_BROWSER_STUDY='1',RHV_LOCAL_PHOTO_RELAY_BROWSER_OUTPUT=str(out),RHV_PHOTO_LARGE=str(int('large' in phase)))
    command+=['--tests','*LocalPhotoRelayHttpTest.onlyTheRequestingAdminAndOriginalConnectedDeviceCanRelayASelectedImage']
elif phase=='regression':
    for name in ['LocalPhotoRelayHttpTest','LocalPhotoRelayTest','LocalPhotoRelayEventsTest']:command+=['--tests','*.'+name]
else:
    for mode in modes:
      for n in [64,256]:
        if phase.startswith('priority'):plan.append(dict(n=n,mode=mode,k=10,repeats=10))
        if phase.startswith('active'):
            for k,repeat in [(1,30),(32,5)]:plan.append(dict(n=n,mode=mode,k=k,repeats=repeat))
        if phase.startswith('slow') and mode=='sse':plan.append(dict(n=n,mode=mode,k=10,repeats=10,slow=True))
      if phase.startswith('calibration'):plan.append(dict(n=1,mode=mode,k=1,repeats=30))
    rng.shuffle(plan)
    if phase.startswith('idle'):
        for r in range(1,4):
            cells=[dict(n=n,mode=m,round=r) for n in [1,64,256] for m in modes]
            rng.shuffle(cells)
            if not phase.startswith('idle-r') or phase.split('-')[1]==f'r{r}':plan+=cells
    if phase.startswith('retest'):
        plan=[dict(n=n,mode='sse',k=10,slow=slow) for n in [64,256] for slow in [True,False]]
        rng.shuffle(plan)
    if phase=='notification-counts':
        plan=[dict(n=n,mode='sse',k=10,repeats=10) for n in [64,256]]
    if phase=='fallback':
        for rnd in range(1,4):
            pair=['current','extended'];rng.shuffle(pair)
            plan += [dict(n=256,round=rnd,variant=v) for v in pair]
    if phase.startswith('check'):
        plan=[dict(n=1,mode='sse',k=1,repeats=1)]
    kind=phase.split('-')[0]
    if kind in ('check','slow','notification'):kind='active'
    if not plan and kind!='recovery':raise SystemExit('unknown phase')
    env.update(RHV_PHOTO_FLEET='1',RHV_PHOTO_EXTRA_LABEL='notification-counts' if phase=='notification-counts' else '',RHV_PHOTO_REFERENCE_SMALL=str(int(phase=='calibration-small')),RHV_PHOTO_PREFLIGHT=str(int('preflight' in phase)),RHV_PHOTO_COUNT=str(max([p['n'] for p in plan] or [1])),RHV_PHOTO_PHASE=kind,
      RHV_PHOTO_OUT=str(out),RHV_PHOTO_PLAN=json.dumps(plan))
    command+=['--tests','*.PhotoRelayStudyMysqlTest']
def time():return datetime.datetime.now().astimezone().isoformat()
meta=dict(phase=phase,commit=reference,seed=20261210,started=time(),plan=plan)
(out/'run.json').write_text(json.dumps(meta,indent=2))
with (out/'gradle.log').open('w') as log:rc=subprocess.call(command,cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
meta.update(stopped=time(),exit=rc)
(out/'run.json').write_text(json.dumps(meta,indent=2))
print(phase,rc,flush=True);sys.exit(rc)
