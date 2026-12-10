package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.analyst.Analyst;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;

/**
 * The API needs the {@link Analyst}, which only exists outside the ingest and transform commands.
 * Without the same profile, those commands fail to start for lack of an Analyst bean.
 */
class ApiProfileTest {

  @Test
  void apiBeansLiveInTheSameProfilesAsTheAnalyst() throws Exception {
    String[] analyst =
        Class.forName("com.cblolz.analyst.AnalystConfiguration")
            .getAnnotation(Profile.class)
            .value();
    for (Class<?> type :
        new Class<?>[] {
          AskController.class,
          StatusController.class,
          ApiExceptionHandler.class,
          ApiConfiguration.class
        }) {
      assertThat(type.getAnnotation(Profile.class)).as(type.getSimpleName()).isNotNull();
      assertThat(type.getAnnotation(Profile.class).value())
          .as(type.getSimpleName())
          .isEqualTo(analyst);
    }
  }
}
