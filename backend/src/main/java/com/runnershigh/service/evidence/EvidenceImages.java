package com.runnershigh.service.evidence;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Container envelopes only: not a pixel decoder, PNG CRC/JPEG scan/WebP compressed-payload validator. */
final class EvidenceImages {
    private EvidenceImages() {}
    static boolean matches(byte[] bytes,String mime) {
        if(bytes==null)return false;
        int n=bytes.length;
        if("image/jpeg".equals(mime))return n>=4&&(bytes[0]&255)==255&&(bytes[1]&255)==216
                &&(bytes[2]&255)==255&&(bytes[n-2]&255)==255&&(bytes[n-1]&255)==217;
        if("image/png".equals(mime))return n>=45&&Arrays.equals(Arrays.copyOf(bytes,8),new byte[]{(byte)137,80,78,71,13,10,26,10})
                &&big(bytes,8)==13&&text(bytes,12,4).equals("IHDR")&&big(bytes,16)>0&&big(bytes,20)>0
                &&Arrays.equals(Arrays.copyOfRange(bytes,n-12,n),new byte[]{0,0,0,0,73,69,78,68,(byte)174,66,96,(byte)130});
        if("image/webp".equals(mime)&&n>=26&&text(bytes,0,4).equals("RIFF")&&text(bytes,8,4).equals("WEBP")
                &&little(bytes,4)+8==n) {
            long size=little(bytes,16);String kind=text(bytes,12,4);
            return size+(size%2)+20<=n&&((kind.equals("VP8 ")&&size>=10)||(kind.equals("VP8L")&&size>=5)||(kind.equals("VP8X")&&size==10));
        }
        return false;
    }
    private static String text(byte[] b,int at,int length){return new String(b,at,length,StandardCharsets.ISO_8859_1);}
    private static long big(byte[] b,int at){return ((b[at]&255L)<<24)|((b[at+1]&255L)<<16)|((b[at+2]&255L)<<8)|(b[at+3]&255L);}
    private static long little(byte[] b,int at){return (b[at]&255L)|((b[at+1]&255L)<<8)|((b[at+2]&255L)<<16)|((b[at+3]&255L)<<24);}
}
