package com.launchdarkly.sdk.internal.events;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.internal.events.EventSummarizer.EventSummary;

import java.util.List;

/**
 * Interface for event summarization strategies. Implementations can provide either
 * single-summary (aggregated) or per-context summary behavior.
 * <p>
 * Note that implementations are deliberately not thread-safe, as they should always
 * be called from EventProcessor's single message-processing thread.
 */
public interface EventSummarizerInterface {
  // Compatibility: this method stays abstract, and the overload with the override marker has a
  // default. A summarizer outside this library that implements only this method still compiles.
  // The Android SDK has such a summarizer.
  /**
   * Adds information about an evaluation that no override affected to the summary.
   *
   * @param timestamp    the millisecond timestamp
   * @param flagKey      the flag key
   * @param flagVersion  the flag version, or -1 if the flag is unknown
   * @param variation    the result variation, or -1 if none
   * @param value        the result value
   * @param defaultValue the application default value
   * @param context      the evaluation context
   */
  void summarizeEvent(
    long timestamp,
    String flagKey,
    int flagVersion,
    int variation,
    LDValue value,
    LDValue defaultValue,
    LDContext context
  );

  /**
   * Adds information about an evaluation to the summary.
   * <p>
   * Override-affected evaluations are counted separately from other evaluations of the same flag,
   * version, and variation, so the marker takes part in the counter key. An implementation that
   * does not override this method counts every evaluation as one that no override affected.
   * If the method without the marker calls this method, the implementation must also override
   * this method. If it does not, the two methods call each other and do not stop.
   *
   * @param timestamp        the millisecond timestamp
   * @param flagKey          the flag key
   * @param flagVersion      the flag version, or -1 if the flag is unknown
   * @param variation        the result variation, or -1 if none
   * @param value            the result value
   * @param defaultValue     the application default value
   * @param context          the evaluation context
   * @param overrideAffected true if an override affected the evaluation
   */
  default void summarizeEvent(
    long timestamp,
    String flagKey,
    int flagVersion,
    int variation,
    LDValue value,
    LDValue defaultValue,
    LDContext context,
    boolean overrideAffected
  ) {
    // Compatibility: a summarizer that implements only the method without the marker gets this
    // default. It counts the evaluation without the marker.
    summarizeEvent(timestamp, flagKey, flagVersion, variation, value, defaultValue, context);
  }

  /**
   * Gets all current summarized event data and resets the state to empty.
   *
   * @return list of summary states (may contain one or many summaries depending on implementation)
   */
  List<EventSummary> getSummariesAndReset();

  /**
   * Restores the summarizer state from a previous snapshot. This is used when a flush
   * operation fails, and we need to keep the summary data for the next attempt.
   *
   * @param previousSummaries the list of summaries to restore
   */
  void restoreTo(List<EventSummary> previousSummaries);

  /**
   * Returns true if there is no summary data.
   *
   * @return true if the state is empty
   */
  boolean isEmpty();

  /**
   * Clears all summary data.
   */
  void clear();
}
