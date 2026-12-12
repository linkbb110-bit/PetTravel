package com.nfu.pettravel.ai;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;

public record RouteRecommendationRequest(
        @NotNull @DecimalMin("0.00") @DecimalMax("1000000.00") @Digits(integer = 7, fraction = 2)
        BigDecimal budget,
        @NotNull @Positive @JsonDeserialize(using = PetIdDeserializer.class) Long petId,
        @NotBlank @Size(max = 1000) String requirements,
        @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate date) {

    /** Keep Jackson's default floating-point-to-Long coercion away from this ownership selector. */
    public static final class PetIdDeserializer extends JsonDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return parser.getLongValue();
            }
            if (parser.hasToken(JsonToken.VALUE_STRING)) {
                try {
                    return Long.valueOf(parser.getText());
                } catch (NumberFormatException invalidInteger) {
                    return (Long) context.handleWeirdStringValue(Long.class, parser.getText(), "petId must be an integer");
                }
            }
            return (Long) context.handleUnexpectedToken(Long.class, parser);
        }
    }
}
