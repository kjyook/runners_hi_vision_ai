import {createHash} from "node:crypto";
import {readFile,writeFile,mkdir} from "node:fs/promises";
import {resolve,dirname} from "node:path";
import {fileURLToPath,pathToFileURL} from "node:url";
import {setImmediate as yieldTurn} from "node:timers/promises";
import os from "node:os";
import process from "node:process";
import {Buffer} from "node:buffer";
import {summarizeStudyInterval,buildStudyRecentStateSnapshot,canonicalStudyInterval,decodeStudyFactorState} from "../../packages/contracts/dist/index.js";

const root=resolve(dirname(fileURLToPath(import.meta.url)),"../.."),scenarioPath=resolve(root,"backend/test/support/device-first-load/replay-scenario.json");
export const scenario=JSON.parse(await readFile(scenarioPath,"utf8"));
const iso=ms=>new Date(ms).toISOString(),hash=v=>createHash("sha256").update(canonicalStudyInterval(v)).digest("hex");
const policy={quality:{minPresenceObservations:1,minReceivedCoverage:0.5,minPresenceCoverage:0.5,minDistinctPeriods:1},qualityApproved:false,attention:null,absence:null};
export function semanticVector(){const value={seconds:scenario.vectorSeconds,codes:scenario.vectorSeconds.map(factorCode)};return {...value,sha256:hash(value)};}
export function factorCode(seconds){return scenario.factorCodes[Math.floor(seconds/scenario.labelBlockSeconds)%scenario.factorCodes.length];}
export function boundaries(start,end,periodStart){const out=[];for(let left=start;left<end;){const right=Math.min(end,periodStart+(Math.floor((left-periodStart)/900000)+1)*900000);out.push([left,right]);left=right;}return out;}
export function studentReplay(index,cadenceSeconds,{hours=scenario.hours,anchor=Date.parse(scenario.serializerAnchor)}={}){
 if(!Number.isSafeInteger(index)||index<0||![20,60].includes(cadenceSeconds)||!Number.isFinite(hours)||hours<=0||hours>8)throw Error("invalid_replay");
 const scope={facilityId:"load-facility",studentId:`student-${index}`,deviceId:`device-${index}`,sessionId:`session-${index}`,captureStreamId:`stream-${index}`,planId:`plan-${index}`,policyReceiptId:`policy-${index}`};
 const period={facilityId:scope.facilityId,serviceDate:scenario.serviceDate,start:scenario.periodStart,end:scenario.periodEnd,timezone:scenario.timezone,dayPolicyVersion:"load-day-v1"};
 const end=anchor+hours*3600000,step=cadenceSeconds*1000;if(anchor<Date.parse(period.start)||end>Date.parse(period.end))throw Error("outside_operating_day");
 return {scope,period,anchor,end,step,count:Math.ceil((end-anchor)/step),windows:boundaries(anchor,end,Date.parse(period.start))};
}
export function rawBodies(r,ordinal){const capturedAt=iso(r.anchor+ordinal*r.step),id=`capture-${r.scope.studentId}-${ordinal}`;
 return [
  {schemaVersion:1,captureId:id,captureSequence:ordinal,facilityId:r.scope.facilityId,studentId:r.scope.studentId,deviceId:r.scope.deviceId,sessionId:r.scope.sessionId,capturedAt,captureStreamId:r.scope.captureStreamId,capturePurpose:"study_analysis",samplingPolicyVersion:"load-sampling-v1",analysisScheduleVersion:"load-analysis-v1",analysisSlotId:`${r.scope.planId}_${ordinal}`,analysisEligibility:"eligible",clockSyncId:`clock-${r.scope.studentId}`,clockUncertaintyMs:10000,targetScope:"assigned_study_place",imageRef:null},
  {scope:{facilityId:r.scope.facilityId,studentId:r.scope.studentId,deviceId:r.scope.deviceId},submission:{schemaVersion:1,observationId:`observation-${r.scope.studentId}-${ordinal}`,captureId:id,analysisRevision:1,analyzedAt:iso(Date.parse(capturedAt)+10025),inferenceStatus:"success",factors:decodeStudyFactorState(factorCode(ordinal*r.step/1000)),failureReason:null,model:scenario.model,focus:null}}
 ];
}
export function compactBatch(r,index){const [left,right]=r.windows[index],first=Math.ceil((left-r.anchor)/r.step),after=Math.ceil((right-r.anchor)/r.step),samples=[];
 for(let i=first;i<after;i++)samples.push({at:iso(r.anchor+i*r.step),slotOrdinal:i,status:"eligible",factors:decodeStudyFactorState(factorCode(i*r.step/1000)),captured:true,received:true,targetEligible:true,compatible:true,authorizedPhoneStudy:false,contiguousToPrevious:i>0,historyOriginKnown:i===0,exclusionReasons:[]});
 return summarizeStudyInterval({schemaVersion:1,mode:"interval-v1",batchId:`batch-${r.scope.studentId}-${index}`,intervalId:`interval-${r.scope.studentId}-${index}`,revision:1,previousRevisionHash:null,scope:r.scope,period:r.period,window:{start:iso(left),end:iso(right)},policy:{aggregationVersion:"load-aggregate-v1",samplingPolicyVersion:"load-sampling-v1",analysisScheduleVersion:"load-analysis-v1",cadenceMs:r.step,qualityPeriodMinutes:scenario.qualityPeriodMinutes,model:scenario.model},clock:{clockSyncId:`clock-${r.scope.studentId}`,clockUncertaintyMs:10000},coverage:{expectedFirstSlotOrdinal:first,expectedObservations:after-first,expectedCapturedObservations:after-first,coveredPresenceObservations:samples.filter(s=>s.factors.person_visible!=="unknown").length},sessionState:"observed",candidates:[],limitations:[]},samples);
}
function accumulator(){return {bodies:0,utf8Bytes:0,sha256:createHash("sha256")};}
function serialize(stats,body){const text=JSON.stringify(body),bytes=Buffer.byteLength(text);stats.bodies++;stats.utf8Bytes+=bytes;stats.sha256.update(String(bytes)+":").update(text);return text;}
export async function measure({students=10000,hours=8,cadences=[20,60],anchor=Date.parse(scenario.serializerAnchor),signal,onProgress=()=>{},yieldEvery=100}={}){
 if(!Number.isSafeInteger(students)||students<1||students>10000||cadences.some(v=>![20,60].includes(v)))throw Error("invalid_scale");
 const started=process.hrtime.bigint(),startUsage=process.cpuUsage(),results=[];let complete=true,sampledMaxRssAtStudentCompletion=process.memoryUsage().rss;
 for(const cadence of cadences){const began=process.hrtime.bigint(),captures=accumulator(),analyses=accumulator(),syncs=accumulator(),base=accumulator(),recent=accumulator();let observations=0,finishedStudents=0;
  for(let student=0;student<students;student++){
   if(signal?.aborted){complete=false;break;}
   const r=studentReplay(student,cadence,{hours,anchor}),recentSources=[];const policyHash=hash({scope:r.scope,policy});
   for(let ordinal=0;ordinal<r.count;ordinal++){const [capture,analysis]=rawBodies(r,ordinal);serialize(captures,capture);serialize(analyses,analysis);observations++;}
   for(let index=0;index<r.windows.length;index++){const batch=compactBatch(r,index),contentHash=hash(batch);serialize(base,batch);recentSources.push({batch,contentHash});if(recentSources.length>2)recentSources.shift();
    const snapshot=buildStudyRecentStateSnapshot({snapshotId:`recent-${student}-${index}`,scope:{facilityId:r.scope.facilityId,studentId:r.scope.studentId,deviceId:r.scope.deviceId},policyHash},recentSources,policy);serialize(recent,snapshot);serialize(syncs,{schemaVersion:1,batch,recentState:snapshot});}
   finishedStudents++;sampledMaxRssAtStudentCompletion=Math.max(sampledMaxRssAtStudentCompletion,process.memoryUsage().rss);
   if(finishedStudents%yieldEvery===0){await onProgress({cadence,finishedStudents,observations,elapsedMs:Number(process.hrtime.bigint()-began)/1e6,rss:process.memoryUsage().rss});await yieldTurn();}
  }
  const finish=a=>({...a,sha256:a.sha256.digest("hex")});
  results.push({cadenceSeconds:cadence,requestedStudents:students,completedStudents:finishedStudents,observations,captures:finish(captures),analyses:finish(analyses),baseBatches:finish(base),recentSnapshots:finish(recent),syncEnvelopes:finish(syncs),elapsedMs:Number(process.hrtime.bigint()-began)/1e6});if(!complete)break;
 }
 return {schemaVersion:1,status:complete?"complete":"partial",scope:"actual full serialization only; no HTTP/DB/OS photos/inference/production SLA measurement",scenarioHash:hash(scenario),semanticVector:semanticVector(),requested:{students,hours,cadences,anchor:iso(anchor)},processedObservations:results.reduce((n,r)=>n+r.observations,0),rawBodies:results.reduce((n,r)=>n+r.captures.bodies+r.analyses.bodies,0),compactIntervals:results.reduce((n,r)=>n+r.baseBatches.bodies,0),results,elapsedMs:Number(process.hrtime.bigint()-started)/1e6,cpuUsageMicros:process.cpuUsage(startUsage),sampledMaxRssAtStudentCompletion,environment:{node:process.version,platform:process.platform,arch:process.arch,cpus:os.cpus().length,totalMemory:os.totalmem(),freeMemoryAtEnd:os.freemem(),loadAverage:os.loadavg(),pid:process.pid}};
}
if(process.argv[1]&&pathToFileURL(resolve(process.argv[1])).href===import.meta.url){
 const args=process.argv.slice(2),get=(key,fallback)=>{const at=args.indexOf(key);return at<0?fallback:args[at+1];};
 if(!args.includes("--run"))throw Error("explicit --run required; this executes a serializer benchmark, not DB load");
 const output=resolve(get("--output",resolve(root,".local/device-first-load/serializer")));await mkdir(output,{recursive:true});
 const controller=new globalThis.AbortController();process.once("SIGINT",()=>controller.abort());process.once("SIGTERM",()=>controller.abort());
 const result=await measure({students:Number(get("--students","10000")),hours:Number(get("--hours","8")),cadences:get("--cadences","20,60").split(",").map(Number),signal:controller.signal,onProgress:p=>process.stdout.write(JSON.stringify(p)+"\n")});
 result.finishedAt=new Date().toISOString();result.sourceSha=process.env.RHV_LOAD_SOURCE_SHA??"unrecorded";await writeFile(resolve(output,"serializer-summary.json"),JSON.stringify(result,null,2)+"\n");process.stdout.write(JSON.stringify({status:result.status,processedObservations:result.processedObservations,rawBodies:result.rawBodies,compactIntervals:result.compactIntervals,output,elapsedMs:result.elapsedMs})+"\n");if(result.status!=="complete")process.exitCode=2;
}
