package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

/** Errors forwarded to /error by the servlet container, in the API's own format. */
class ApiErrorControllerTest {

  @ParameterizedTest
  @CsvSource({
    "-1, 404, NOT_FOUND",
    "404, 404, NOT_FOUND",
    "405, 405, METHOD_NOT_ALLOWED",
    "413, 413, PAYLOAD_TOO_LARGE",
    "415, 415, INVALID_REQUEST",
    "400, 400, INVALID_REQUEST",
    "431, 400, INVALID_REQUEST",
    "500, 500, INTERNAL",
    "503, 500, INTERNAL",
    "999, 404, NOT_FOUND"
  })
  void mapsTheForwardedStatus(int forwarded, int status, String code) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/error");
    if (forwarded > 0) {
      request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, forwarded);
    }

    var response = new ApiErrorController().error(request);

    assertThat(response.getStatusCode().value()).isEqualTo(status);
    assertThat(response.getBody())
        .isNotNull()
        .satisfies(body -> {
          assertThat(body.error()).isEqualTo(code);
          assertThat(body.message()).isNotBlank();
        });
  }
}
