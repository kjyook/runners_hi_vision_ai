/** Header inspection limits decoded allocation before createImageBitmap. It is not image validation or a decoder. */
export function behaviorImageDimensions(bytes:Uint8Array,mime:string,maxPixels:number):{width:number;height:number} {
  const invalid=():never=>{throw Error("unsupported_input");};
  const view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
  const size=(width:number,height:number)=>{if(!Number.isSafeInteger(width)||!Number.isSafeInteger(height)||width<2||height<1)invalid();
    if(!Number.isSafeInteger(width*height)||width*height>maxPixels)throw Error("resource_limit");return{width,height};};
  if(!Number.isSafeInteger(maxPixels)||maxPixels<1)invalid();
  if(mime==="image/png"){
    if(bytes.length<33||![137,80,78,71,13,10,26,10].every((v,i)=>bytes[i]===v)||view.getUint32(8)!==13
      ||String.fromCharCode(...bytes.subarray(12,16))!=="IHDR")invalid();
    return size(view.getUint32(16),view.getUint32(20));
  }
  if(mime==="image/jpeg"){
    if(bytes.length<4||bytes[0]!==255||bytes[1]!==216)invalid();let at=2;
    while(at<bytes.length){if(bytes[at++]!==255)invalid();while(bytes[at]===255)at++;const marker=bytes[at++]??invalid();
      if(marker===0||marker===216||marker===217||marker===218)invalid();
      if(marker===1||marker>=208&&marker<=215)continue;
      if(at+2>bytes.length)invalid();const length=view.getUint16(at);if(length<2||at+length>bytes.length)invalid();
      if([192,193,194,195,197,198,199,201,202,203,205,206,207].includes(marker)){
        if(length<8)invalid();return size(view.getUint16(at+5),view.getUint16(at+3));
      }at+=length;
    }return invalid();
  }
  if(mime==="image/webp"){
    const text=(start:number)=>String.fromCharCode(...bytes.subarray(start,start+4));
    if(bytes.length<20||text(0)!=="RIFF"||text(8)!=="WEBP"||view.getUint32(4,true)+8!==bytes.length)invalid();
    let at=12,canvas:{width:number;height:number}|null=null,frame:{width:number;height:number}|null=null;
    while(at+8<=bytes.length){const kind=text(at),length=view.getUint32(at+4,true),start=at+8,end=start+length;if(end>bytes.length)invalid();
      if(kind==="ANIM"||kind==="ANMF")invalid();
      if(kind==="VP8X"){if(length!==10||canvas)invalid();if((bytes[start]!&2)!==0)invalid();
        const little24=(p:number)=>bytes[p]!+256*bytes[p+1]!+65536*bytes[p+2]!;
        canvas=size(1+little24(start+4),1+little24(start+7));
      }else if(kind==="VP8 "){
        if(length<10||frame||(bytes[start]!&1)!==0||bytes[start+3]!==157||bytes[start+4]!==1||bytes[start+5]!==42)invalid();
        frame=size(view.getUint16(start+6,true)&16383,view.getUint16(start+8,true)&16383);
      }else if(kind==="VP8L"){
        if(length<5||frame||bytes[start]!==47)invalid();const bits=view.getUint32(start+1,true);if(bits>>>29!==0)invalid();frame=size((bits&16383)+1,((bits>>>14)&16383)+1);
      }
      at=end+(length&1);
    }
    if(at!==bytes.length||!frame||canvas&&(canvas.width!==frame.width||canvas.height!==frame.height))return invalid();return frame;
  }
  return invalid();
}
