package com.cblolz.api;

import com.cblolz.api.ApiProperties.ClientIpSource;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * The client's IP for the rate limit, and a short hash of it for the logs (never the IP itself).
 */
final class ClientIp {

  private static final byte[] SALT = new SecureRandom().generateSeed(16);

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

  /** 8 hex characters of a salted hash: enough to follow one client in the logs of one run. */
  static String hash(String ip) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(SALT);
      return HexFormat.of().formatHex(digest.digest(ip.getBytes(StandardCharsets.UTF_8)), 0, 4);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
