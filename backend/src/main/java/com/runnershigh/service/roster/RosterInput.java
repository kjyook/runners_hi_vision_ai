package com.runnershigh.service.roster;

import java.nio.charset.StandardCharsets;
import java.util.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
public class RosterInput {
    private final RosterPolicy policy;
    private final ObjectMapper json = JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public RosterInput(RosterPolicy policy) { this.policy = policy; }
    @SuppressWarnings("unchecked") public Map<String,Object> body(HttpServletRequest request, String... fields) {
        query(request);
        if (request.getContentType() == null || !request.getContentType().split(";",2)[0].trim().equalsIgnoreCase("application/json")) throw invalid();
        try {
            byte[] bytes = request.getInputStream().readNBytes(policy.maxJsonBytes()+1);
            if (bytes.length > policy.maxJsonBytes()) throw invalid();
            Object value = json.readValue(bytes, Object.class);
            if (!(value instanceof Map<?,?> map) || !map.keySet().equals(Set.of(fields))) throw invalid();
            return (Map<String,Object>) map;
        } catch (RosterFailure failure) { throw failure; }
        catch (Exception failure) { throw invalid(); }
    }
    public static void query(HttpServletRequest request, String... fields) {
        if (!request.getParameterMap().keySet().equals(Set.of(fields))) throw invalid();
        for (String field : fields) if (request.getParameterValues(field).length != 1) throw invalid();
    }
    public static String text(Map<String,Object> body, String key) { if (!(body.get(key) instanceof String value)) throw invalid(); return value; }
    public static String id(String value) { if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) throw invalid(); return value; }
    public static String version(Map<String,Object> body) {
        String value = text(body,"expectedDirectoryVersion");
        if (!value.matches("directory-v[1-9][0-9]{0,18}")) throw invalid();
        try { Long.parseLong(value.substring(11)); } catch (NumberFormatException error) { throw invalid(); }
        return value;
    }
    public static String login(Map<String,Object> body) { String value=text(body,"loginId"); if (!value.matches("[a-z0-9][a-z0-9._-]{2,63}")) throw invalid(); return value; }
    public static String name(Map<String,Object> body) { String value=text(body,"displayName"); if(value.matches("[\\s\\p{Z}\\uFEFF]*") || value.length()>200 || value.chars().anyMatch(c->c<32 || c==127)) throw invalid(); return value; }
    public static String password(Map<String,Object> body,String key) {
        String value=text(body,key);
        if(value.length()<12 || value.getBytes(StandardCharsets.UTF_8).length>72) throw invalid();
        for(int i=0;i<value.length();i++) { char c=value.charAt(i); if(Character.isHighSurrogate(c)) { if(++i>=value.length() || !Character.isLowSurrogate(value.charAt(i))) throw invalid(); } else if(Character.isLowSurrogate(c)) throw invalid(); }
        return value;
    }
    public static List<String> teacherIds(Map<String,Object> body) {
        if(!(body.get("teacherAccountIds") instanceof List<?> values) || values.size()>100) throw invalid();
        List<String> ids=new ArrayList<>(); for(Object value:values) { if(!(value instanceof String v)) throw invalid(); ids.add(id(v)); }
        if(new HashSet<>(ids).size()!=ids.size()) throw invalid(); return ids;
    }
    public static int limit(Map<String,Object> body) { Object value=body.get("limit"); if(!(value instanceof Integer n) || n<1 || n>100) throw invalid(); return n; }
    public static int offset(String value) { if(value==null || !value.matches("0|[1-9][0-9]{0,3}")) throw invalid(); int n=Integer.parseInt(value); if(n>1000) throw invalid(); return n; }
    public static RosterFailure invalid() { return new RosterFailure(400,"invalid_input"); }
}
