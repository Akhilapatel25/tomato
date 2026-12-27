package com.tomato.common.error;

import java.util.Map;

public record ApiErrorResponse(ErrorBody error) {

    public record ErrorBody(String code, String message, Map<String, Object> details) {
    }

    public static ApiErrorResponse of(String code, String message, Map<String, Object> details) {
        return new ApiErrorResponse(new ErrorBody(code, message, details == null ? Map.of() : details));
    }
}
