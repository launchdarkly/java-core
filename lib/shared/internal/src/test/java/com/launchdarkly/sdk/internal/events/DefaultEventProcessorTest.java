package com.launchdarkly.sdk.internal.events;

import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.testhelpers.JsonTestValue;

import org.hamcrest.Matchers;
import org.junit.Test;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * These tests cover all of the basic DefaultEventProcessor behavior that is not covered by
 * DefaultEventProcessorOutputTest or DefaultEventProcessorDiagnosticTest.
 */
@SuppressWarnings("javadoc")
public class DefaultEventProcessorTest extends BaseEventTest {
  @SuppressWarnings("unchecked")
  @Test
  public void eventsAreFlushedAutomatically() throws Exception {
    MockEventSender es = new MockEventSender();
    long briefFlushInterval = 50;
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).flushIntervalMillis(briefFlushInterval))) {
      Event.Custom event1 = customEvent(user, "event1").build();
      Event.Custom event2 = customEvent(user, "event2").build();
      ep.sendEvent(event1);
      ep.sendEvent(event2);
      
      // getEventsFromLastRequest will block until the MockEventSender receives a payload - we expect
      // both events to be in one payload, but if some unusual delay happened in between the two
      // sendEvent calls, they might be in two
      List<JsonTestValue> payload1 = es.getEventsFromLastRequest();
      if (payload1.size() == 1) {
        assertThat(payload1, contains(isCustomEvent(event1, userJson)));
        assertThat(es.getEventsFromLastRequest(), contains(isCustomEvent(event2, userJson)));
      } else {
        assertThat(payload1, contains(isCustomEvent(event1, userJson), isCustomEvent(event2, userJson)));
      }
      
      Event.Custom event3 = customEvent(user, "event3").build();
      ep.sendEvent(event3);
      assertThat(es.getEventsFromLastRequest(), contains(isCustomEvent(event3, userJson)));
    }
    
    Event.Custom ce = customEvent(user, "eventkey").build();

    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(ce);
    }
    
    assertThat(es.getEventsFromLastRequest(), contains(
        isCustomEvent(ce, userJson)
    ));
  }
  
  @SuppressWarnings("unchecked")
  @Test
  public void eventsAreNotFlushedWhenNotConnected() throws Exception {
    MockEventSender es = new MockEventSender();
    long briefFlushInterval = 50;
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es)
        .flushIntervalMillis(briefFlushInterval)
        .initiallyOffline(true))) {
      Event.Custom event1 = customEvent(user, "event1").build();
      Event.Custom event2 = customEvent(user, "event2").build();
      ep.sendEvent(event1);
      ep.sendEvent(event2);
      
      es.expectNoRequests(200);
      
      ep.setOffline(false);
      
      List<JsonTestValue> payload1 = es.getEventsFromLastRequest();
      assertThat(payload1, contains(isCustomEvent(event1, userJson), isCustomEvent(event2, userJson)));
    }
  }

  @Test
  public void closingEventProcessorForcesSynchronousFlush() throws Exception {
    MockEventSender es = new MockEventSender();
    Event e = identifyEvent(user);
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(e);
    }
    
    assertThat(es.getEventsFromLastRequest(), contains(isIdentifyEvent(e, userJson)));
  }
  
  @Test
  public void nothingIsSentIfThereAreNoEvents() throws Exception {
    MockEventSender es = new MockEventSender();
    DefaultEventProcessor ep = makeEventProcessor(baseConfig(es));
    ep.close();
    
    assertEquals(0, es.receivedParams.size());
  }

  @Test
  public void contextKeysAreFlushedAutomatically() throws Exception {
    // This test sets the context key flush interval to a small value and verifies that the
    // context deduplicator receives a flush call.
    MockEventSender es = new MockEventSender();
    long briefContextFlushIntervalMillis = 60;
    Semaphore flushCalled = new Semaphore(0);
    EventContextDeduplicator contextDeduplicator = new EventContextDeduplicator() {
      @Override
      public Long getFlushInterval() {
        return briefContextFlushIntervalMillis;
      }

      @Override
      public boolean processContext(LDContext context) {
        return false;
      }

      @Override
      public void flush() {
        flushCalled.release();
      }
    };
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).contextDeduplicator(contextDeduplicator))) {
      boolean called = flushCalled.tryAcquire(briefContextFlushIntervalMillis * 2, TimeUnit.MILLISECONDS);
      assertTrue("expected context deduplicator flush method to be called, but it was not", called);
    }
  }
  
  @Test
  public void eventSenderIsClosedWithEventProcessor() throws Exception {
    MockEventSender es = new MockEventSender();
    assertThat(es.closed, is(false));
    DefaultEventProcessor ep = makeEventProcessor(baseConfig(es));
    ep.close();
    assertThat(es.closed, is(true));
  }

  @Test
  public void eventProcessorCatchesExceptionWhenClosingEventSender() throws Exception {
    MockEventSender es = new MockEventSender();
    es.fakeErrorOnClose = new IOException("sorry");
    assertThat(es.closed, is(false));
    DefaultEventProcessor ep = makeEventProcessor(baseConfig(es));
    ep.close();
    assertThat(es.closed, is(true));
  }
  
  @Test
  public void customBaseUriIsPassedToEventSenderForAnalyticsEvents() throws Exception {
    MockEventSender es = new MockEventSender();
    Event e = identifyEvent(user);
    URI uri = URI.create("fake-uri");

    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).eventsUri(uri))) {
      ep.sendEvent(e);
    }

    CapturedPayload p = es.awaitRequest();
    assertThat(p.eventsBaseUri, equalTo(uri));
  }
  
  @Test
  public void eventCapacityIsEnforced() throws Exception {
    int capacity = 10;
    MockEventSender es = new MockEventSender();
    EventsConfigurationBuilder config = baseConfig(es).capacity(capacity)
        .flushIntervalMillis(1000);
    // The flush interval setting is a failsafe in case we do get a queue overflow due to the tiny buffer size -
    // that might cause the special message that's generated by ep.flush() to be missed, so we just want to make
    // sure a flush will happen within a few seconds so getEventsFromLastRequest() won't time out.
    
    try (DefaultEventProcessor ep = makeEventProcessor(config)) {
      for (int i = 0; i < capacity + 2; i++) {
        ep.sendEvent(identifyEvent(user));
        
        // Using such a tiny buffer means there's also a tiny inbox queue, so we'll add a slight
        // delay to keep EventDispatcher from being overwhelmed
        Thread.sleep(10);
      }
      ep.flushAsync();
      assertThat(es.getEventsFromLastRequest(), Matchers.iterableWithSize(capacity));
    }
  }

  @Test
  public void eventCapacityDoesNotPreventSummaryEventFromBeingSent() throws Exception {
    int capacity = 10;
    MockEventSender es = new MockEventSender();
    EventsConfigurationBuilder config = baseConfig(es).capacity(capacity)
        .flushIntervalMillis(1000);
    // The flush interval setting is a failsafe in case we do get a queue overflow due to the tiny buffer size -
    // that might cause the special message that's generated by ep.flush() to be missed, so we just want to make
    // sure a flush will happen within a few seconds so getEventsFromLastRequest() won't time out.

    try (DefaultEventProcessor ep = makeEventProcessor(config)) {
      Event.FeatureRequest fe = featureEvent(user, "flagkey").build();
      ep.sendEvent(fe);
     
      for (int i = 0; i < capacity; i++) {
        Event.Custom ce = customEvent(user, "event-key").build();
        ep.sendEvent(ce);
        
        // Using such a tiny buffer means there's also a tiny inbox queue, so we'll add a slight
        // delay to keep EventDispatcher from being overwhelmed
        Thread.sleep(10);
      }
      
      ep.flushAsync();
      List<JsonTestValue> eventsReceived = es.getEventsFromLastRequest(); 
      
      assertThat(eventsReceived, Matchers.iterableWithSize(capacity + 1));
      assertThat(eventsReceived.get(capacity), isSummaryEvent());
    }
  }
  
  @Test
  public void eventsAreNotSentWhileDeliveryIsCoolingDownAfterUnexpectedError() throws Exception {
    // Delivery suppression after an unexpected error is a bounded cooldown window, not a
    // permanent stop; the window-crossing behavior is covered in DefaultEventProcessorCooldownTest.
    MockEventSender es = new MockEventSender();
    es.result = EventSender.Result.unexpectedFailure();

    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      es.awaitRequest();
      ep.waitUntilInactive(); // the failure result has now been handled

      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      es.expectNoRequests(100);
    }
  }

  @Test
  public void noMoreEventsAreProcessedAfterClosingEventProcessor() throws Exception {
    MockEventSender es = new MockEventSender();
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.close();
      
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      
      es.expectNoRequests(100);
    }
  }

  @Test
  public void uncheckedExceptionFromEventSenderDoesNotStopWorkerThread() throws Exception {
    MockEventSender es = new MockEventSender();
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      es.fakeError = new RuntimeException("sorry");
      
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      es.awaitRequest();
      // MockEventSender now throws an unchecked exception up to EventProcessor's flush worker -
      // verify that a subsequent flush still works
      
      es.fakeError = null;
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      es.awaitRequest();
    }
  }

  @Test(timeout = 15000)
  public void errorFromEventSenderDoesNotWedgeClose() throws Exception {
    // An Error (not an Exception) thrown by the sender must not kill the flush worker. The
    // processor is given a single worker, as on Android: if that worker were lost, a later flush
    // (including the one close() performs) would have nobody to drain it, and close() would wait
    // on it forever in waitUntilAllFlushWorkersInactive.
    AtomicInteger analyticsCalls = new AtomicInteger(0);
    CountDownLatch firstAttempted = new CountDownLatch(1);
    CountDownLatch secondDelivery = new CountDownLatch(1);
    EventSender throwingSender = new EventSender() {
      @Override
      public Result sendAnalyticsEvents(byte[] data, int eventCount, URI eventsBaseUri) {
        if (analyticsCalls.getAndIncrement() == 0) {
          firstAttempted.countDown(); // the worker has taken the payload; the queue is now empty
          throw new AssertionError("boom"); // an Error, which Exception-only catches would miss
        }
        secondDelivery.countDown();
        return Result.success(null);
      }

      @Override
      public Result sendDiagnosticEvent(byte[] data, URI eventsBaseUri) {
        return Result.success(null);
      }

      @Override
      public void close() throws IOException {}
    };

    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(throwingSender).eventSendingThreadPoolSize(1))) {
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync(); // the sole worker throws an Error delivering this
      // Wait until that payload has been taken and thrown on before the second flush, so the
      // single-slot payload queue cannot cancel the second flush as a still-busy one.
      assertTrue("the first delivery was never attempted", firstAttempted.await(5, TimeUnit.SECONDS));

      // If that Error had ended the worker, this second delivery would never happen.
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      assertTrue("the single flush worker did not survive the Error",
          secondDelivery.await(5, TimeUnit.SECONDS));
    } // close() here would block forever if the worker had been lost
  }

  @SuppressWarnings("unchecked")
  @Test
  public void eventsAreKeptInBufferIfAllFlushWorkersAreBusy() throws Exception {
    // Note that in the current implementation, although the intention was that we would cancel a flush
    // if there's not an available flush worker, instead what happens is that we will queue *one* flush
    // in that case, and then cancel the *next* flush if the workers are still busy. This is because we
    // used a BlockingQueue with a size of 1, rather than a SynchronousQueue. The test below verifies
    // the current behavior.
    
    int numWorkers = 5; // must equal EventDispatcher.MAX_FLUSH_THREADS
    LDContext testUser1 = LDContext.create("me");
    LDValue testUserJson1 = LDValue.buildObject().put("kind", "user").put("key", "me").build();
    LDContext testUser2 = LDContext.create("you");
    LDValue testUserJson2 = LDValue.buildObject().put("kind", "user").put("key", "you").build();
    LDContext testUser3 = LDContext.create("everyone we know");
    LDValue testUserJson3 = LDValue.buildObject().put("kind", "user").put("key", "everyone we know").build();
    
    Object sendersWaitOnThis = new Object();
    CountDownLatch sendersSignalThisWhenWaiting = new CountDownLatch(numWorkers);
    MockEventSender es = new MockEventSender();
    es.waitSignal = sendersWaitOnThis;
    es.receivedCounter = sendersSignalThisWhenWaiting;
    
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      for (int i = 0; i < 5; i++) {
        ep.sendEvent(identifyEvent(user));
        ep.flushAsync();
        es.awaitRequest(); // we don't need to see this payload, just throw it away
      }
      
      // When our CountDownLatch reaches zero, it means all of the worker threads are blocked in MockEventSender
      sendersSignalThisWhenWaiting.await();
      es.waitSignal = null;
      es.receivedCounter = null;
      
      // Now, put an event in the buffer and try to flush again. In the current implementation (see
      // above) this payload gets queued in a holding area, and will be flushed after a worker
      // becomes free.
      Event.Identify event1 = identifyEvent(testUser1);
      ep.sendEvent(event1);
      ep.flushAsync();
      
      // Do an additional flush with another event. This time, the event processor should see that there's
      // no space available and simply ignore the flush request. There's no way to verify programmatically
      // that this has happened, so just give it a short delay.
      Event.Identify event2 = identifyEvent(testUser2);
      ep.sendEvent(event2);
      ep.flushAsync();
      Thread.sleep(100);
      
      // Enqueue a third event. The current payload should now be event2 + event3.
      Event.Identify event3 = identifyEvent(testUser3);
      ep.sendEvent(event3);
      
      // Now allow the workers to unblock
      synchronized (sendersWaitOnThis) {
        sendersWaitOnThis.notifyAll();
      }
      
      // The first unblocked worker should pick up the queued payload with event1.
      assertThat(es.getEventsFromLastRequest(), contains(isIdentifyEvent(event1, testUserJson1)));

      // Now a flush should succeed and send the current payload.
      ep.flushAsync();
      assertThat(es.getEventsFromLastRequest(), contains(
          isIdentifyEvent(event2, testUserJson2),
          isIdentifyEvent(event3, testUserJson3)));
    }
  }

  // An event sender that blocks each delivery until the test releases it.
  private static final class GatedEventSender implements EventSender {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicInteger delivered = new AtomicInteger();

    @Override
    public Result sendAnalyticsEvents(byte[] data, int eventCount, URI eventsBaseUri) {
      entered.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {}
      delivered.incrementAndGet();
      return Result.success(null);
    }

    @Override
    public Result sendDiagnosticEvent(byte[] data, URI eventsBaseUri) {
      return Result.success(null);
    }

    @Override
    public void close() throws IOException {
      release.countDown();
    }
  }

  @Test
  public void flushBlockingWithTimeoutWaitsForDelivery() throws Exception {
    GatedEventSender es = new GatedEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      new Thread(() -> {
        try {
          es.entered.await();
          Thread.sleep(100);
        } catch (InterruptedException e) {}
        es.release.countDown();
      }).start();
      assertTrue(ep.flushBlocking(5000));
      assertEquals(1, es.delivered.get()); // the delivery had finished when flushBlocking returned
    }
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseIfDeliveryDoesNotFinishInTime() throws Exception {
    GatedEventSender es = new GatedEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      assertFalse(ep.flushBlocking(100));
      assertTrue(es.entered.await(5, TimeUnit.SECONDS)); // the delivery started but was still going
      assertEquals(0, es.delivered.get());
      es.release.countDown();
    }
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseIfEarlierDeliveryDoesNotFinishInTime() throws Exception {
    GatedEventSender es = new GatedEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      assertTrue(es.entered.await(5, TimeUnit.SECONDS));
      ep.sendEvent(identifyEvent(user));
      assertFalse(ep.flushBlocking(50)); // still waiting for the first delivery
      es.release.countDown();
      assertTrue(ep.flushBlocking(5000)); // now the second batch goes too
      assertEquals(2, es.delivered.get());
    }
  }

  @Test
  public void flushBlockingWithTimeoutSucceedsWithNothingToSend() throws Exception {
    MockEventSender es = new MockEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      assertTrue(ep.flushBlocking(5000));
      es.expectNoRequests(50);
    }
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseWhenOffline() throws Exception {
    MockEventSender es = new MockEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).initiallyOffline(true))) {
      ep.sendEvent(identifyEvent(user));
      long start = System.nanoTime();
      assertFalse(ep.flushBlocking(5000));
      // It reports the events as unsent straight away rather than waiting out the timeout.
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2500);
      es.expectNoRequests(50);
    }
  }

  @Test
  public void flushBlockingWithTimeoutFlushesAgainWhenAllWorkersWereBusy() throws Exception {
    GatedEventSender es = new GatedEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).eventSendingThreadPoolSize(1))) {
      // The only worker is stuck on the first batch, and the second batch fills the payload queue.
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      assertTrue(es.entered.await(5, TimeUnit.SECONDS));
      ep.sendEvent(identifyEvent(user));
      ep.flushBlocking(); // returns once the second batch is in the payload queue
      // So the timed flush of this third batch finds every worker busy and has to try again.
      ep.sendEvent(identifyEvent(user));
      FutureTask<Boolean> flush = new FutureTask<>(() -> ep.flushBlocking(5000));
      new Thread(flush).start();
      Thread.sleep(100);
      assertFalse(flush.isDone()); // waiting for the busy worker, not reporting success
      es.release.countDown();
      assertTrue(flush.get(5, TimeUnit.SECONDS));
      assertEquals(3, es.delivered.get()); // the third batch was delivered too
    }
  }

  @Test
  public void flushBlockingWithTimeoutFlushesAgainAsSoonAsOneBusyWorkerFinishes() throws Exception {
    // The first send blocks until slow is released, and every later one until fast is released.
    CountDownLatch slow = new CountDownLatch(1);
    CountDownLatch fast = new CountDownLatch(1);
    CountDownLatch firstEntered = new CountDownLatch(1);
    CountDownLatch secondEntered = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger delivered = new AtomicInteger();
    EventSender es = new EventSender() {
      public Result sendAnalyticsEvents(byte[] data, int eventCount, URI eventsBaseUri) {
        int call = calls.incrementAndGet();
        (call == 1 ? firstEntered : secondEntered).countDown();
        try {
          (call == 1 ? slow : fast).await();
        } catch (InterruptedException e) {}
        delivered.incrementAndGet();
        return Result.success(null);
      }
      public Result sendDiagnosticEvent(byte[] data, URI eventsBaseUri) {
        return Result.success(null);
      }
      public void close() {
        slow.countDown();
        fast.countDown();
      }
    };
    // close() waits for the workers before it closes the sender, so a failed assertion must not
    // leave a send blocked.
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).eventSendingThreadPoolSize(2))) {
      try {
        // Both workers are stuck, one on each of the first two batches, and the third batch fills the
        // payload queue.
        ep.sendEvent(identifyEvent(user));
        ep.flushAsync();
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
        ep.sendEvent(identifyEvent(user));
        ep.flushAsync();
        assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
        ep.sendEvent(identifyEvent(user));
        ep.flushBlocking(); // returns once the third batch is in the payload queue
        // So the timed flush of this fourth batch finds every worker busy and has to try again.
        ep.sendEvent(identifyEvent(user));
        FutureTask<Boolean> flush = new FutureTask<>(() -> ep.flushBlocking(5000));
        new Thread(flush).start();
        Thread.sleep(100);
        assertFalse(flush.isDone());
        // One worker finishes and drains the queue while the other is still stuck. The fourth batch
        // must go out now, not only after the slow send finishes too.
        fast.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delivered.get() < 3 && System.nanoTime() < deadline) {
          Thread.sleep(10);
        }
        assertEquals(3, delivered.get());
        assertFalse(flush.isDone()); // still waiting for the slow send
        slow.countDown();
        assertTrue(flush.get(5, TimeUnit.SECONDS));
        assertEquals(4, delivered.get());
      } finally {
        slow.countDown();
        fast.countDown();
      }
    }
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseAfterClose() throws Exception {
    MockEventSender es = new MockEventSender();
    DefaultEventProcessor ep = makeEventProcessor(baseConfig(es));
    ep.close();
    assertFalse(ep.flushBlocking(1000));
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseWhenTheServiceRefusesTheEvents() throws Exception {
    MockEventSender es = new MockEventSender();
    es.result = EventSender.Result.failure();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      assertFalse(ep.flushBlocking(5000));
      es.awaitAnalytics();
      // That loss was told to the call it happened to, so the next call is not told of it again.
      es.result = EventSender.Result.success(null);
      assertTrue(ep.flushBlocking(5000));
    }
  }

  @Test
  public void flushBlockingWithTimeoutIsToldOfALossOnADeliveryNobodyWaitedFor() throws Exception {
    MockEventSender es = new MockEventSender();
    es.result = EventSender.Result.failure();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      ep.flushAsync();
      es.awaitAnalytics();
      ep.waitUntilInactive();
      es.result = EventSender.Result.success(null);
      // Nothing is left to send, but events recorded before this call were lost.
      assertFalse(ep.flushBlocking(5000));
      // Each loss is told once.
      assertTrue(ep.flushBlocking(5000));
    }
  }

  @Test
  public void flushBlockingWithTimeoutIsNotToldOfALossAfterItReturned() throws Exception {
    MockEventSender es = new MockEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      assertTrue(ep.flushBlocking(5000));
      es.awaitAnalytics();
      // A later loss is for the next call.
      es.result = EventSender.Result.failure();
      ep.sendEvent(identifyEvent(user));
      assertFalse(ep.flushBlocking(5000));
    }
  }

  @Test
  public void flushBlockingWithTimeoutReturnsFalseWhenGoingOfflineWhileItWaits() throws Exception {
    GatedEventSender es = new GatedEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).eventSendingThreadPoolSize(1))) {
      try {
        // The only worker is stuck on the first batch, and the second batch fills the payload queue,
        // so the third batch stays in the buffer.
        ep.sendEvent(identifyEvent(user));
        ep.flushAsync();
        assertTrue(es.entered.await(5, TimeUnit.SECONDS));
        ep.sendEvent(identifyEvent(user));
        ep.flushBlocking();
        ep.sendEvent(identifyEvent(user));
        FutureTask<Boolean> flush = new FutureTask<>(() -> ep.flushBlocking(10000));
        new Thread(flush).start();
        Thread.sleep(100);
        assertFalse(flush.isDone());
        ep.setOffline(true);
        // The third batch can't be sent now, so the call is answered without waiting out its timeout,
        // once the deliveries it was also waiting for have finished.
        es.release.countDown();
        assertFalse(flush.get(5, TimeUnit.SECONDS));
      } finally {
        es.release.countDown();
      }
    }
  }

  @Test
  public void flushBlockingWithTheLongestTimeoutStillWaits() throws Exception {
    MockEventSender es = new MockEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es))) {
      ep.sendEvent(identifyEvent(user));
      // The timeout must not overflow into one that has already passed.
      assertTrue(ep.flushBlocking(Long.MAX_VALUE));
      es.awaitAnalytics();
    }
  }

  @Test
  public void flushBlockingWithTimeoutsFromManyThreadsAreAllAnswered() throws Exception {
    MockEventSender es = new MockEventSender();
    try (DefaultEventProcessor ep = makeEventProcessor(baseConfig(es).eventSendingThreadPoolSize(2))) {
      int threads = 8;
      List<FutureTask<Boolean>> flushes = new java.util.ArrayList<>();
      for (int i = 0; i < threads; i++) {
        FutureTask<Boolean> flush = new FutureTask<>(() -> {
          for (int j = 0; j < 20; j++) {
            ep.sendEvent(identifyEvent(user));
            if (!ep.flushBlocking(5000)) {
              return false;
            }
          }
          return true;
        });
        flushes.add(flush);
        new Thread(flush).start();
      }
      for (FutureTask<Boolean> flush : flushes) {
        assertTrue(flush.get(30, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  public void flushBlockingWithTimeoutsRacingCloseAreAllAnswered() throws Exception {
    // Calls that pass the closed check while close() runs must still be answered, even with no timeout
    // to fall back on.
    for (int round = 0; round < 20; round++) {
      MockEventSender es = new MockEventSender();
      DefaultEventProcessor ep = makeEventProcessor(baseConfig(es));
      List<FutureTask<Boolean>> flushes = new java.util.ArrayList<>();
      CountDownLatch started = new CountDownLatch(4);
      for (int i = 0; i < 4; i++) {
        FutureTask<Boolean> flush = new FutureTask<>(() -> {
          started.countDown();
          boolean any = false;
          for (int j = 0; j < 200; j++) {
            any |= ep.flushBlocking(Long.MAX_VALUE);
          }
          return any;
        });
        flushes.add(flush);
        new Thread(flush).start();
      }
      started.await();
      ep.close();
      for (FutureTask<Boolean> flush : flushes) {
        flush.get(10, TimeUnit.SECONDS); // throws TimeoutException if a call was stranded
      }
    }
  }

  @Test
  public void raiseToKeepsTheLargerValueAndReturnsThePreviousOne() {
    java.util.concurrent.atomic.AtomicLong value = new java.util.concurrent.atomic.AtomicLong(5);
    assertEquals(5, DefaultEventProcessor.raiseTo(value, 3));
    assertEquals(5, value.get());
    assertEquals(5, DefaultEventProcessor.raiseTo(value, 9));
    assertEquals(9, value.get());
  }
}
