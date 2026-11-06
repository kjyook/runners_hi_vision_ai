import {AXES,variants as previousVariants} from '../../web-vision-classifiers-v13/web/decisions.mjs';
export {AXES};
export function variants(p,c){
 if(p.length!==66||p.some(x=>!Number.isFinite(x)))throw Error('Expected66 finite outputs');
 const old=previousVariants(p.slice(0,62),c.prior),gated={...old['v13-visibility-gate']};
 for(const[k,a]of ['phone_interaction','reading_or_writing'].entries()){
  const rule=c.gate[a];if(!['old','shared','regional'].includes(rule.candidate)||!['old','new','and','or'].includes(rule.mode))throw Error('Invalid gate policy');
  if(rule.candidate==='old'&&rule.mode!=='old')throw Error('Old candidate requires old mode');
  const t=rule.threshold;if(!(t>0&&t<1))throw Error('Invalid threshold');
  const fresh=p[(rule.candidate==='regional'?64:62)+k]>=Math.log(t/(1-t)),wasAccepted=old['v13-visibility-gate'][a]!=='unknown';
  const allowed=rule.mode==='old'?wasAccepted:rule.mode==='new'?fresh:rule.mode==='and'?wasAccepted&&fresh:wasAccepted||fresh;
  gated[a]=allowed?old['v12-replay'][a]:'unknown';
 }
 return {...old,'v14-visibility-gate':gated};
}
