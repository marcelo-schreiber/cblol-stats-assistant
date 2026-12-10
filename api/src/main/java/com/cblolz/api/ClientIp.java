package com.cblolz.api;

import com.cblolz.api.ApiProperties.ClientIpSource;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;

/**
 * The client's IP for the rate limit, and a short hash of it for the logs (never the IP itself).
 */
final class ClientIp {

  private static final String HMAC = "HmacSHA256";

  /**
   * A random key per run (256 bits, never stored): without it nobody can map a hash back to an IP,
   * even by trying all 2^32 IPv4 addresses, and the same IP hashes differently after a restart.
   */
  private static final SecretKey KEY = newKey();

  private ClientIp() {}

  static String of(HttpServletRequest request, ClientIpSource source) {
    if (source == ClientIpSource.X_FORWARDED_FOR_LAST) {
      String header = request.getHeader("X-Forwarded-For");
      if (header != null && !header.isBlank()) {
        String[] hops = header.split(",");
        String last = hops[hops.length - 1].strip();
        if (!last.isEmpty()) {
          return last;
        }
      }
    }
    return request.getRemoteAddr();
  }

  /**
   * 8 hex characters of the IP's HMAC-SHA256 under the run's key: enough to follow one client in
   * the logs of one run. A keyed MAC, not a salted digest, is the construction meant for this.
   */
  static String hash(String ip) {
    try {
      Mac mac = Mac.getInstance(HMAC); // not thread-safe, and cheap to create
      mac.init(KEY);
      return HexFormat.of().formatHex(mac.doFinal(ip.getBytes(StandardCharsets.UTF_8)), 0, 4);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(HMAC + " is always available", e);
    }
  }

  private static SecretKey newKey() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance(HMAC);
      generator.init(256);
      return generator.generateKey();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(HMAC + " is always available", e);
    }
  }
}
