import {AXES,variants as previousVariants} from '../../web-vision-classifiers-v14/web/decisions.mjs';
export {AXES};
const f=Math.fround;
export function variants(p,c){
 if(p.length!==68||p.some(x=>!Number.isFinite(x)))throw Error('Expected68 finite outputs');
 const old=previousVariants(p.slice(0,66),c.prior),answer={...old['v14-visibility-gate']};
 const {mode,threshold:t}=c.phone;
 if(!['old','new','and'].includes(mode)||!(t>0&&t<1))throw Error('Invalid phone policy');
 const fresh=p[66]>=Math.log(t/(1-t)),was=answer.phone_interaction!=='unknown';
 const accepted=mode==='old'?was:mode==='new'?fresh:was&&fresh;
 answer.phone_interaction=accepted?old['v12-replay'].phone_interaction:'unknown';
 if(!Number.isFinite(c.reading.alpha)||c.reading.alpha<0||!Number.isFinite(c.readingBaseAlpha))throw Error('Invalid reading policy');
 const before=f(Math.max(p[3],p[40])+f(f(c.readingBaseAlpha)*p[46]));
 if(answer.reading_or_writing!=='unknown')answer.reading_or_writing=f(before+f(f(c.reading.alpha)*p[67]))>=0?'yes':'no';
 return {...old,'v15-spatial-repair':answer};
}
