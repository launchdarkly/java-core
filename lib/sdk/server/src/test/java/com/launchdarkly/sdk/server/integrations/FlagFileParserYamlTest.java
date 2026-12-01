package com.launchdarkly.sdk.server.integrations;

import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.server.integrations.FileDataSourceParsing.FileDataException;
import com.launchdarkly.sdk.server.integrations.FileDataSourceParsing.YamlFlagFileParser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

@SuppressWarnings("javadoc")
public class FlagFileParserYamlTest extends FlagFileParserTestBase {
  public FlagFileParserYamlTest() {
    super(new YamlFlagFileParser(), ".yml");
  }

  // The message of a parse failure is logged, and the file data source also reports it in its status.
  // It names the problem and its position, and quotes no content of the file.

  @Test
  public void syntaxErrorIsDescribedByItsProblemAndPosition() throws Exception {
    String doc = "flags:\n"
        + "  flag:\n"
        + "    targets:\n"
        + "      - values: [alice@example.com, bob@example.com\n"
        + "        variation: 0\n";
    assertParseFails(doc, "unable to parse YAML: while parsing a flow sequence (line 4, column 17):"
        + " expected ',' or ']', but got : (line 5, column 18)");
  }

  @Test
  public void disallowedCharacterIsDescribedByItsCodePointAndPosition() throws Exception {
    assertParseFails("flagValues:\n  flag: \"alice@example.com\u0001\"\n",
        "unable to parse YAML: special characters are not allowed (code point 0x1 at position 38)");
  }

  @Test
  public void errorWithoutAPositionIsDescribedByItsMessage() throws Exception {
    StringBuilder doc = new StringBuilder("flagValues:\n  flag: ");
    for (int i = 0; i < 60; i++) {
      doc.append('[');
    }
    assertParseFails(doc.toString(), "unable to parse YAML: Nesting Depth exceeded max 50");
  }

  @Test
  public void valueThatDoesNotMatchItsTagIsDescribedWithoutTheValue() throws Exception {
    for (String value : new String[] { "!!int alice@example.com", "!!float alice@example.com",
        "!!timestamp alice@example.com", "!!binary alice@example.com", "!!set [alice@example.com]" }) {
      assertParseFails("flagValues:\n  flag: " + value + "\n",
          "unable to parse YAML: a value cannot be converted to the type that its tag names");
    }
  }

  private void assertParseFails(String doc, String expectedMessage) throws Exception {
    try {
      new YamlFlagFileParser().parse(new ByteArrayInputStream(doc.getBytes(StandardCharsets.UTF_8)));
      fail("expected a parse failure");
    } catch (FileDataException e) {
      assertEquals(expectedMessage, e.getMessage());
      assertNull(e.getCause());
    }
  }

  @Test(timeout = 60000)
  public void concurrentParsesEachReturnTheirOwnDocument() throws Exception {
    // Different files can be parsed at the same time, for example by two clients in one JVM, or by a
    // file data source and an override source. The SDK shares one parser between them.
    YamlFlagFileParser parser = new YamlFlagFileParser();
    int threads = 8;
    int parsesPerThread = 2000;
    ExecutorService pool = Executors.newFixedThreadPool(threads, runnable -> {
      Thread t = new Thread(runnable);
      t.setDaemon(true);
      return t;
    });
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Future<String>> outcomes = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        Map<String, LDValue> expected = new HashMap<>();
        StringBuilder doc = new StringBuilder("flagValues:\n");
        for (int i = 0; i < 20; i++) {
          String key = "thread" + t + "-flag" + i;
          expected.put(key, LDValue.of("value" + i));
          doc.append("  ").append(key).append(": value").append(i).append('\n');
        }
        byte[] bytes = doc.toString().getBytes(StandardCharsets.UTF_8);
        int thread = t;
        outcomes.add(pool.submit(() -> {
          go.await();
          for (int i = 0; i < parsesPerThread; i++) {
            Map<String, LDValue> values;
            try {
              values = parser.parse(new ByteArrayInputStream(bytes)).flagValues;
            } catch (Exception e) {
              return "parse " + i + " on thread " + thread + " threw " + e;
            }
            if (!expected.equals(values)) {
              return "parse " + i + " on thread " + thread + " returned " + values;
            }
          }
          return null;
        }));
      }
      go.countDown();
      for (Future<String> outcome : outcomes) {
        assertNull(outcome.get());
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
