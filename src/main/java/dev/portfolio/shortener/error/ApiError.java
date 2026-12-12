package dev.portfolio.shortener.error;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** Every error response has this shape: {"error": "...", "message": "...", "details": [...]}. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ApiError(String error, String message, List<FieldProblem> details) {

    public record FieldProblem(String field, String message) {
    }

    public static ApiError of(String error, String message) {
        return new ApiError(error, message, List.of());
    }
}
