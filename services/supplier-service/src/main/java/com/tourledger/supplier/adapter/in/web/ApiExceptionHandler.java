package com.tourledger.supplier.adapter.in.web;

import com.tourledger.supplier.adapter.in.web.simulation.FaultInjector.SimulatedSupplierFault;
import com.tourledger.supplier.application.service.ConcurrencyConflictException;
import com.tourledger.supplier.application.service.HoldNotFoundException;
import com.tourledger.supplier.application.service.IdempotencyKeyReuseException;
import com.tourledger.supplier.domain.model.HoldNotConfirmableException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * RFC 9457 problem details. The status code tells the caller how to react:
 * 4xx = definitive (do not retry), 503 = transient (retry with the same idempotency key).
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(HoldNotConfirmableException.class)
    ProblemDetail notConfirmable(HoldNotConfirmableException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
        pd.setTitle("Hold not confirmable");
        pd.setProperty("holdStatus", e.status().name());
        return pd;
    }

    @ExceptionHandler(HoldNotFoundException.class)
    ProblemDetail notFound(HoldNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReuseException.class)
    ProblemDetail keyReuse(IdempotencyKeyReuseException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        pd.setTitle("Idempotency key reused");
        return pd;
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail integrity(DataIntegrityViolationException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "change violates an inventory constraint (capacity below held + confirmed?)");
    }

    @ExceptionHandler({ConcurrencyConflictException.class, SimulatedSupplierFault.class})
    ResponseEntity<ProblemDetail> transientFailure(RuntimeException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        pd.setTitle("Temporarily unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(pd);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }
}
