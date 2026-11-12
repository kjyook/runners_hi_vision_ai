package com.runnershigh.supervisor.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.Observation;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.Set;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.junit.jupiter.api.Test;

/** SPEC-003 v2: 카테고리 값은 true/false/"unknown" 또는 { value, confidence(0~1) } 로 받는다. */
class CategoryValueTest {

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Validator validator = Validation.byDefaultProvider().configure()
            .messageInterpolator(new ParameterMessageInterpolator()).buildValidatorFactory().getValidator();

    private VisionResultRequest parse(String categories) throws Exception {
        return mapper.readValue("""
                {"studentId":101,"sessionId":"s","frameId":"f","capturedAt":"2026-11-10T14:00:00+09:00",
                 "categories":%s}""".formatted(categories), VisionResultRequest.class);
    }

    @Test
    void 기존_true_false_형식은_그대로_받는다() throws Exception {
        VisionResultRequest r = parse("""
                {"presence":true,"lyingDown":false,"phoneUsage":true,"headDown":false,"handVisible":true}""");
        assertEquals(new Categories(true, false, true, false, true), r.categories().toCategories());
        assertEquals(CategoryConfidences.NONE, r.categories().toConfidences());
        assertTrue(validator.validate(r).isEmpty());
    }

    @Test
    void 값과_신뢰값과_unknown_을_함께_받는다() throws Exception {
        VisionResultRequest r = parse("""
                {"presence":{"value":true,"confidence":0.98},
                 "lyingDown":{"value":false,"confidence":0.91},
                 "phoneUsage":{"value":"unknown","confidence":0.42},
                 "headDown":"unknown",
                 "handVisible":{"value":"yes","confidence":null}}""");
        Categories c = r.categories().toCategories();
        assertEquals(Observation.YES, c.presence());
        assertEquals(Observation.NO, c.lyingDown());
        assertEquals(Observation.UNKNOWN, c.phoneUsage());
        assertEquals(Observation.UNKNOWN, c.headDown());
        assertEquals(Observation.YES, c.handVisible());
        CategoryConfidences k = r.categories().toConfidences();
        assertEquals(0.98, k.presence());
        assertEquals(0.42, k.phoneUsage());
        assertNull(k.headDown());
        assertNull(k.handVisible());
        assertTrue(validator.validate(r).isEmpty());
    }

    @Test
    void 신뢰값이_0_1_밖이면_검증_오류() throws Exception {
        VisionResultRequest r = parse("""
                {"presence":{"value":true,"confidence":1.2},"lyingDown":false,"phoneUsage":false,
                 "headDown":false,"handVisible":{"value":true,"confidence":-0.1}}""");
        Set<ConstraintViolation<VisionResultRequest>> v = validator.validate(r);
        assertEquals(2, v.size());
        assertTrue(v.stream().allMatch(x -> x.getPropertyPath().toString().endsWith("confidence")));
    }

    @Test
    void 잘못된_형식은_읽지_않는다() {
        assertThrows(MismatchedInputException.class, () -> parse("""
                {"presence":"maybe","lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}"""));
        assertThrows(MismatchedInputException.class, () -> parse("""
                {"presence":{"confidence":0.9},"lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}"""));
        assertThrows(MismatchedInputException.class, () -> parse("""
                {"presence":{"value":true,"confidance":0.9},"lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}"""));
        assertThrows(MismatchedInputException.class, () -> parse("""
                {"presence":{"value":true,"confidence":"high"},"lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}"""));
        assertThrows(MismatchedInputException.class, () -> parse("""
                {"presence":1,"lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}"""));
    }

    @Test
    void 카테고리가_빠지면_검증_오류() throws Exception {
        VisionResultRequest r = parse("""
                {"presence":true,"lyingDown":false,"phoneUsage":null,"headDown":false}""");
        Set<ConstraintViolation<VisionResultRequest>> v = validator.validate(r);
        assertEquals(2, v.size());
        assertFalse(v.stream().anyMatch(x -> x.getPropertyPath().toString().endsWith("presence")));
    }
}
