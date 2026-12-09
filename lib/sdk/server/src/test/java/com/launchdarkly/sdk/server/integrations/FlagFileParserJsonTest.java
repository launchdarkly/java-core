package com.launchdarkly.sdk.server.integrations;

import com.google.gson.JsonSyntaxException;
import com.launchdarkly.sdk.server.integrations.FileDataSourceParsing.FileDataException;
import com.launchdarkly.sdk.server.integrations.FileDataSourceParsing.JsonFlagFileParser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

@SuppressWarnings("javadoc")
public class FlagFileParserJsonTest extends FlagFileParserTestBase {
  public FlagFileParserJsonTest() {
    super(new JsonFlagFileParser(), ".json");
  }

  // The message of a parse failure is logged, and the file data source also reports it in its status.
  // It names the problem and its position. Gson's JSON path is left out, because in a malformed
  // document the path can hold a value from the file.

  @Test
  public void syntaxErrorIsDescribedByItsProblemAndPositionWithoutThePath() throws Exception {
    // Braces in place of brackets make the first target a member name, which Gson puts in its path.
    String doc = "{\n"
        + "  \"segments\": {\n"
        + "    \"s1\": {\n"
        + "      \"key\": \"s1\",\n"
        + "      \"included\": {\"alice@example.com\", \"bob@example.com\"}\n"
        + "    }\n"
        + "  }\n"
        + "}\n";
    assertParseFails(doc, "cannot parse JSON: Expected ':' (line 5, column 40)");
  }

  @Test
  public void endOfInputIsDescribedByItsPositionWithoutThePath() throws Exception {
    assertParseFails("{\"flagValues\": {\"alice@example.com\": ",
        "cannot parse JSON: End of input (line 1, column 38)");
  }

  @Test
  public void malformedUnicodeEscapeIsDescribedWithoutTheCharactersAfterIt() throws Exception {
    assertParseFails("{\"flagValues\": {\"f1\": \"\\user@example.com\"}}",
        "cannot parse JSON: Malformed Unicode escape (line 1, column 26)");
  }

  @Test
  public void errorInAnotherFormIsDescribedWithoutItsMessage() {
    assertEquals("cannot parse JSON", JsonFlagFileParser.describe(new JsonSyntaxException("alice@example.com")));
  }

  private void assertParseFails(String doc, String expectedMessage) throws Exception {
    try {
      new JsonFlagFileParser().parse(new ByteArrayInputStream(doc.getBytes(StandardCharsets.UTF_8)));
      fail("expected a parse failure");
    } catch (FileDataException e) {
      assertEquals(expectedMessage, e.getMessage());
      assertNull(e.getCause());
    }
  }
}
