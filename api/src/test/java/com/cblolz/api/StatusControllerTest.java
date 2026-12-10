package com.cblolz.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cblolz.query.SafeQueryExecutor;
import com.cblolz.query.SafeQueryExecutor.WorkerState;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** GET /api/status over MockMvc, with the executor simulated. */
class StatusControllerTest {

  private final SafeQueryExecutor executor = mock(SafeQueryExecutor.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new StatusController(executor))
          .setControllerAdvice(new ApiExceptionHandler(Clock.systemUTC()))
          .build();

  @ParameterizedTest
  @CsvSource({"READY, ready", "STARTING, starting", "UNAVAILABLE, unavailable"})
  void saysWhetherTheWorkerIsReadyAndIsNeverCached(WorkerState state, String expected)
      throws Exception {
    when(executor.workerState()).thenReturn(state);

    mvc.perform(get("/api/status"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.status").value(expected))
        .andExpect(jsonPath("$.length()").value(1));
  }

  @Test
  void otherMethodsAreRefusedInTheApiFormat() throws Exception {
    mvc.perform(post("/api/status"))
        .andExpect(status().isMethodNotAllowed())
        .andExpect(jsonPath("$.error").value("METHOD_NOT_ALLOWED"));
  }
}
