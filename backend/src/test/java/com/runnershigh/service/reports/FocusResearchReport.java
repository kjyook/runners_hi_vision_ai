package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.StudyAggregator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;

public final class FocusResearchReport {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected input and output JSON paths");
        var input = object(json(Files.readString(Path.of(args[0]))));
        Files.writeString(Path.of(args[1]), encode(renderDay(input)) + "\n");
    }

    static Map<String, Object> renderDay(Map<String, Object> input) {
        var policy = object(input.get("policy"));
        if (!"research".equals(policy.get("mode")) || !"day".equals(policy.get("scope")) || policy.get("focus") == null) {
            throw new IllegalArgumentException("A daily research focus policy is required");
        }
        var aggregated = StudyAggregator.aggregate(input);
        if (!"available".equals(aggregated.get("status"))) {
            throw new IllegalArgumentException("Cannot aggregate research report: " + aggregated.get("status"));
        }

        var reports = new ArrayList<Map<String, Object>>();
        for (var student : records(aggregated.get("students"))) {
            if (!"available".equals(student.get("status"))) {
                reports.add(map("studentId", student.get("studentId"), "status", student.get("status")));
                continue;
            }
            var day = object(student.get("aggregate"));
            reports.add(map("studentId", student.get("studentId"), "status", "available",
                    "facts", day.get("facts"),
                    "content", ReportRenderer.render(day, map("periodMinutes", policy.get("periodMinutes")))));
        }
        return map("mode", "research", "period", input.get("period"), "dataCutoff", input.get("dataCutoff"),
                "reports", reports);
    }
}
