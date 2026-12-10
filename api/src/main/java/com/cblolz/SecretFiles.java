package com.cblolz;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Secrets handed over in files instead of environment variables. The Docker image's entrypoint
 * moves the API keys from the environment into files under {@code CBLOLZ_SECRETS_DIR} before
 * starting the app, so no process keeps them in its {@code /proc/<pid>/environ} (PID 1 included,
 * which a worker sharing the app's user could read). Here each file becomes a property named after
 * it (e.g. {@code EMPIRIOLABS_API_KEY}), and the files are deleted at once: from then on the keys
 * live only in this process's memory, which the image keeps non-dumpable.
 */
public final class SecretFiles implements EnvironmentPostProcessor {

  static final String DIRECTORY_VARIABLE = "CBLOLZ_SECRETS_DIR";
  static final String SOURCE_NAME = "secretFiles";
  private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    String directory = environment.getProperty(DIRECTORY_VARIABLE);
    if (directory != null && !directory.isBlank()) {
      load(environment, Path.of(directory));
    }
  }

  /** Reads every secret file of {@code directory} into the environment, then deletes them all. */
  static void load(ConfigurableEnvironment environment, Path directory) {
    if (environment.getPropertySources().contains(SOURCE_NAME)) {
      // Already read (Spring may post-process the environment more than once).
      return;
    }
    Map<String, Object> secrets = new LinkedHashMap<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        if (Files.isRegularFile(file) && NAME.matcher(name).matches()) {
          secrets.put(name, Files.readString(file, StandardCharsets.UTF_8).strip());
        }
        Files.delete(file);
      }
      Files.delete(directory);
    } catch (IOException e) {
      // Without the files the keys are missing and the LLM calls fail; never start half-hidden.
      throw new IllegalStateException(
          "Cannot read and delete the secret files in " + directory + ": " + e, e);
    }
    environment.getPropertySources().addLast(new MapPropertySource(SOURCE_NAME, secrets));
  }
}
