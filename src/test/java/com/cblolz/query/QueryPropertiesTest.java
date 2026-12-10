package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

class QueryPropertiesTest {

  private static QueryProperties.Worker worker(List<String> jvmOptions) {
    return new QueryProperties.Worker(
        DataSize.ofMegabytes(256),
        DataSize.ofMegabytes(64),
        Duration.ofSeconds(30),
        Duration.ofSeconds(2),
        false,
        false,
        null,
        jvmOptions);
  }

  @Test
  void workerJvmOptionsDefaultToNone() {
    assertThat(worker(null).jvmOptions()).isEmpty();
  }

  /** Only options: anything else would be read as the main class or one of its arguments. */
  @Test
  void workerJvmOptionsMustBeOptions() {
    assertThat(worker(List.of("-Djava.library.path=/app/native")).jvmOptions()).hasSize(1);
    for (String bad : List.of("com.example.Main", "-", "", " -Xmx1g", "-Xmx1g ")) {
      assertThatThrownBy(() -> worker(List.of(bad)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("query.worker.jvm-options");
    }
  }
}
