package com.runnershigh.service.observations;

import com.runnershigh.service.aggregation.AggregationSupport;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Bounded canonical payload codec, independent of any claimed client hash. */
final class StudyIntervalPayload {
    private StudyIntervalPayload() {}
    record Packed(byte[] bytes,int canonicalBytes,String hash) {
        Packed { bytes=bytes.clone(); }
        @Override public byte[] bytes(){return bytes.clone();}
    }
    private static IllegalStateException failure(){return new IllegalStateException("study_interval_dependency");}
    static Packed pack(Map<String,Object> value,int maximum){
        var raw=AggregationSupport.canonical(value).getBytes(StandardCharsets.UTF_8);
        if(raw.length<1||raw.length>maximum)throw failure();
        var compressor=new Deflater();
        try{
            compressor.setInput(raw);compressor.finish();var output=new ByteArrayOutputStream();var buffer=new byte[4096];
            while(!compressor.finished()){
                int n=compressor.deflate(buffer);if(n<=0||output.size()+n>maximum+1024)throw failure();output.write(buffer,0,n);
            }
            return new Packed(output.toByteArray(),raw.length,AggregationSupport.manifestHash(value));
        }finally{compressor.end();}
    }
    static Map<String,Object> unpack(byte[] packed,int declared,int maximum,String expectedHash){
        if(packed==null||packed.length<1||packed.length>maximum+1024||declared<1||declared>maximum||!hash(expectedHash))throw failure();
        var inflater=new Inflater();
        try{
            inflater.setInput(packed);var out=new ByteArrayOutputStream(Math.min(declared,8192));var buffer=new byte[4096];
            while(!inflater.finished()){
                int n=inflater.inflate(buffer);
                if(n<=0||out.size()+n>declared)throw failure();out.write(buffer,0,n);
            }
            if(inflater.getRemaining()!=0||out.size()!=declared)throw failure();
            var result=copy(json(out.toByteArray()));
            if(!AggregationSupport.manifestHash(result).equals(expectedHash))throw failure();
            return result;
        }catch(RuntimeException invalid){throw failure();}
        catch(java.util.zip.DataFormatException invalid){throw failure();}
        finally{inflater.end();}
    }
}
