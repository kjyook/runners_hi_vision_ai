import {AXES,variants as previousVariants} from '../../web-vision-classifiers-v12/web/decisions.mjs';
export {AXES};
export function variants(p,c){
 if(p.length!==62||p.some(x=>!Number.isFinite(x)))throw Error('Expected62 finite outputs');
 const old=previousVariants(p.slice(0,56),c.prior),gated={...old['v12-replay-gate']};
 for(const[k,a]of ['head_down','phone_interaction','desk_resting'].entries()){
  const rule=c.gate[a];if(!['old','shared','regional'].includes(rule.candidate)||!['old','new','and','or'].includes(rule.mode))throw Error('Invalid gate policy');
  if(rule.candidate==='old'&&rule.mode!=='old')throw Error('Old candidate requires old mode');
  const t=rule.threshold;if(!(t>0&&t<1))throw Error('Invalid threshold');
  const fresh=p[(rule.candidate==='regional'?59:56)+k]>=Math.log(t/(1-t)),wasAccepted=old['v12-replay-gate'][a]!=='unknown';
  const allowed=rule.mode==='old'?wasAccepted:rule.mode==='new'?fresh:rule.mode==='and'?wasAccepted&&fresh:wasAccepted||fresh;
  gated[a]=allowed?old['v12-replay'][a]:'unknown';
 }
 return {'v7-full':old['v7-full'],'v11-spatial-gate':old['v11-spatial-gate'],'v12-replay':old['v12-replay'],'v12-replay-gate':old['v12-replay-gate'],'v13-visibility-gate':gated};
}
