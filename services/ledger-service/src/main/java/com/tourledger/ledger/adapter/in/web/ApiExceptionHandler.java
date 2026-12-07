package com.tourledger.ledger.adapter.in.web;

import com.tourledger.ledger.application.port.out.SettlementSource.SettlementSourceUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.net.URI;

/** RFC 9457 problem details, same conventions as the other services. */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(SettlementSourceUnavailableException.class)
    ProblemDetail upstream(SettlementSourceUnavailableException e) {
        return problem(HttpStatus.BAD_GATEWAY, "settlement-report-unavailable", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return problem(HttpStatus.BAD_REQUEST, "bad-request", e.getMessage());
    }

    private static ProblemDetail problem(HttpStatus status, String type, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create("https://tourledger.dev/problems/" + type));
        return pd;
    }
}
