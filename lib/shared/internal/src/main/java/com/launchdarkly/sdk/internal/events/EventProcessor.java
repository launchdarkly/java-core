package com.launchdarkly.sdk.internal.events;

/**
 * Interface describing the {@link DefaultEventProcessor} methods. There will normally only ever
 * be one implementation of this, but having an interface allows for mocking in tests.
 */
public interface EventProcessor {
  /**
   * Enqueues an event.
   * 
   * @param e the input data
   */
  void sendEvent(Event e);
  
  /**
   * Schedules an asynchronous flush.
   */
  void flushAsync();
  
  /**
   * Flushes and blocks until the flush is done.
   */
  void flushBlocking();

  /**
   * Flushes and blocks until the events buffered before this call have been delivered, or until the
   * timeout elapses. Unlike {@link #flushBlocking()}, which returns once the flush has been handed to
   * a delivery thread, this waits for the delivery of those events to finish, so it suits an
   * application that is about to exit.
   * <p>
   * It returns true only if those events were delivered, or there were none to deliver. It returns
   * false if the timeout elapsed first, if the event processor is offline or closed, if the service
   * did not accept a batch carrying those events, or if events recorded since the last call that
   * returned were lost on the way: a batch rejected, not sent because of a network error, or
   * discarded because event delivery is cooling down. Each such loss makes one call return false,
   * the first to finish waiting after it. Events dropped because the event buffer was full are not
   * counted as lost.
   * <p>
   * A false result from the timeout does not mean the events were not sent: their delivery carries
   * on, so a caller that sends them again on false can cause duplicates.
   *
   * @param timeoutMillis the longest time to wait, in milliseconds; zero or less means don't wait
   * @return true if the events were delivered in time, false otherwise
   */
  boolean flushBlocking(long timeoutMillis);

  /**
   * Tells the event processor whether we should be in background mode. This is only applicable in the client-side
   * (Android) SDK. In background mode, events mostly work the same but we do not send any periodic diagnostic events.
   * 
   * @param inBackground true if we should be in background mode
   */
  void setInBackground(boolean inBackground);
  
  /**
   * Tells the event processor whether we should be in background mode. This is only applicable in the client-side
   * (Android) SDK; in the server-side Java SDK, offline mode does not change dynamically and so we don't even
   * bother to create an event processor if we're offline. In offline mode, events are enqueued but never flushed,
   * and diagnostic events are not sent.
   * 
   * @param offline true if we should be in offline mode
   */
  void setOffline(boolean offline);
}
