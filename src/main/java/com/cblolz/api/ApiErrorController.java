package com.cblolz.api;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /error}, where the servlet container forwards errors that never reached a controller
 * (filters, {@code sendError}). Answers in the API's own format, {@link ApiError}, instead of
 * Spring Boot's (which also shows the framework). Called directly, with no error to report, it is a
 * 404 like any unknown address.
 */
@RestController
@Profile("!ingest & !transform")
class ApiErrorController implements ErrorController {

  @RequestMapping("/error")
  ResponseEntity<ApiError> error(HttpServletRequest request) {
    HttpStatus status =
        request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer code
            ? HttpStatus.resolve(code)
            : null;
    if (status == null || status == HttpStatus.NOT_FOUND) {
      return body(HttpStatus.NOT_FOUND, "NOT_FOUND", "Endereço inexistente. Use POST /api/ask.");
    }
    return switch (status) {
      case METHOD_NOT_ALLOWED -> body(status, "METHOD_NOT_ALLOWED", "Use POST /api/ask.");
      case PAYLOAD_TOO_LARGE -> ApiExceptionHandler.tooLarge();
      case UNSUPPORTED_MEDIA_TYPE ->
          body(status, "INVALID_REQUEST", "Envie o corpo como application/json.");
      default ->
          status.is4xxClientError()
              ? body(
                  HttpStatus.BAD_REQUEST,
                  "INVALID_REQUEST",
                  "Envie um JSON no formato {\"question\": \"...\"}.")
              : body(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", ApiExceptionHandler.INTERNAL);
    };
  }

  private static ResponseEntity<ApiError> body(HttpStatus status, String code, String message) {
    return ResponseEntity.status(status).body(new ApiError(code, message));
  }
}
