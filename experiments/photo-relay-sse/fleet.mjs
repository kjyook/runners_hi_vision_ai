// Fixed endpoint and identities supplied by the disposable Spring/MySQL JUnit fixture.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile,writeFile,appendFile,rename,access} from 'node:fs/promises';
import {resolve} from 'node:path';
import {setTimeout as sleep} from 'node:timers/promises';
const [portText,dir,countText]=process.argv.slice(2);
const port=Number(portText), population=Number(countText);
assert(Number.isInteger(port)&&port>0&&port<=65535);
assert([1,64,256].includes(population));
const origin='http://127.0.0.1:'+port, api='/api/local-photos';
const seed=20261210;
function random(initial){let s=initial>>>0;return ()=>{s=(Math.imul(s,1664525)+1013904223)>>>0;return s/4294967296;};}
const sequence=random(seed);
function shuffle(xs,rng=sequence){for(let i=xs.length-1;i>0;i--){const j=Math.floor(rng()*(i+1));[xs[i],xs[j]]=[xs[j],xs[i]];}return xs;}
const sha=x=>createHash('sha256').update(x).digest('hex');
const now=()=>performance.timeOrigin+performance.now();
const stats={poll:0,events:0,all:0,admin:0,upload:0,openErrors:0};
const statusCounts={};
let controlIndex=0;
async function control(op,fields={}){
  const id=controlIndex++, tmp=resolve(dir,'control.tmp'), ack=resolve(dir,'ack-'+id+'.json');
  await writeFile(tmp,JSON.stringify({op,...fields}));await rename(tmp,resolve(dir,'control-'+id+'.json'));
  for(let i=0;i<6000;i++){try{await access(ack);return JSON.parse(await readFile(ack,'utf8'));}catch(e){if(e.code!=='ENOENT')throw e;}await sleep(30);}
  throw new Error('fixture control timed out: '+op);
}
class Client{
  constructor(name){this.name=name;this.cookies=new Map();}
  async fetch(path,init={}){
    const h=new Headers(init.headers);h.set('Sec-Fetch-Site','same-origin');
    h.set('Cookie',[...this.cookies].map(([k,v])=>k+'='+v).join('; '));
    const response=await fetch(origin+path,{...init,headers:h,redirect:'manual'});
    for(const c of response.headers.getSetCookie()){
      const pair=c.split(';')[0], i=pair.indexOf('=');this.cookies.set(pair.slice(0,i),pair.slice(i+1));
    }
    return response;
  }
  async csrf(){const r=await this.fetch('/api/auth/csrf');assert.equal(r.status,200);return (await r.json()).token;}
  async login(){
    const r=await this.fetch('/api/auth/login',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded','X-CSRF-TOKEN':await this.csrf()},
      body:new URLSearchParams({username:this.name+'.login',password:'synthetic-photo-bench'})});
    assert.equal(r.status,204,'login '+this.name);await r.arrayBuffer();this.token=await this.csrf();
  }
  async post(path,body){
    return this.fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-TOKEN':this.token},body:JSON.stringify(body)});
  }
}
let activeBatch=null, recording=false, asyncError, recoveryCycle;
function inc(key){if(recording){stats[key]++;if(key!=='all')stats.all++;}}
function status(code){if(recording)statusCounts[code]=(statusCounts[code]??0)+1;}
class Tablet extends Client {
  constructor(i,base){
    super('p'+i);this.rng=random(seed+137*i);this.busy=false;this.active=false;this.generation=0;
    const label=Buffer.from('educational-fixture-'+i);
    this.bytes=Buffer.concat([base.subarray(0,2),Buffer.from([255,254,0,label.length+2]),label,base.subarray(2)]);
    if(population===1&&process.env.RHV_PHOTO_PHASE==='calibration')this.bytes=base;
    this.hash=sha(this.bytes);
  }
  async prepare(){
    await this.login();const owner={facilityId:'facility',studentId:this.name};
    const reg=await this.post('/api/student-devices/register',{...owner,requestId:'register-'+this.name});
    assert([200,201].includes(reg.status),'register '+reg.status);this.device=(await reg.json()).deviceId;
    const conn=await this.post('/api/student-devices/'+this.device+'/connect',{...owner,requestId:'connect-'+this.name,expectedRegistrationRevision:1});
    assert.equal(conn.status,200);await conn.arrayBuffer();this.owner={...owner,deviceId:this.device};
  }
  start(mode){
    assert(!this.active);this.active=true;this.mode=mode;this.generation++;this.opened=0;this.polled=0;this.pending=false;
    this.timer=setTimeout(()=>this.wake(),this.rng()*7000);
    if(mode==='sse')this.streamJob=this.events(this.generation).catch(e=>{asyncError=e;});
  }
  async stop(){this.active=false;this.generation++;clearTimeout(this.timer);this.aborter?.abort();await this.streamJob;
    while(this.busy)await sleep(5);
  }
  async events(generation){
    while(this.active&&this.generation===generation){
      while(this.active&&(this.networkBackAt>now()||this.endingCleanly))await sleep(20);
      if(!this.active||generation!==this.generation)return;
      let gap=1000;
      this.aborter=new AbortController();
      try{
        inc('events');
        const attempted=now();if(recoveryCycle)recoveryCycle.attempts.push(attempted);
        const res=await this.fetch(api+'/device/events?'+new URLSearchParams(this.owner),{signal:this.aborter.signal});
        if(!res.ok){if(recoveryCycle)recoveryCycle.status.push(res.status);status(res.status);if(recording)stats.openErrors++;gap=7000+this.rng()*2000;await res.arrayBuffer();}
        else{
          this.opened++;this.lastOpen=now();if(recoveryCycle&&!recoveryCycle.open)recoveryCycle.open=this.lastOpen;const decoder=new TextDecoder();let buf='';
          for await(const part of res.body){buf+=decoder.decode(part,{stream:true}).replaceAll('\r','');
            let i;while((i=buf.indexOf('\n\n'))>=0){const msg=buf.slice(0,i);buf=buf.slice(i+2);if(msg.includes('event:photo-request')&&msg.includes('data:ready'))this.wake();}
          }
        }
      }catch(e){if(!this.active||this.generation!==generation)return;if(e.name!=='AbortError'&&recording)stats.openErrors++;gap=e.name==='AbortError'&&recoveryCycle?.op==='clean'?0:7000+this.rng()*2000;}
      const next=Date.now()+gap;
      while(this.active&&this.generation===generation&&Date.now()<next)await sleep(Math.min(200,next-Date.now()));
    }
  }
  wake(){
    if(!this.active)return;
    clearTimeout(this.timer);
    if(this.busy){this.pending=true;return;}
    this.busy=true;
    this.pass().catch(e=>{
      if(recoveryCycle && e instanceof TypeError && e.message==='fetch failed'){recoveryCycle.ioFailures++;return false;}
      asyncError=e;return false;
    }).then(sent=>{
      this.busy=false;if(!this.active)return;
      const ms=this.pending?0:sent?150:this.mode==='oneSecond'?1000:7000+this.rng()*2000;this.pending=false;
      this.timer=setTimeout(()=>this.wake(),ms);
    });
  }
  async pass(){
    if(this.networkBackAt>now())return false;
    const pollTime=now();inc('poll');this.polled++;
    const r=await this.post(api+'/device/poll',this.owner);
    const entry=activeBatch?.byName.get(this.name);
    if(entry)entry.pollTimes.push(pollTime);
    if(r.status===204){await r.arrayBuffer();return false;}
    if(r.status!==200){status(r.status);await r.arrayBuffer();return false;}
    const offer=await r.json();assert.equal(offer.studentId,this.name);assert.equal(offer.deviceId,this.device);
    assert.equal(offer.captureId,'c-'+this.name);assert(entry,'unexpected synthetic photo offer');
    entry.found=now();entry.uploads=(entry.uploads??0)+1;
    inc('all');const token=await this.csrf();
    inc('upload');const bytes=this.bytes;
    async function* shaped(){
      for(let i=0;i<10;i++){await sleep(50);yield bytes.subarray(Math.floor(bytes.length*i/10),Math.floor(bytes.length*(i+1)/10));}
    }
    const body=activeBatch?.slow?{body:shaped(),duplex:'half'}:{body:bytes};
    const uploaded=await this.fetch(api+'/device/'+offer.requestId+'/image',{method:'POST',headers:{'Content-Type':'image/jpeg','X-CSRF-TOKEN':token,'Content-Length':String(bytes.length)},...body});
    entry.ack=now();entry.uploadStatus=uploaded.status;await uploaded.arrayBuffer();
    if(uploaded.status!==204)status(uploaded.status);
    return uploaded.status===204;
  }
}
const rows=[];
async function write(row){await appendFile(resolve(dir,'measurements.ndjson'),JSON.stringify(row)+'\n');rows.push(row);}
async function until(condition,timeout=65000){
  const until=Date.now()+timeout;
  while(!condition()){if(asyncError)throw asyncError;if(Date.now()>until)throw new Error('timed out: '+String(condition));await sleep(25);}
}
async function windowStart(){
 const server=await control('start');
 const start=now();for(const k of Object.keys(stats))stats[k]=0;
 for(const k of Object.keys(statusCounts))delete statusCounts[k];recording=true;return {server,start};
}
async function windowEnd(start){
 recording=false;const elapsedMs=now()-start.start;
 return {startedAtEpochMs:start.start,elapsedMs,http:{...stats},errorStatus:{...statusCounts},streamsAtStart:start.server.streams,server:await control('stop')};
}
const admins=[new Client('admin1'),new Client('admin2')];
const smallCalibration=process.env.RHV_PHOTO_REFERENCE_SMALL==='1';
const base=await readFile(smallCalibration?resolve(dir,'../browser-small/reference.jpg'):resolve(dir,'base.jpg'));
const tablets=Array.from({length:population},(_,i)=>new Tablet(i,base));
await Promise.all(admins.map(a=>a.login()));
for(let i=0;i<tablets.length;i+=3)await Promise.all(tablets.slice(i,i+3).map(t=>t.prepare()));
await control('seed',{owners:tablets.map(t=>({student:t.name,device:t.device}))});
let current=[];
async function switchGroup(n,mode){
 if(current.length===n&&current.every(t=>t.mode===mode))return;
 await Promise.all(current.map(t=>t.stop()));
 if(current.length)await control('groupClosed');
 current=tablets.slice(0,n);
 // Spread cold starts over one stream lifetime to avoid a synchronized reconnect cohort.
 const startTime=now(), spread=n>1?45000:0;
 for(let i=0;i<n;i++){const at=startTime+spread*i/n;await sleep(Math.max(0,at-now()));current[i].start(mode);}
 await until(()=>current.every(t=>t.polled>0&&(mode!=='sse'||t.opened>0)),85000);
}
async function photoRound(n,mode,k,repeat,phase,slow=false){
 const group=shuffle([...current]).slice(0,k);
 const items=group.map((t,index)=>({t,index,admin:admins[index%2],pollTimes:[]}));
 const byName=new Map(items.map(e=>[e.t.name,e]));activeBatch={byName,slow};
 const start=await windowStart();const launch=now();
 await Promise.all(items.map(async e=>{
   e.clicked=now();inc('admin');
   const r=await e.admin.post(api+'/requests',{kind:'alert',facilityId:'facility',studentId:e.t.name,alertId:'a-'+e.t.name,evidenceId:'c-'+e.t.name});
   e.createStatus=r.status;
   if(r.status!==201){assert(![401,403].includes(r.status),'unexpected authorization status '+r.status);status(r.status);await r.arrayBuffer();return;}
   e.id=(await r.json()).requestId;e.accepted=now();inc('admin');
   const v=await e.admin.fetch(api+'/requests/'+e.id+'/view',{headers:{'Sec-Fetch-Site':'same-origin'}});
   e.viewStatus=v.status;const bytes=Buffer.from(await v.arrayBuffer());e.received=now();
   if(v.status===200){assert.equal(sha(bytes),e.t.hash,'wrong recipient or JPEG');e.exact=true;}
   else status(v.status);
 }));
 await until(()=>items.every(e=>!e.exact||e.ack),5000);
 if(asyncError)throw asyncError;
 for(const e of items)if(e.exact)assert.equal(e.uploads,1,'duplicate upload');
 activeBatch=null;
 const obs=await windowEnd(start),events=obs.server.offerEvents;delete obs.server.offerEvents;
 const offered=events.filter(v=>v.kind==='offered').map(v=>v.id);
 const timing=items.map(e=>{
   const misses=events.filter(v=>v.kind==='full'&&v.id===e.id);
   const waits=misses.flatMap(m=>{
    const release=events.find(v=>v.kind==='released'&&v.ms>=m.ms);
    const retry=release&&e.pollTimes.find(v=>v>=release.ms);
    return retry===undefined?[]:[retry-release.ms];
   });
   return {ordinal:e.index,student:e.t.name,...(phase==='recovery'?{createdAt:e.clicked,acceptedAt:e.accepted}:{}),jpegBytes:e.t.bytes.length,offerRank:offered.indexOf(e.id)+1,created:e.createStatus,view:e.viewStatus,
    totalMs:e.received&&e.received-e.clicked,discoveryMs:e.found&&e.found-e.clicked,requestPostMs:e.accepted&&e.accepted-e.clicked,
    acceptToDiscoveryMs:e.found&&e.accepted&&e.found-e.accepted,discoveryToUploadAckMs:e.ack&&e.found&&e.ack-e.found,
    discoveryToReadMs:e.received&&e.found&&e.received-e.found,uploadStatus:e.uploadStatus,uploads:e.uploads??0,
    exact:e.exact??false,slotDenials:misses.length,releaseToNextPollMs:waits};
 });
 await write({phase,n,mode,k,repeat,slow,baseBytes:base.length,launch,groupMs:Math.max(0,...items.map(e=>e.received??launch))-launch,timing,...obs});
}
try{
 const phase=process.env.RHV_PHOTO_PHASE;
 const modes=['baseline','oneSecond','sse'];
 if(phase==='priority'||phase==='active'||phase==='calibration'||phase==='retest'){
   const plan=JSON.parse(process.env.RHV_PHOTO_PLAN);
   for(const {n,mode,k,repeats,slow=false} of plan){
     await switchGroup(n,mode);await sleep(500);
     const offsets=random(seed);
     for(let r=0;r<repeats;r++){
       if(n===1&&k===1)await sleep(Math.floor(offsets()*9001));
       await photoRound(n,mode,k,r+1,smallCalibration?'calibration-small':process.env.RHV_PHOTO_EXTRA_LABEL||phase,slow);
     }
   }
 }else if(phase==='recovery'){
   await switchGroup(1,'sse');
   const kinds=process.env.RHV_PHOTO_PREFLIGHT==='1'?['restart','offline']:shuffle([...Array(10).fill('clean'),...Array(10).fill('offline'),...Array(5).fill('restart')]);
   for(let i=0;i<kinds.length;i++){
     const op=kinds[i], wait=Math.floor(5000+sequence()*30001);
     await sleep(Math.max(0,tablets[0].lastOpen+wait-now()));
     const cycle={op,repeat:i+1,wait,attempts:[],status:[],ioFailures:0};
     recoveryCycle=cycle;cycle.trigger=now();
     if(op==='clean'){
       tablets[0].endingCleanly=true;
       tablets[0].aborter?.abort();
     }
     if(op==='offline')tablets[0].networkBackAt=cycle.trigger+5000;
     cycle.operation=await control(op==='offline'?'clean':op);
     tablets[0].endingCleanly=false;
     cycle.photoStarted=now();
     await photoRound(1,'sse',1,i+1,phase);
     await until(()=>Boolean(cycle.open),65000);
     cycle.photoDone=rows.at(-1).timing[0].totalMs;
     const photo=rows.at(-1).timing[0];
     cycle.photoStarted=photo.createdAt;cycle.photoAccepted=photo.acceptedAt;
     cycle.pendingAtReconnect=cycle.photoAccepted!=null && cycle.photoAccepted<cycle.open;
     cycle.delivered=rows.at(-1).timing[0].exact;
     await appendFile(resolve(dir,'recovery.ndjson'),JSON.stringify(cycle)+'\n');recoveryCycle=null;
   }
 }else if(phase==='idle'){
   const plan=JSON.parse(process.env.RHV_PHOTO_PLAN);
   for(const {n,mode,round} of plan){
     await switchGroup(n,mode);await sleep(60000);
     const start=await windowStart();await sleep(300000);if(asyncError)throw asyncError;
     await write({phase,n,mode,round,...await windowEnd(start)});
   }
 }else throw new Error('unknown fixture phase');
}finally{await Promise.all(current.map(t=>t.stop()));}
