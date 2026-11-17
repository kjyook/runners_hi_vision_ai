import {createHash} from "node:crypto";
import {buildStudyRecentStateSnapshot,canonicalStudyInterval} from "../dist/index.js";
import {interval,analysisPolicy,at} from "./study-interval-fixtures.mjs";
export const hash=value=>createHash("sha256").update(canonicalStudyInterval(value)).digest("hex");
export function fixture(){
 const first=interval(0),batch=interval(900),policy={...analysisPolicy(),qualityApproved:false};
 const scope={facilityId:batch.scope.facilityId,studentId:batch.scope.studentId,deviceId:batch.scope.deviceId};
 const preparePolicy={scope,period:batch.period,aggregationVersion:batch.policy.aggregationVersion,qualityPeriodMinutes:batch.policy.qualityPeriodMinutes,recentAnalysisPolicy:policy,modelRegistryVersion:"fixture-unverified-registry",model:batch.policy.model,modelCompatibility:"unverified"};
 const policyHash=hash(preparePolicy),sources=[first,batch].map(batch=>({batch,contentHash:hash(batch)}));
 const recent=buildStudyRecentStateSnapshot({snapshotId:"snapshot-a",scope,policyHash},sources,policy);
 const receipt=b=>({schemaVersion:1,batchId:b.batchId,intervalId:b.intervalId,revision:b.revision,contentHash:hash(b),receivedAt:at(1810)});
 const snapshotReceipt={schemaVersion:1,snapshotId:recent.snapshotId,contentHash:hash(recent),receivedAt:at(1810)};
 return {first,batch,policy,scope,preparePolicy,policyHash,sources,recent,envelope:{schemaVersion:1,batch,recentState:recent},
  request:{schemaVersion:1,...scope,model:batch.policy.model},prepare:{status:"ready",policy:preparePolicy,policyHash,sources:[first,batch].map(batch=>({batch,receipt:receipt(batch)}))},
  batchResult:{status:"accepted",receipt:receipt(batch)},snapshotReceipt};
}
