package com.cblolanalista.leaguepedia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LeaguepediaPropertiesTest {

  @Test
  void toStringNeverShowsThePassword() {
    LeaguepediaProperties properties = withCredentials("Tester@bot", "not-a-real-password");

    assertThat(properties.toString()).contains("Tester@bot").doesNotContain("not-a-real-password");
    assertThat(properties.hasCredentials()).isTrue();
  }

  @Test
  void acceptsQuotedValuesFromDotEnvFiles() {
    LeaguepediaProperties properties = withCredentials("\"Tester@bot\"", " 'secret' ");

    assertThat(properties.botUser()).isEqualTo("Tester@bot");
    assertThat(properties.botPassword()).isEqualTo("secret");
  }

  @Test
  void missingCredentialsMeanAnonymous() {
    assertThat(withCredentials(null, null).hasCredentials()).isFalse();
    assertThat(withCredentials("", "  ").hasCredentials()).isFalse();
  }

  @Test
  void rejectsHalfConfiguredCredentials() {
    assertThatThrownBy(() -> withCredentials("Tester@bot", ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("LEAGUEPEDIA_BOT_PASSWORD");
  }

  private static LeaguepediaProperties withCredentials(String user, String password) {
    return new LeaguepediaProperties(
        URI.create("https://lol.fandom.com/api.php"),
        "test",
        user,
        password,
        Duration.ofSeconds(3),
        Duration.ofSeconds(10),
        3,
        Duration.ofSeconds(30),
        Duration.ofMinutes(5),
        Duration.ofSeconds(8),
        500,
        10,
        Path.of(".cache"));
  }
}
