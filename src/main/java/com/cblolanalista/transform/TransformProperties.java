package com.cblolanalista.transform;

import java.nio.file.Path;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where the raw snapshot is and where the database goes. Set in application-transform.yml. */
@ConfigurationProperties(prefix = "transform")
public record TransformProperties(Path rawDir, Path output, String liga) {

  public TransformProperties {
    Objects.requireNonNull(rawDir, "transform.raw-dir");
    Objects.requireNonNull(output, "transform.output");
    Objects.requireNonNull(liga, "transform.liga");
  }
}
