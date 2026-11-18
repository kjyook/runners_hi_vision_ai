package com.runnershigh.service.teacherobservations;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import static com.runnershigh.service.observations.ObservationValues.map;

@RestController
@RequestMapping("/api/study-observations/{facilityId}/{serviceDate}")
@ConditionalOnProperty(prefix="rhv.study-intervals",name="enabled",havingValue="true")
public final class StudyIntervalReadController {
    private final SessionStudyIntervalReadService service;
    public StudyIntervalReadController(SessionStudyIntervalReadService service){this.service=service;}
    @GetMapping public ResponseEntity<?> list(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable("facilityId")String facility,@PathVariable("serviceDate")String date,@RequestParam MultiValueMap<String,String> query) {
        if(!Set.of("queryVersion","after","limit","directoryVersion").containsAll(query.keySet())||!single(query)||!"1".equals(query.getFirst("queryVersion")))return response(map("status","invalid_request"));
        String raw=query.getFirst("limit");int limit=raw==null?25:raw.matches("[1-9][0-9]?")?Integer.parseInt(raw):0;
        return response(service.read(actor,request.getSession(false),facility,date,null,query.getFirst("after"),limit,query.getFirst("directoryVersion")));
    }
    @GetMapping("/students/{studentId}") public ResponseEntity<?> student(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable("facilityId")String facility,@PathVariable("serviceDate")String date,@PathVariable("studentId")String student,@RequestParam MultiValueMap<String,String> query) {
        if(!query.keySet().equals(Set.of("queryVersion"))||!single(query)||!"1".equals(query.getFirst("queryVersion")))return response(map("status","invalid_request"));
        return response(service.read(actor,request.getSession(false),facility,date,student,null,1,null));
    }
    private static boolean single(MultiValueMap<String,String> query){return query.values().stream().allMatch(v->v.size()==1);}
    private static ResponseEntity<?> response(Map<String,Object> value){
        int status=switch((String)value.get("status")){case "available","policy_unavailable"->200;case "invalid_request"->400;case "scope_changed"->409;case "not_found"->404;case "forbidden"->"unauthenticated".equals(value.get("reason"))?401:403;default->503;};
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(value);
    }
}
