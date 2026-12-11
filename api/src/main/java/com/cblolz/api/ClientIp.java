package com.cblolz.api;

import com.cblolz.api.ApiProperties.ClientIpSource;
import jakarta.servlet.http.HttpServletRequest;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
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

  /**
   * The client the limits apply to: its IPv4 address, or the /64 network of its IPv6 address (every
   * IPv6 subscriber gets at least a /64, so one person can rotate through 2^64 addresses; an
   * IPv4-mapped IPv6 address counts as the IPv4 one).
   */
  static String of(HttpServletRequest request, ClientIpSource source) {
    if (source == ClientIpSource.X_FORWARDED_FOR_LAST) {
      String header = request.getHeader("X-Forwarded-For");
      if (header != null && !header.isBlank()) {
        String[] hops = header.split(",");
        String last = hops[hops.length - 1].strip();
        if (!last.isEmpty()) {
          return key(last);
        }
      }
    }
    return key(request.getRemoteAddr());
  }

  /** {@code address} as a rate-limit key; anything that is not an IP literal stays as it is. */
  static String key(String address) {
    if (address == null) {
      return "";
    }
    String literal = address.strip();
    if (literal.startsWith("[") && literal.endsWith("]")) {
      literal = literal.substring(1, literal.length() - 1);
    }
    int zone = literal.indexOf('%');
    if (zone >= 0) {
      literal = literal.substring(0, zone);
    }
    InetAddress parsed;
    try {
      // A literal only: never a DNS lookup.
      parsed = InetAddress.ofLiteral(literal);
    } catch (IllegalArgumentException e) {
      return address;
    }
    if (parsed instanceof Inet6Address) {
      byte[] network = Arrays.copyOf(parsed.getAddress(), 16);
      Arrays.fill(network, 8, 16, (byte) 0);
      try {
        return InetAddress.getByAddress(network).getHostAddress() + "/64";
      } catch (UnknownHostException e) {
        throw new IllegalStateException("16 bytes are always an IPv6 address", e);
      }
    }
    return parsed.getHostAddress();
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
