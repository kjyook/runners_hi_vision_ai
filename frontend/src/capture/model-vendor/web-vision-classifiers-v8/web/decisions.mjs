export const AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting'];
export function predict(logits,gate=null,thresholds=null){
 if(logits.length!==5||logits.some(x=>!Number.isFinite(x)))throw Error('Expected five finite behavior logits');
 const result=Object.fromEntries(AXES.map((a,i)=>[a,logits[i]>=0?'yes':'no']));
 if(gate){
  if(gate.length!==5||gate.some(x=>!Number.isFinite(x)))throw Error('Expected five finite visibility logits');
  const visible=gate.map((x,i)=>1/(1+Math.exp(-x))>=thresholds[AXES[i]]);
  AXES.forEach((a,i)=>{if(!visible[0]||!visible[i])result[a]='unknown';});
 }
 return result;
}
export function cropRgba(rgba,width,height){
 if(rgba.length!==width*height*4||width<2||height<1)throw Error('Invalid image raster');
 const left=Math.floor(width*.15),right=Math.floor(width*.85),cw=right-left;
 const out=new Uint8ClampedArray(cw*height*4);
 for(let y=0;y<height;y++)out.set(rgba.subarray((y*width+left)*4,(y*width+right)*4),y*cw*4);
 return {rgba:out,width:cw,height};
}
