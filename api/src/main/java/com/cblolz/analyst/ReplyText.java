package com.cblolz.analyst;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Cleans what the LLM writes before anyone sees it. The LLM is never a free-text channel to the
 * user: every text it writes is cut to a size that fits its purpose, whatever the prompt says (an
 * injected question can make it write anything), and shown as plain text.
 */
final class ReplyText {

  /**
   * Markdown marks the model adds despite the prompt (bold, italics, code, strikethrough, a heading
   * or bullet at the start): the page shows plain text, where they would appear as is.
   */
  private static final Pattern MARKDOWN = Pattern.compile("\\*+|`+|~~|__+|^(#+|[-•]|\\d+\\.)\\s+");

  private ReplyText() {}

  /** {@code text} on one line, without markdown marks (the page shows text as is). */
  static String plain(String text) {
    String line = text.replaceAll("[\\p{Cc}\\s]+", " ").strip();
    return MARKDOWN.matcher(line).replaceAll("").replaceAll(" {2,}", " ").strip();
  }

  /** At most {@code maxChars} characters, ending with "…" when cut (never half a surrogate). */
  static String cut(String text, int maxChars) {
    if (text.length() <= maxChars) {
      return text;
    }
    int end = maxChars - 1;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end).stripTrailing() + "…";
  }

  /** The first JSON object in {@code content} (a fenced ```json block is accepted), or null. */
  static JsonNode jsonObject(String content, ObjectMapper json) {
    if (content == null) {
      return null;
    }
    int start = content.indexOf('{');
    int end = content.lastIndexOf('}');
    if (start < 0 || end <= start) {
      return null;
    }
    try {
      JsonNode node = json.readTree(content.substring(start, end + 1));
      return node.isObject() ? node : null;
    } catch (IOException e) {
      return null;
    }
  }

  /** For logs: one line, at most 200 characters. */
  static String abbreviate(String text) {
    String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
    return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
  }
}
