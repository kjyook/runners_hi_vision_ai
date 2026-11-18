import { summarizeStudyInterval, mergeStudyIntervals, buildStudyRecentStateSnapshot } from "../dist/index.js";
import { header, sample, analysisPolicy, at } from "./study-interval-fixtures.mjs";
import { hash } from "./study-sync-fixtures.mjs";

/** Test-only permissive analysis; production policy and read algorithms remain server-owned. */
export function dailyObservationFixture(count=2160,individual=false) {
  const period={...header().period,end:at(Math.ceil(count/45)*900)},queryAt=at(count*20+1);
  const policy=analysisPolicy();for(const rule of Object.values(policy.attention.rules))Object.assign(rule,{minObservations:1,minSpanMs:0,prolongedSpanMs:0,minEpisodesForRepeat:individual?200001:2});
  const absent={person_visible:"no",phone_interaction:"no",head_down:"no",reading_or_writing:"no",desk_resting:"no"};
  const phone={...absent,person_visible:"yes",phone_interaction:"yes"};
  const batches=[];
  for(let offset=0;offset<count;offset+=45){const size=Math.min(45,count-offset),start=offset*20;
    batches.push(summarizeStudyInterval(header(start,start+size*20,size,{period,coverage:{expectedObservations:size,expectedFirstSlotOrdinal:offset,expectedCapturedObservations:size,coveredPresenceObservations:size}}),Array.from({length:size},(_,i)=>sample(start+i*20,offset+i,{factors:(offset+i)%2?phone:absent}))));
  }
  const merged=mergeStudyIntervals(batches,policy),receipt=b=>({schemaVersion:1,batchId:b.batchId,intervalId:b.intervalId,revision:b.revision,contentHash:hash(b),receivedAt:queryAt});
  const recent=buildStudyRecentStateSnapshot({snapshotId:"daily-recent",scope:{facilityId:"facility",studentId:"student",deviceId:"device"},policyHash:"a".repeat(64)},batches.slice(-2).map(batch=>({batch,contentHash:hash(batch)})),policy);
  const keys=["sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"];
  return {status:"available",schemaVersion:1,queryVersion:1,mode:"interval-v1",period,queryAt,directoryVersion:"directory-v1",scope:"student",student:{studentId:"student",displayName:"허용 학생",status:"active"},observation:{baseStatus:"received",buckets:Array.from({length:Math.ceil(count/45)},(_,i)=>({start:at(i*900),end:at((i+1)*900),status:"received",parts:[{source:receipt(batches[i]),window:batches[i].window,summary:batches[i].summary,sessionState:batches[i].sessionState,limitations:batches[i].limitations,latestObservedAt:at(Math.min(count,(i+1)*45)*20-20),candidates:[]}]})),analysis:Object.fromEntries(keys.map(k=>[k,merged[k]])),latestObservedAt:merged.latestObservedAt,latestReceivedAt:queryAt,recent:{status:"available",snapshot:recent,receipt:{schemaVersion:1,snapshotId:recent.snapshotId,contentHash:hash(recent),receivedAt:queryAt},sourceStale:false,ageMs:1000},focusValue:null}};
}

/** Existing 1min quality periods over at most the supported 48h operating span. */
export function dailyPeriodsFixture(periodCount=129) {
  const period={...header().period,end:at(periodCount*60)},queryAt=at(periodCount*60+1),policy=analysisPolicy();
  for(const rule of Object.values(policy.attention.rules))Object.assign(rule,{minObservations:1,minSpanMs:0,prolongedSpanMs:0});
  const factors={person_visible:"no",phone_interaction:"no",head_down:"no",reading_or_writing:"no",desk_resting:"no"},batches=[];
  for(let offset=0;offset<periodCount;offset+=15){const size=Math.min(15,periodCount-offset),start=offset*60;
    batches.push(summarizeStudyInterval(header(start,start+size*60,size,{period,policy:{...header().policy,cadenceMs:60000,qualityPeriodMinutes:1},coverage:{expectedObservations:size,expectedFirstSlotOrdinal:offset,expectedCapturedObservations:size,coveredPresenceObservations:size}}),Array.from({length:size},(_,i)=>sample(start+i*60,offset+i,{factors}))));
  }
  const merged=mergeStudyIntervals(batches,policy),receipt=b=>({schemaVersion:1,batchId:b.batchId,intervalId:b.intervalId,revision:b.revision,contentHash:hash(b),receivedAt:queryAt});
  const recent=buildStudyRecentStateSnapshot({snapshotId:"periods-recent",scope:{facilityId:"facility",studentId:"student",deviceId:"device"},policyHash:"a".repeat(64)},batches.slice(-2).map(batch=>({batch,contentHash:hash(batch)})),policy);
  const keys=["sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"];
  return {status:"available",schemaVersion:1,queryVersion:1,mode:"interval-v1",period,queryAt,directoryVersion:"directory-v1",scope:"student",student:{studentId:"student",displayName:"허용 학생",status:"active"},observation:{baseStatus:"received",buckets:batches.map(b=>({start:b.window.start,end:b.window.end,status:"received",parts:[{source:receipt(b),window:b.window,summary:b.summary,sessionState:b.sessionState,limitations:b.limitations,latestObservedAt:new Date(Date.parse(b.window.end)-60000).toISOString(),candidates:[]}]})),analysis:Object.fromEntries(keys.map(k=>[k,merged[k]])),latestObservedAt:merged.latestObservedAt,latestReceivedAt:queryAt,recent:{status:"available",snapshot:recent,receipt:{schemaVersion:1,snapshotId:recent.snapshotId,contentHash:hash(recent),receivedAt:queryAt},sourceStale:false,ageMs:1000},focusValue:null}};
}
