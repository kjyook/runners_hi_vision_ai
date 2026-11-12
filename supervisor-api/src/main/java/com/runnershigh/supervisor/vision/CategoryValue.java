package com.runnershigh.supervisor.vision;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.runnershigh.supervisor.monitoring.engine.Observation;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.util.Locale;

/**
 * 요청의 카테고리 값 하나(SPEC-003 v2). 다음 형태를 모두 받는다.
 * <pre>
 * true | false                                  값만(신뢰값 없음)
 * "yes" | "no" | "unknown"                      값만(대소문자 무시)
 * { "value": true | false | "unknown", "confidence": 0.87 }   값 + 신뢰값(0~1, 생략·null 가능)
 * </pre>
 * 형태가 틀리면 400 INVALID_REQUEST, 신뢰값이 0~1 밖이면 검증 오류(400 INVALID_REQUEST)다.
 */
@JsonDeserialize(using = CategoryValue.Deserializer.class)
public record CategoryValue(
        @NotNull Observation value,
        @DecimalMin("0.0") @DecimalMax("1.0") Double confidence) {

    public static CategoryValue of(boolean value) {
        return new CategoryValue(Observation.of(value), null);
    }

    static final class Deserializer extends JsonDeserializer<CategoryValue> {

        @Override
        public CategoryValue deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonToken t = p.currentToken();
            if (t == JsonToken.START_OBJECT) {
                Observation value = null;
                Double confidence = null;
                boolean hasValue = false;
                while (p.nextToken() == JsonToken.FIELD_NAME) {
                    String name = p.currentName();
                    p.nextToken();
                    switch (name) {
                        case "value" -> {
                            value = scalar(p, ctxt);
                            hasValue = true;
                        }
                        case "confidence" -> {
                            if (p.currentToken() == JsonToken.VALUE_NULL) {
                                confidence = null;
                            } else if (p.currentToken().isNumeric()) {
                                confidence = p.getDoubleValue();
                            } else {
                                return ctxt.reportInputMismatch(CategoryValue.class, "confidence 는 0~1 숫자여야 합니다");
                            }
                        }
                        default -> {
                            return ctxt.reportInputMismatch(CategoryValue.class, "알 수 없는 필드: " + name);
                        }
                    }
                }
                if (!hasValue) {
                    return ctxt.reportInputMismatch(CategoryValue.class, "value 가 필요합니다");
                }
                return new CategoryValue(value, confidence);
            }
            return new CategoryValue(scalar(p, ctxt), null);
        }

        private static Observation scalar(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonToken t = p.currentToken();
            if (t == JsonToken.VALUE_TRUE) {
                return Observation.YES;
            }
            if (t == JsonToken.VALUE_FALSE) {
                return Observation.NO;
            }
            if (t == JsonToken.VALUE_STRING) {
                switch (p.getText().trim().toLowerCase(Locale.ROOT)) {
                    case "yes" -> {
                        return Observation.YES;
                    }
                    case "no" -> {
                        return Observation.NO;
                    }
                    case "unknown" -> {
                        return Observation.UNKNOWN;
                    }
                    default -> {
                    }
                }
            }
            return ctxt.reportInputMismatch(CategoryValue.class, "카테고리 값은 true, false, \"unknown\" 중 하나여야 합니다");
        }

        @Override
        public CategoryValue getNullValue(DeserializationContext ctxt) {
            return null;
        }
    }
}
