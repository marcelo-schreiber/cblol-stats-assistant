package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.api.ApiProperties.ClientIpSource;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpTest {

  private static MockHttpServletRequest request(String forwardedFor) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("10.0.0.1");
    if (forwardedFor != null) {
      request.addHeader("X-Forwarded-For", forwardedFor);
    }
    return request;
  }

  @Test
  void behindTheProxyTheLastHopIsTheClient() {
    // The first entries come from the client: forging them changes nothing.
    assertThat(ClientIp.of(request("6.6.6.6, 1.2.3.4"), ClientIpSource.X_FORWARDED_FOR_LAST))
        .isEqualTo("1.2.3.4");
    assertThat(ClientIp.of(request("1.2.3.4"), ClientIpSource.X_FORWARDED_FOR_LAST))
        .isEqualTo("1.2.3.4");
    assertThat(ClientIp.of(request(null), ClientIpSource.X_FORWARDED_FOR_LAST))
        .isEqualTo("10.0.0.1");
    assertThat(ClientIp.of(request(" , "), ClientIpSource.X_FORWARDED_FOR_LAST))
        .isEqualTo("10.0.0.1");
  }

  @Test
  void locallyTheHeaderIsIgnored() {
    assertThat(ClientIp.of(request("1.2.3.4"), ClientIpSource.REMOTE_ADDR)).isEqualTo("10.0.0.1");
  }

  @Test
  void logsShowAShortHashNotTheIp() {
    String hash = ClientIp.hash("1.2.3.4");

    assertThat(hash).hasSize(8).doesNotContain("1.2.3.4").isEqualTo(ClientIp.hash("1.2.3.4"));
    assertThat(ClientIp.hash("1.2.3.5")).isNotEqualTo(hash);
  }
}
