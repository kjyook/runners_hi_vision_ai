export const AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting'];
function predict(p,g=null,t=null,hierarchy=false){
 if(p.length!==5||p.some(x=>!Number.isFinite(x)))throw Error('Five finite logits required');
 const r=Object.fromEntries(AXES.map((a,i)=>[a,p[i]>=0?'yes':'no']));
 if(g){
  if(g.length!==5||g.some(x=>!Number.isFinite(x)))throw Error('Five finite visibility logits required');
  const visible=g.map((x,i)=>x>=Math.log(t[AXES[i]]/(1-t[AXES[i]])));
  AXES.forEach((a,i)=>{if(!visible[i]||(hierarchy&&!visible[0]))r[a]='unknown';});
 }
 return r;
}
export function readingPrediction(original,value,low,high){
 if(![original,value,low,high].every(Number.isFinite)||!(low>=0&&low<high&&high<=1))throw Error('Invalid reading correction');
 if(high<1&&value>=Math.log(high/(1-high)))return true;
 if(low>0&&value<=Math.log(low/(1-low)))return false;
 return original>=0;
}
export function variants(p,config){
 if(p.length!==46||p.some(x=>!Number.isFinite(x)))throw Error('Expected46 finite logits');
 const original=p.slice(0,5),v9=p.slice(15,20),next=[...original];
 AXES.forEach((a,j)=>{if(Object.hasOwn(config.behaviorAlpha,a)){const alpha=config.behaviorAlpha[a];next[j]=Math.fround(Math.fround((1-alpha)*original[j])+Math.fround(alpha*v9[j]));}});
 next[3]=readingPrediction(original[3],p[40],config.reader.low,config.reader.high)?1:-1;
 return {'v7-full':predict(original),'v8-roi':predict(p.slice(30,35)),
  'v8-roi-gate':predict(p.slice(30,35),p.slice(35,40),config.v8GateThresholds,true),
  'v9-full':predict(v9),'v9-full-gate':predict(v9,p.slice(20,25),config.v9GateThresholds),
  'v10-dual':predict(next),'v10-dual-gate':predict(next,p.slice(41,46),config.gateThresholds)};
}
