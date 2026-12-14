package com.runnershigh.service.intervals;
import java.util.*;
/** Test fixture builder; actual intake still validates the resulting summary against its runs. */
public final class IntervalEvidenceFixtureSummary {
 private IntervalEvidenceFixtureSummary(){}
 public static Map<String,Object> summarize(Map<String,Object> batch,List<Map<String,Object>> runs){return StudyIntervalWire.summarize(batch,runs);}
}
