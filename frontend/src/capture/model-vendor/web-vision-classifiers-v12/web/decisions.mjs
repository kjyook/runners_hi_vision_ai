import {AXES,variants as previousVariants} from '../../web-vision-classifiers-v11/web/decisions.mjs';
export {AXES};
const f=Math.fround;
function accept(x,t){if(!Number.isFinite(x)||!(t>0&&t<1))throw Error('Invalid gate input');return x>=Math.log(t/(1-t));}
export function variants(p,c){
 if(p.length!==56||p.some(x=>!Number.isFinite(x)))throw Error('Expected56 finite outputs');
 const old=previousVariants(p.slice(0,53),c.prior),z={...old['v11-spatial']};
 const q=c.prior.v10.behaviorAlpha.desk_resting,oldDesk=f(f((1-q)*p[4])+f(q*p[19]));
 const priorDesk=f(oldDesk+f(c.prior.behavior.desk_resting.alpha*p[47]));
 z.desk_resting=f(priorDesk+f(c.desk.alpha*p[53]))>=0?'yes':'no';const gated={...old['v11-spatial-gate']};
 for(const[a,k]of [['phone_interaction',54],['desk_resting',55]]){
  const rule=c.gate[a];if(!['old','new','and'].includes(rule.mode))throw Error('Invalid gate policy');
  const fresh=accept(p[k],rule.threshold),wasAccepted=old['v11-spatial-gate'][a]!=='unknown';
  const allowed=rule.mode==='old'?wasAccepted:rule.mode==='new'?fresh:wasAccepted&&fresh;gated[a]=allowed?z[a]:'unknown';
 }
 return {'v7-full':old['v7-full'],'v10-dual-gate':old['v10-dual-gate'],'v11-spatial':old['v11-spatial'],'v11-spatial-gate':old['v11-spatial-gate'],'v12-replay':z,'v12-replay-gate':gated};
}
