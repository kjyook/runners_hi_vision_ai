package com.runnershigh.service.aggregation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import static com.runnershigh.service.observations.ObservationValues.*;
import com.runnershigh.service.shared.ServiceTime;

/** Pure JSON/date helpers; no authority, database or policy defaults. */
public final class AggregationSupport {
    private AggregationSupport(){}
    public static long ms(Object value){return Instant.parse((String)value).toEpochMilli();}
    public static String iso(long value){return ServiceTime.format(Instant.ofEpochMilli(value));}
    public static boolean between(Object at,Object start,Object end){return compare(at,start)>=0&&compare(at,end)<0;}
    public static List<Map<String,Object>> records(Object value){if(!(value instanceof List<?> list))throw new IllegalArgumentException("invalid_aggregation_records");return list.stream().map(com.runnershigh.service.observations.ObservationValues::object).toList();}
    public static List<String> strings(Object value){if(!(value instanceof List<?> list))throw new IllegalArgumentException("invalid_aggregation_strings");return list.stream().map(v->(String)v).toList();}
    /** Shortest decimal that round-trips to the same IEEE value. Java's shortest formatter has
     * different subnormal choices from ECMAScript, so test decimal candidates against the exact value. */
    private static String numeric(Number value){
        double d=value.doubleValue();if(!Double.isFinite(d))throw new IllegalArgumentException("invalid_aggregation_number");if(d==0)return "0";
        boolean negative=d<0;double magnitude=Math.abs(d);
        if(magnitude<=MAX&&magnitude==Math.rint(magnitude))return (negative?"-":"")+Long.toString((long)magnitude);
        BigDecimal exact=new BigDecimal(magnitude),chosen=null;
        for(int precision=1;precision<=17&&chosen==null;precision++){
            BigDecimal lower=exact.round(new MathContext(precision,RoundingMode.FLOOR)).stripTrailingZeros();
            BigDecimal upper=exact.round(new MathContext(precision,RoundingMode.CEILING)).stripTrailingZeros();
            for(BigDecimal candidate:new BigDecimal[]{lower,upper}){
                if(Double.doubleToRawLongBits(Double.parseDouble(candidate.toString()))!=Double.doubleToRawLongBits(magnitude))continue;
                if(chosen==null)chosen=candidate;
                else{int distance=candidate.subtract(exact).abs().compareTo(chosen.subtract(exact).abs());
                    if(distance<0||distance==0&&!candidate.unscaledValue().testBit(0)&&chosen.unscaledValue().testBit(0))chosen=candidate;}
            }
        }
        if(chosen==null)throw new IllegalStateException("aggregation_number_unrepresentable");
        String digits=chosen.unscaledValue().toString();int exponent=digits.length()-chosen.scale()-1;
        String result=exponent>=-6&&exponent<21?chosen.toPlainString():digits.charAt(0)+(digits.length()>1?"."+digits.substring(1):"")+"e"+(exponent>=0?"+":"")+exponent;
        return (negative?"-":"")+result;
    }

    public static String canonical(Object value){
        if(value instanceof Map<?,?> m){var sorted=new TreeMap<String,Object>();m.forEach((k,v)->sorted.put((String)k,v));return "{"+String.join(",",sorted.entrySet().stream().map(e->encode(e.getKey())+":"+canonical(e.getValue())).toList())+"}";}
        if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(AggregationSupport::canonical).toList())+"]";
        if(value instanceof Number n)return numeric(n);return encode(value);
    }
    public static String manifestHash(Object value){return sha256(canonical(value));}
    public static String sha256(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException("dependency_failure");}}
    /** Node's default ICU collation for the ASCII identity/version alphabet used in these models.
     * Case differences are tertiary: compare the entire primary string before lower/upper ties. */
    public static int localeCompare(String a,String b){
        String alphabet=" _-,;:!?.'\"()[]{}@*/\\&#%`^+<=>|~$0123456789abcdefghijklmnopqrstuvwxyz";int n=Math.min(a.length(),b.length());
        for(int i=0;i<n;i++){char x=Character.toLowerCase(a.charAt(i)),y=Character.toLowerCase(b.charAt(i));if(x!=y){int p=alphabet.indexOf(x),q=alphabet.indexOf(y);return p>=0&&q>=0?Integer.compare(p,q):Character.compare(x,y);}}
        if(a.length()!=b.length())return Integer.compare(a.length(),b.length());
        for(int i=0;i<n;i++)if(a.charAt(i)!=b.charAt(i)){boolean x=Character.isLowerCase(a.charAt(i)),y=Character.isLowerCase(b.charAt(i));if(x!=y)return x?-1:1;return Character.compare(a.charAt(i),b.charAt(i));}return 0;
    }
    public static String periodKey(Map<String,Object> prepared,Object at){var period=object(prepared.get("period"));double interval=countValue(object(prepared.get("policy")).get("periodMinutes"))*60000.0;return period.get("serviceDate")+":period:"+(long)Math.floor((double)(ms(at)-ms(period.get("start")))/interval);}
    public static Object snapshot(Object value){return snapshot(value,new IdentityHashMap<>(),0);}
    private static Object snapshot(Object value,IdentityHashMap<Object,Boolean> active,int depth){
        if(depth>128)throw new IllegalArgumentException("invalid_aggregation_input");
        if(value instanceof Map<?,?> m){if(active.put(value,true)!=null)throw new IllegalArgumentException("invalid_aggregation_input");try{var result=new LinkedHashMap<String,Object>();for(var entry:m.entrySet()){if(!(entry.getKey() instanceof String key))throw new IllegalArgumentException("invalid_aggregation_input");result.put(key,snapshot(entry.getValue(),active,depth+1));}return Collections.unmodifiableMap(result);}finally{active.remove(value);}}
        if(value instanceof List<?> list){if(active.put(value,true)!=null)throw new IllegalArgumentException("invalid_aggregation_input");try{var result=new ArrayList<Object>();for(var item:list)result.add(snapshot(item,active,depth+1));return Collections.unmodifiableList(result);}finally{active.remove(value);}}
        return freeze(value);
    }
}
