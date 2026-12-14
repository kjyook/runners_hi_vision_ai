export const AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting'];
export function predict(logits,gate=null,thresholds=null){
 if(logits.length!==5||logits.some(v=>!Number.isFinite(v)))throw Error('Five finite logits required');
 const out=Object.fromEntries(AXES.map((a,i)=>[a,logits[i]>=0?'yes':'no']));
 if(gate){
  if(gate.length!==5||gate.some(v=>!Number.isFinite(v)))throw Error('Five finite visibility logits required');
  AXES.forEach((a,i)=>{if(gate[i]<Math.log(thresholds[a]/(1-thresholds[a])))out[a]='unknown';});
 }
 return out;
}
export function variants(f,r,t,t8){
 const old=predict(r.slice(5,10),r.slice(10,15),t8);
 if(old.person_visible==='unknown')AXES.forEach(a=>old[a]='unknown');
 return {'v7-full':predict(f.slice(0,5)),'v8-roi-gate':old,'v8-roi':predict(r.slice(5,10)),
  'v8-full':predict(f.slice(5,10)),'v9-full':predict(f.slice(15,20)),
  'v9-full-gate':predict(f.slice(15,20),f.slice(20,25),t)};
}
