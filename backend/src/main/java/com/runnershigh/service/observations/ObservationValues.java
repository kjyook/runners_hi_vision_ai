package com.runnershigh.service.observations;

import com.runnershigh.service.shared.ServiceTime;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** JSON value helpers, with JavaScript Number semantics and detached immutable results. */
public final class ObservationValues {
    public static final long MAX=9007199254740991L;
    private static final JsonMapper JSON=JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private ObservationValues(){}
    public static Object json(String raw){try{return JSON.readValue(raw,Object.class);}catch(Exception failure){throw new ObservationFailure("invalid_shape","json");}}
    public static Object json(byte[] raw){try{String s=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();return json(s.startsWith("\uFEFF")?s.substring(1):s);}catch(ObservationFailure failure){throw failure;}catch(Exception failure){throw new ObservationFailure("invalid_shape","json");}}
    public static String encode(Object value){return JSON.writeValueAsString(value);}
    @SuppressWarnings("unchecked") public static Map<String,Object> object(Object value){if(!(value instanceof Map<?,?> m)||m.keySet().stream().anyMatch(k->!(k instanceof String)))throw new ObservationFailure("invalid_shape","value");return (Map<String,Object>)m;}
    public static boolean record(Object value){return value instanceof Map<?,?> m&&m.keySet().stream().allMatch(k->k instanceof String);}
    public static boolean keys(Object value,String...keys){return record(value)&&object(value).keySet().equals(Set.of(keys));}
    public static Map<String,Object> map(Object... fields){var m=new LinkedHashMap<String,Object>();for(int i=0;i<fields.length;i+=2)m.put((String)fields[i],fields[i+1]);return object(freeze(m));}
    public static Object freeze(Object value){
        if(value instanceof Map<?,?> m){var copy=new LinkedHashMap<String,Object>();for(var e:m.entrySet()){if(!(e.getKey() instanceof String key))throw new ObservationFailure("invalid_shape","value");copy.put(key,freeze(e.getValue()));}return Collections.unmodifiableMap(copy);}
        if(value instanceof List<?> list)return Collections.unmodifiableList(list.stream().map(ObservationValues::freeze).toList());
        if(value instanceof Number n){double d=n.doubleValue();if(!Double.isFinite(d))throw new ObservationFailure("invalid_shape","value");if(d==Math.rint(d)&&Math.abs(d)<=MAX)return (long)d;return d;}
        if(value==null||value instanceof String||value instanceof Boolean)return value;
        throw new ObservationFailure("invalid_shape","value");
    }
    public static Map<String,Object> copy(Object value){return object(freeze(value));}
    public static boolean id(Object value){return value instanceof String s&&s.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");}
    public static boolean version(Object value){return value instanceof String s&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    public static boolean nullableId(Object value){return value==null||id(value);}
    public static boolean nullableVersion(Object value){return value==null||version(value);}
    public static boolean hash(Object value){return value instanceof String s&&s.matches("[a-f0-9]{64}");}
    public static boolean member(Object value,String... choices){return value instanceof String&&Arrays.asList(choices).contains(value);}
    public static boolean number(Object value,double min,double max){return value instanceof Number n&&Double.isFinite(n.doubleValue())&&n.doubleValue()>=min&&n.doubleValue()<=max;}
    public static boolean count(Object value,long minimum){return number(value,minimum,MAX)&&((Number)value).doubleValue()==Math.rint(((Number)value).doubleValue());}
    public static long countValue(Object value){return ((Number)value).longValue();}
    public static boolean instant(Object value){if(!(value instanceof String s)||!s.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"))return false;try{return ServiceTime.format(Instant.parse(s)).equals(s);}catch(RuntimeException bad){return false;}}
    public static int compare(Object a,Object b){return ((String)a).compareTo((String)b);}
    public static Map<String,Object> pick(Map<String,Object> m,String... fields){var r=new LinkedHashMap<String,Object>();for(String f:fields)r.put(f,m.get(f));return r;}
}
