package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.AnswersQuestions;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;

/**
 * The API needs the analyst, which only exists in runs that answer questions; and it only makes
 * sense in a web run. Every API bean says so through {@link ServesApi}, never through a list of
 * profiles to keep in step (a new command would need every list changed).
 */
class ApiProfileTest {

  @Test
  void apiBeansLiveWhereTheAnalystLivesAndOnlyInAWebRun() throws Exception {
    assertThat(ServesApi.class.getAnnotation(AnswersQuestions.class)).isNotNull();
    for (Class<?> type :
        new Class<?>[] {
          AskController.class,
          StatusController.class,
          ApiExceptionHandler.class,
          ApiErrorController.class,
          ApiConfiguration.class
        }) {
      assertThat(type.getAnnotation(ServesApi.class)).as(type.getSimpleName()).isNotNull();
      assertThat(type.getAnnotation(Profile.class)).as(type.getSimpleName()).isNull();
    }
    for (String name :
        new String[] {
          "com.cblolz.analyst.AnalystConfiguration", "com.cblolz.query.QueryConfiguration"
        }) {
      assertThat(Class.forName(name).getAnnotation(AnswersQuestions.class)).as(name).isNotNull();
    }
  }
}
