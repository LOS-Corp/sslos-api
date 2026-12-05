package com.laundry.common.error;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Map;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/** Định dạng lỗi chung của mọi API. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@Getter
@EqualsAndHashCode
@ToString
public final class ApiError {
    private final Instant timestamp;
    private final int status;
    private final String code;
    private final String message;
    private final Map<String, String> fields;
    private final Map<String, Object> details;
    private final String path;

    public ApiError(Instant timestamp, int status, String code, String message, Map<String, String> fields, Map<String, Object> details, String path) {
        this.timestamp = timestamp;
        this.status = status;
        this.code = code;
        this.message = message;
        this.fields = fields;
        this.details = details;
        this.path = path;
    }

    public static ApiError of(ErrorCode code, String message, String path) {
        return new ApiError(Instant.now(), code.status().value(), code.name(), message, Map.of(), Map.of(), path);
    }
}
