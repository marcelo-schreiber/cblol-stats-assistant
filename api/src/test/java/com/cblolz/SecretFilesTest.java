package com.cblolz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class SecretFilesTest {

  @Test
  void readsEachSecretFileIntoAPropertyAndDeletesThemAll(@TempDir Path tmp) throws IOException {
    Path dir = Files.createDirectory(tmp.resolve("cblolz-secrets.abc"));
    Files.writeString(dir.resolve("EMPIRIOLABS_API_KEY"), "sk-test\n");
    Files.writeString(dir.resolve("not-a-name"), "ignored");
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test", Map.of("llm.api-key", "${LLM_API_KEY:${EMPIRIOLABS_API_KEY:}}")));

    SecretFiles.load(environment, dir);

    // The same placeholder application.yml uses now finds the key.
    assertThat(environment.getProperty("llm.api-key")).isEqualTo("sk-test");
    assertThat(environment.getProperty("not-a-name")).isNull();
    assertThat(dir).doesNotExist();
    // A second pass changes nothing.
    SecretFiles.load(environment, dir);
    assertThat(environment.getProperty("EMPIRIOLABS_API_KEY")).isEqualTo("sk-test");
  }

  @Test
  void doesNothingWithoutTheVariable() {
    StandardEnvironment environment = new StandardEnvironment();

    new SecretFiles().postProcessEnvironment(environment, null);

    assertThat(environment.getPropertySources().contains(SecretFiles.SOURCE_NAME)).isFalse();
  }

  @Test
  void refusesToStartWhenTheFilesCannotBeRead(@TempDir Path tmp) {
    StandardEnvironment environment = new StandardEnvironment();

    assertThatThrownBy(() -> SecretFiles.load(environment, tmp.resolve("missing")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("secret files");
  }
}
