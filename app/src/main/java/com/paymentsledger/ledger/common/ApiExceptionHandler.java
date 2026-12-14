package com.paymentsledger.ledger.common;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.paymentsledger.ledger.logging.RequestLog;

import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ProblemDetail handleApiException(ApiException e, HttpServletRequest request) {
        return problem(request, e.getStatus(), e.getCode(), e.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail handleBadJson(HttpMessageNotReadableException e, HttpServletRequest request) {
        return problem(request, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request body is missing or is not valid JSON");
    }

    // Takes the request explicitly (not RequestContextHolder) because ApiKeyAuthFilter also sends
    // its 401s through here, before Spring MVC has bound the request to the thread.
    private ProblemDetail problem(HttpServletRequest request, HttpStatus status, String code, String detail) {
        RequestLog.of(request).result(code);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setProperty("code", code);
        return problem;
    }
}