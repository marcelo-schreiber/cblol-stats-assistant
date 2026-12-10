package com.cblolz.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;

/**
 * Body of {@code POST /api/ask}. The question must be a JSON string: Jackson would turn a number or
 * a boolean into text ({@code 123} into "123") and send it to the LLM.
 */
public record AskRequest(@JsonDeserialize(using = AskRequest.StrictString.class) String question) {

  /** A JSON string as it is; any other token (number, boolean, array, object) is refused. */
  static final class StrictString extends StdDeserializer<String> {

    private static final long serialVersionUID = 1L;

    StrictString() {
      super(String.class);
    }

    @Override
    public String deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      if (parser.currentToken() != JsonToken.VALUE_STRING) {
        return (String) context.handleUnexpectedToken(String.class, parser);
      }
      return parser.getText();
    }
  }
}
