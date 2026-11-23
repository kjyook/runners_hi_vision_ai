export const AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting'];
const f=Math.fround;
function accept(value,t){if(!Number.isFinite(value)||!(t>0&&t<1))throw Error('Invalid visibility inputs');return value>=Math.log(t/(1-t));}
function predict(p,g=null){return Object.fromEntries(AXES.map((a,j)=>[a,g&&!g[j]?'unknown':p[j]>=0?'yes':'no']));}
export function variants(p,c){
 if(p.length!==53||p.some(x=>!Number.isFinite(x)))throw Error('Expected53 finite logits');
 const old=p.slice(0,5);
 AXES.forEach((a,j)=>{if(Object.hasOwn(c.v10.behaviorAlpha,a)){const q=c.v10.behaviorAlpha[a];old[j]=f(f((1-q)*p[j])+f(q*p[15+j]));}});
 if(c.v10.reader.low!==0||c.v10.reader.high!==.5)throw Error('Unexpected v10 reading policy');
 old[3]=Math.max(p[3],p[40]);const next=[...old];
 for(const[j,k]of [[3,46],[4,47]])next[j]=f(old[j]+f(c.behavior[AXES[j]].alpha*p[k]));
 const oldAccepted=AXES.map((a,j)=>accept(p[41+j],c.v10.gateThresholds[a]));
 const accepted=AXES.map((a,j)=>{const rule=c.gate[a];if(!['old','new','and'].includes(rule.mode))throw Error('Unknown gate policy');
  const n=accept(p[48+j],rule.threshold);return rule.mode==='old'?oldAccepted[j]:rule.mode==='new'?n:oldAccepted[j]&&n;});
 return {'v7-full':predict(p.slice(0,5)),'v9-full-gate':predict(p.slice(15,20),AXES.map((a,j)=>accept(p[20+j],c.v9GateThresholds[a]))),
  'v10-dual':predict(old),'v10-dual-gate':predict(old,oldAccepted),'v11-spatial':predict(next),'v11-spatial-gate':predict(next,accepted)};
}
