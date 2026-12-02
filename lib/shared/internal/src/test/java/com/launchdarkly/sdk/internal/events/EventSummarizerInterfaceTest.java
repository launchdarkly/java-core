package com.launchdarkly.sdk.internal.events;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.internal.events.EventSummarizer.EventSummary;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class EventSummarizerInterfaceTest {
  // Implements only the method without the override marker, as a summarizer outside this library can.
  private static final class SummarizerWithoutMarker implements EventSummarizerInterface {
    final List<String> flagKeys = new ArrayList<>();

    @Override
    public void summarizeEvent(long timestamp, String flagKey, int flagVersion, int variation, LDValue value,
        LDValue defaultValue, LDContext context) {
      flagKeys.add(flagKey);
    }

    @Override
    public List<EventSummary> getSummariesAndReset() {
      return Collections.emptyList();
    }

    @Override
    public void restoreTo(List<EventSummary> previousSummaries) {
    }

    @Override
    public boolean isEmpty() {
      return flagKeys.isEmpty();
    }

    @Override
    public void clear() {
      flagKeys.clear();
    }
  }

  @Test
  public void summarizerWithoutTheMarkerMethodCountsAMarkedEvaluation() {
    SummarizerWithoutMarker summarizer = new SummarizerWithoutMarker();

    summarizer.summarizeEvent(1000, "flag1", 11, 1, LDValue.of("value1"), LDValue.of("default1"),
        LDContext.create("user-key"), true);

    assertEquals(Collections.singletonList("flag1"), summarizer.flagKeys);
  }
}
