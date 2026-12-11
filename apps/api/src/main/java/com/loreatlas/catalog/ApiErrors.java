package com.loreatlas.catalog;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG=LoggerFactory.getLogger(ApiErrors.class);
    @ExceptionHandler(ApiException.class) public ResponseEntity<?> api(ApiException e,HttpServletRequest r) { return response(e.status(),e.code(),e.getMessage(),r); }
    @ExceptionHandler({HttpMessageNotReadableException.class,MethodArgumentTypeMismatchException.class,MissingServletRequestParameterException.class})
    public ResponseEntity<?> invalid(Exception e,HttpServletRequest r) {
        String path=r.getRequestURI();
        boolean review=path.startsWith("/api/v1/me/corrections") || path.startsWith("/api/v1/admin/corrections")
                || path.endsWith("/review-context") || path.endsWith("/history");
        return response(review ? 422 : 400,review ? "VALIDATION_ERROR" : "INVALID_REQUEST","Malformed JSON or invalid parameter type",r);
    }
    @ExceptionHandler({NoHandlerFoundException.class,NoResourceFoundException.class})
    public ResponseEntity<?> missing(Exception e,HttpServletRequest r) { return response(404,"NOT_FOUND","Endpoint not found",r); }
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<?> method(Exception e,HttpServletRequest r) { return response(405,"METHOD_NOT_ALLOWED","Method not allowed",r); }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<?> media(Exception e,HttpServletRequest r) { return response(415,"UNSUPPORTED_MEDIA_TYPE","Use application/json for this request",r); }
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict(Exception e,HttpServletRequest r) { return response(409,"DATA_CONFLICT","Import conflicts with existing catalogue data",r); }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception e,HttpServletRequest r) {
        LOG.error("Request failed: requestId={}, exception={}",r.getAttribute("requestId"),e.getClass().getSimpleName());
        return response(500,"INTERNAL_ERROR","Request failed; use requestId to locate the operation",r);
    }
    private ResponseEntity<?> response(int status,String code,String message,HttpServletRequest request) {
        // Errors always use the API's JSON envelope, including requests that accept only SSE.
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error",Map.of("code",code,"message",message),"requestId",String.valueOf(request.getAttribute("requestId"))));
    }
}
