package com.launchdarkly.sdk.internal.events;

import com.google.gson.Gson;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogValues;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.internal.events.EventSummarizer.EventSummary;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The internal component that processes and delivers analytics events.
 * <p>
 * This component is not visible to application code; the SDKs may choose to expose an
 * interface for customizing event behavior, but if so, their default implementations of
 * the interface will delegate to this component rather than this component implementing
 * the interface itself. This allows us to make changes as needed to the internal interface
 * and event parameters without disrupting application code, and also to provide internal
 * features that may not be relevant to some SDKs.
 * 
 * The current implementation is really three components. DefaultEventProcessor is a simple
 * facade that accepts event parameters (from SDK activity that might be happening on many
 * threads) and pushes the events onto a queue. The queue is consumed by a single-threaded
 * task run by EventDispatcher, which performs any necessary processing such as
 * incrementing summary counters. When events are ready to deliver, it uses an
 * implementation of EventSender (normally DefaultEventSender) to deliver the JSON data.
 */
public final class DefaultEventProcessor implements Closeable, EventProcessor {
  private static final int INITIAL_OUTPUT_BUFFER_SIZE = 2000;

  private static final Gson gson = new Gson();
  
  private final EventsConfiguration eventsConfig;
  private final BlockingQueue<EventProcessorMessage> inbox;
  private final ScheduledExecutorService scheduler;
  private final AtomicBoolean offline;
  private final AtomicBoolean inBackground;
  private final AtomicBoolean diagnosticInitSent = new AtomicBoolean(false);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Object stateLock = new Object();
  private ScheduledFuture<?> eventFlushTask;
  private ScheduledFuture<?> contextKeysFlushTask;
  private ScheduledFuture<?> periodicDiagnosticEventTask;
  private volatile boolean inputCapacityExceeded = false;
  private final LDLogger logger;
  private final EventDispatcher dispatcher;
  // Guards posting a flushBlocking(long) message against close() draining the inbox, so no call
  // posts one that nothing will answer.
  private final Object waiterPostLock = new Object();
  private boolean dispatcherStopped = false; // guarded by waiterPostLock

  /**
   * Creates an instance.
   * 
   * @param eventsConfig the events configuration
   * @param sharedExecutor used for scheduling repeating tasks
   * @param threadPriority worker thread priority
   * @param logger the logger
   */
  public DefaultEventProcessor(
      EventsConfiguration eventsConfig,
      ScheduledExecutorService sharedExecutor,
      int threadPriority,
      LDLogger logger
      ) {
    this.eventsConfig = eventsConfig;
    inbox = new ArrayBlockingQueue<>(eventsConfig.capacity);
    
    scheduler = sharedExecutor;
    this.logger = logger;

    inBackground = new AtomicBoolean(eventsConfig.initiallyInBackground);
    offline = new AtomicBoolean(eventsConfig.initiallyOffline);
    
    dispatcher = new EventDispatcher(
        eventsConfig,
        sharedExecutor,
        threadPriority,
        inbox,
        inBackground,
        offline,
        closed,
        logger
        );
    // We communicate with the dispatcher through the inbox queue. The reference is kept only so that
    // flushBlocking(long) can read and claim its count of lost deliveries.

    // Decide whether to start scheduled tasks that depend on the background/offline state.
    updateScheduledTasks(eventsConfig.initiallyInBackground, eventsConfig.initiallyOffline);
    
    // The context keys flush task should always be scheduled, if a contextDeduplicator exists.
    if (eventsConfig.contextDeduplicator != null && eventsConfig.contextDeduplicator.getFlushInterval() != null) {
      contextKeysFlushTask = enableOrDisableTask(true, null,
          eventsConfig.contextDeduplicator.getFlushInterval().longValue(), MessageType.FLUSH_USERS);
    }
  }

  @Override
  public void sendEvent(Event e) {
    if (!closed.get()) {
      postMessageAsync(MessageType.EVENT, e);
    }
  }

  @Override
  public void flushAsync() {
    if (!closed.get()) {
      postMessageAsync(MessageType.FLUSH, null);
    }
  }

  @Override
  public void flushBlocking() {
    if (!closed.get()) {
      postMessageAndWait(MessageType.FLUSH, null);
    }
  }

  @Override
  public boolean flushBlocking(long timeoutMillis) {
    long startNanos = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
    FlushWaiter waiter = new FlushWaiter();
    // Posting under this lock means close() either drains this message and answers it, or has
    // already drained the inbox, in which case this call sees that and posts nothing.
    synchronized (waiterPostLock) {
      if (closed.get() || dispatcherStopped) {
        return false;
      }
      if (!postToChannel(new EventProcessorMessage(MessageType.FLUSH, waiter))) {
        return false; // COVERAGE: the inbox being full can't be caused reliably in tests
      }
    }
    if (!waiter.await(startNanos, timeoutNanos)) {
      return false;
    }
    // Every loss counted before the dispatcher took up this call, or by a delivery this call waited
    // for, is now told, to this call unless another call has already claimed it.
    long coveredMark = waiter.lossMarkAtStart();
    long claimedBefore = raiseTo(dispatcher.claimedLostDeliveries,
        Math.max(coveredMark, waiter.lastLossMark()));
    return !waiter.failed() && claimedBefore >= coveredMark;
  }

  // Raises the value to at least the given one, and returns the value it had before. This is a loop
  // rather than getAndAccumulate, which Android has only from API level 24.
  static long raiseTo(AtomicLong value, long atLeast) {
    while (true) {
      long current = value.get();
      if (current >= atLeast || value.compareAndSet(current, atLeast)) {
        return current;
      }
    }
  }

  @Override
  public void setInBackground(boolean inBackground) {
    synchronized (stateLock) {
      if (this.inBackground.getAndSet(inBackground) == inBackground) {
        // value was unchanged - nothing to do
        return;
      }
      updateScheduledTasks(inBackground, offline.get());
    }
  }
  
  @Override
  public void setOffline(boolean offline) {
    synchronized (stateLock) {
      if (this.offline.getAndSet(offline) == offline) {
        // value was unchanged - nothing to do
        return;
      }
      updateScheduledTasks(inBackground.get(), offline);
      if (offline && !closed.get()) {
        // A flush while offline sends nothing, but it answers any flushBlocking(long) call still
        // waiting for buffered events, which can't now be delivered.
        postMessageAsync(MessageType.FLUSH, null);
      }
    }
  }
  
  public void close() throws IOException {
    if (closed.compareAndSet(false, true)) {
      synchronized (stateLock) {
        eventFlushTask = enableOrDisableTask(false, eventFlushTask, 0, null);
        contextKeysFlushTask = enableOrDisableTask(false, contextKeysFlushTask, 0, null);
        periodicDiagnosticEventTask = enableOrDisableTask(false, periodicDiagnosticEventTask, 0, null);
      }
      postMessageAsync(MessageType.FLUSH, null);
      // SHUTDOWN waits for room in the inbox rather than being dropped when it is full, so the
      // dispatcher always shuts down and answers any flushBlocking(long) call still waiting on it.
      EventProcessorMessage shutdown = new EventProcessorMessage(MessageType.SHUTDOWN, null, true);
      putUninterruptibly(shutdown);
      shutdown.waitForCompletion();
      // A flushBlocking(long) call that passed its closed check before close() began may have posted
      // its message behind SHUTDOWN, where the dispatcher will never see it. Answer it here.
      List<EventProcessorMessage> leftOver = new ArrayList<>();
      synchronized (waiterPostLock) {
        dispatcherStopped = true;
        inbox.drainTo(leftOver);
      }
      for (EventProcessorMessage message : leftOver) {
        if (message.waiter != null) {
          message.waiter.partFailed(); // COVERAGE: this race can't be caused reliably in tests
        }
        message.completed();
      }
    }
  }

  void updateScheduledTasks(boolean inBackground, boolean offline) {
    // The event flush task should be scheduled unless we're offline.
    eventFlushTask = enableOrDisableTask(
        !offline,
        eventFlushTask,
        eventsConfig.flushIntervalMillis,
        MessageType.FLUSH
        );
    
    // The periodic diagnostic event task should be scheduled unless we're offline or in the background
    // or there is no diagnostic store.
    periodicDiagnosticEventTask = enableOrDisableTask(
        !offline && !inBackground && eventsConfig.diagnosticStore != null,
        periodicDiagnosticEventTask,
        eventsConfig.diagnosticRecordingIntervalMillis,
        MessageType.DIAGNOSTIC_STATS
        );
    
    if (!inBackground && !offline && !diagnosticInitSent.get() && eventsConfig.diagnosticStore != null) {
      // Trigger a diagnostic init event if we never had the chance to send one before
      postMessageAsync(MessageType.DIAGNOSTIC_INIT, null);
    }
  }
  
  ScheduledFuture<?> enableOrDisableTask(
      boolean shouldEnable,
      ScheduledFuture<?> currentTask,
      long intervalMillis,
      MessageType messageType
      ) {
    if (shouldEnable) {
      if (currentTask != null) {
        return currentTask;
      }
      ScheduledFuture<?> task = this.scheduler.scheduleAtFixedRate(
          postMessageRunnable(messageType, null),
          intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
      return task;
    } else {
      if (currentTask != null) {
        currentTask.cancel(false);
      }
      return null;
    }
  }
  
  void waitUntilInactive() throws IOException { // visible for testing
    postMessageAndWait(MessageType.SYNC, null);
  }

  void postDiagnostic() { // visible for testing
    postMessageAsync(MessageType.DIAGNOSTIC_STATS, null);
  }

  private void postMessageAsync(MessageType type, Event event) {
    postToChannel(new EventProcessorMessage(type, event, false));
  }

  private void postMessageAndWait(MessageType type, Event event) {
    EventProcessorMessage message = new EventProcessorMessage(type, event, true);
    if (postToChannel(message)) {
      // COVERAGE: There is no way to reliably cause this to fail in tests
      message.waitForCompletion();
    }
  }

  // Waits for room in the inbox. If the thread is interrupted, it keeps waiting and restores the
  // interrupt afterward.
  private void putUninterruptibly(EventProcessorMessage message) {
    boolean interrupted = false;
    while (true) {
      try {
        inbox.put(message);
        break;
      } catch (InterruptedException e) { // COVERAGE: there is no way to make this happen from test code.
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private Runnable postMessageRunnable(final MessageType messageType, final Event event) {
    return new Runnable() {
      public void run() {
        postMessageAsync(messageType, event);
      }
    };
  }
  
  private boolean postToChannel(EventProcessorMessage message) {
    if (inbox.offer(message)) {
      return true;
    }
    // If the inbox is full, it means the EventDispatcher thread is seriously backed up with not-yet-processed
    // events. This is unlikely, but if it happens, it means the application is probably doing a ton of flag
    // evaluations across many threads-- so if we wait for a space in the inbox, we risk a very serious slowdown
    // of the app. To avoid that, we'll just drop the event. The log warning about this will only be shown once.
    boolean alreadyLogged = inputCapacityExceeded; // possible race between this and the next line, but it's of no real consequence - we'd just get an extra log line
    inputCapacityExceeded = true;
    // COVERAGE: There is no way to reliably cause this condition in tests
    if (!alreadyLogged) {
      logger.warn("Events are being produced faster than they can be processed; some events will be dropped");
    }
    return false;
  }

  private static enum MessageType {
    EVENT,
    FLUSH,
    FLUSH_USERS,
    DIAGNOSTIC_INIT,
    DIAGNOSTIC_STATS,
    SYNC,
    SHUTDOWN
  }

  private static final class EventProcessorMessage {
    private final MessageType type;
    private final Event event;
    private final Semaphore reply;
    // For a FLUSH posted by flushBlocking(long), the waiter that the dispatcher carries into the
    // pipeline. It is answered by the deliveries, not by completed().
    private final FlushWaiter waiter;

    private EventProcessorMessage(MessageType type, Event event, boolean sync) {
      this.type = type;
      this.event = event;
      reply = sync ? new Semaphore(0) : null;
      waiter = null;
    }

    private EventProcessorMessage(MessageType type, FlushWaiter waiter) {
      this.type = type;
      this.event = null;
      reply = null;
      this.waiter = waiter;
    }

    void completed() {
      if (reply != null) {
        reply.release();
      }
    }

    void waitForCompletion() {
      if (reply == null) { // COVERAGE: there is no way to make this happen from test code
        return;
      }
      while (true) {
        try {
          reply.acquire();
          return;
        }
        catch (InterruptedException ex) { // COVERAGE: there is no way to make this happen from test code.
        }
      }
    }

// intentionally commented out so this doesn't affect coverage reports when we're not debugging
//    @Override
//    public String toString() { // for debugging only
//      return ((event == null) ? type.toString() : (type + ": " + event.getClass().getSimpleName())) +
//          (reply == null ? "" : " (sync)");
//    }
  }

  /**
   * Follows one flushBlocking(long) call through the event pipeline. It is made of parts: one for the
   * events the call covers that are still in the dispatcher's buffer, and one for each delivery that
   * carries any of them. The call is answered when every part is done. The buffer part passes to the
   * delivery that takes those events, so it stays open while a flush is skipped because every worker
   * is busy, and the next flush carries it on.
   */
  static final class FlushWaiter {
    private final AtomicInteger parts = new AtomicInteger(1); // the buffer part
    private final AtomicLong lastLossMark = new AtomicLong(0);
    private final Semaphore done = new Semaphore(0);
    // Written before a part is marked done; the release of done publishes it to the waiting thread.
    private volatile boolean failed;
    // The count of lost deliveries once the dispatcher has joined this call to the deliveries in
    // progress. A delivery that finished before then counted its loss already, so this covers it.
    private volatile long lossMarkAtStart;

    // Called on the dispatcher thread, before any part of this call is done.
    void setLossMarkAtStart(long lossMark) {
      lossMarkAtStart = lossMark;
    }

    long lossMarkAtStart() {
      return lossMarkAtStart;
    }

    // Called before the part's work can finish, so the count cannot reach zero early.
    void addPart() {
      parts.incrementAndGet();
    }

    void partDone() {
      if (parts.decrementAndGet() == 0) {
        done.release();
      }
    }

    // The part's events were lost; lossMark is the lost-delivery count that the loss made.
    void partLost(long lossMark) {
      raiseTo(lastLossMark, lossMark);
      partFailed();
    }

    // The part's events can't be delivered now, but they were not lost: they are kept for later.
    void partFailed() {
      failed = true;
      partDone();
    }

    boolean failed() {
      return failed;
    }

    long lastLossMark() {
      return lastLossMark.get();
    }

    // Returns false if the timeout passes first, or if the thread is interrupted.
    boolean await(long startNanos, long timeoutNanos) {
      try {
        return done.tryAcquire(Math.max(0, timeoutNanos - (System.nanoTime() - startNanos)),
            TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) { // COVERAGE: there is no way to make this happen from test code.
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  /**
   * Takes messages from the input queue, updating the event buffer and summary counters
   * on its own thread.
   */
  static final class EventDispatcher {
    private static final int MESSAGE_BATCH_SIZE = 50;

    final EventsConfiguration eventsConfig; // visible for testing
    private final BlockingQueue<EventProcessorMessage> inbox;
    private final AtomicBoolean inBackground;
    private final AtomicBoolean offline;
    private final AtomicBoolean closed;
    private final List<SendEventsTask> flushWorkers;
    private final AtomicInteger busyFlushWorkersCount;
    // Payloads handed to the workers whose delivery has not finished, so a flushBlocking(long) call
    // can wait for the events it covers that have already left the buffer.
    private final Set<FlushPayload> deliveriesInProgress = Collections.newSetFromMap(new ConcurrentHashMap<>());
    // The flushBlocking(long) calls whose events are still in the buffer. Only the dispatcher thread
    // uses it, except after the dispatcher thread has died.
    private final List<FlushWaiter> waitersOnBuffer = new ArrayList<>();
    // Set when a flush with waiters was skipped because every worker was busy, so the worker that
    // makes room asks for another flush rather than leaving the waiters to the next scheduled one.
    private final AtomicBoolean flushWhenWorkerFree = new AtomicBoolean(false);
    // Analytics deliveries whose events were lost, and how many of those losses a flushBlocking(long)
    // call has been told of.
    final AtomicLong lostDeliveries = new AtomicLong(0);
    final AtomicLong claimedLostDeliveries = new AtomicLong(0);
    private final AtomicLong lastKnownPastTime = new AtomicLong(0);
    private final AtomicBoolean disabled = new AtomicBoolean(false);
    private final DeliveryCooldownTracker cooldown;
    private final AtomicBoolean didSendInitEvent = new AtomicBoolean(false);
    final DiagnosticStore diagnosticStore; // visible for testing
    private final EventContextDeduplicator contextDeduplicator;
    private final ExecutorService sharedExecutor;
    private final LDLogger logger;
    
    private long deduplicatedUsers = 0;

    private EventDispatcher(
        EventsConfiguration eventsConfig,
        ExecutorService sharedExecutor,
        int threadPriority,
        BlockingQueue<EventProcessorMessage> inbox,
        AtomicBoolean inBackground,
        AtomicBoolean offline,
        AtomicBoolean closed,
        LDLogger logger
        ) {
      this.eventsConfig = eventsConfig;
      this.inbox = inbox;
      this.inBackground = inBackground;
      this.offline = offline;
      this.closed = closed;
      this.sharedExecutor = sharedExecutor;
      this.diagnosticStore = eventsConfig.diagnosticStore;
      this.busyFlushWorkersCount = new AtomicInteger(0);
      this.logger = logger;
      this.cooldown = new DeliveryCooldownTracker(eventsConfig.cooldownNanoTimeFn);

      ThreadFactory threadFactory = new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
          Thread t = new Thread(r);
          t.setDaemon(true);;
          t.setName(String.format("LaunchDarkly-event-delivery-%d", t.getId()));
          t.setPriority(threadPriority);
          return t;
        }
      };
      
      // This queue only holds one element; it represents a flush task that has not yet been
      // picked up by any worker, so if we try to push another one and are refused, it means
      // all the workers are busy.
      final BlockingQueue<FlushPayload> payloadQueue = new ArrayBlockingQueue<>(1);

      final EventBuffer outbox = new EventBuffer(eventsConfig.capacity, eventsConfig.perContextSummarization, logger);
      this.contextDeduplicator = eventsConfig.contextDeduplicator;
      
      Thread mainThread = threadFactory.newThread(new Thread() {
        public void run() {
          runMainLoop(inbox, outbox, payloadQueue);
        }
      });
      mainThread.setDaemon(true);

      mainThread.setUncaughtExceptionHandler(this::onUncaughtException);
      
      mainThread.start();

      flushWorkers = new ArrayList<>();
      for (int i = 0; i < eventsConfig.eventSendingThreadPoolSize; i++) {
        SendEventsTask task = new SendEventsTask(
            eventsConfig,
            this,
            payloadQueue,
            busyFlushWorkersCount,
            threadFactory,
            logger
            );
        flushWorkers.add(task);
      }
    }

    private void onUncaughtException(Thread thread, Throwable e) {
      // The thread's main loop catches all exceptions, so we'll only get here if an Error was thrown.
      // In that case, the application is probably already in a bad state, but we can try to degrade
      // relatively gracefully by performing an orderly shutdown of the event processor, so the
      // application won't end up blocking on a queue that's no longer being consumed.
      // COVERAGE: there is no way to make this happen from test code.
      
      logger.error("Event processor thread was terminated by an unrecoverable error. No more analytics events will be sent. {} {}",
          LogValues.exceptionSummary(e), LogValues.exceptionTrace(e));
      // Note that this is a rare case where we always log the exception stacktrace, instead of only
      // logging it at debug level. That's because an exception of this kind should never happen and,
      // if it happens, may be difficult to debug.
      
      // Flip the switch to prevent DefaultEventProcessor from putting any more messages on the queue
      closed.set(true);
      // Now discard everything that was on the queue, but also make sure no one was blocking on a message
      List<EventProcessorMessage> messages = new ArrayList<EventProcessorMessage>();
      inbox.drainTo(messages);
      for (EventProcessorMessage m: messages) {
        if (m.waiter != null) {
          m.waiter.partFailed();
        }
        m.completed();
      }
      failWaitersOnBuffer();
    }
    
    /**
     * This task drains the input queue as quickly as possible. Everything here is done on a single
     * thread so we don't have to synchronize on our internal structures; when it's time to flush,
     * triggerFlush will hand the events off to another task.
     */
    private void runMainLoop(
        BlockingQueue<EventProcessorMessage> inbox,
        EventBuffer outbox,
        BlockingQueue<FlushPayload> payloadQueue
        ) {
      List<EventProcessorMessage> batch = new ArrayList<EventProcessorMessage>(MESSAGE_BATCH_SIZE);
      while (true) {
        try {
          batch.clear();
          batch.add(inbox.take()); // take() blocks until a message is available
          inbox.drainTo(batch, MESSAGE_BATCH_SIZE - 1); // this nonblocking call allows us to pick up more messages if available
          for (int i = 0; i < batch.size(); i++) {
            EventProcessorMessage message = batch.get(i);
            switch (message.type) { // COVERAGE: adding a default branch does not prevent coverage warnings here due to compiler issues
            case EVENT:
              processEvent(message.event, outbox);
              break;
            case FLUSH:
              if (message.waiter != null) {
                waitForDeliveriesInProgress(message.waiter);
                // Read after joining the deliveries: one that finished first counted its loss before
                // it left deliveriesInProgress, so this mark includes it.
                message.waiter.setLossMarkAtStart(lostDeliveries.get());
                waitersOnBuffer.add(message.waiter);
              }
              if (offline.get() || disabled.get()) {
                // Nothing delivers while offline, so no waiter can be answered with a delivery.
                failWaitersOnBuffer();
              } else {
                triggerFlush(outbox, payloadQueue);
              }
              break;
            case FLUSH_USERS:
              if (contextDeduplicator != null) {
                contextDeduplicator.flush();
              }
              break;
            case DIAGNOSTIC_INIT:
              if (!offline.get() && !inBackground.get() && !didSendInitEvent.get()) {
                sharedExecutor.submit(createSendDiagnosticTask(diagnosticStore.getInitEvent()));
              }
              break;
            case DIAGNOSTIC_STATS:
              if (!offline.get() && !inBackground.get()) {
                sendAndResetDiagnostics(outbox);
              }
              break;
            case SYNC: // this is used only by unit tests
              waitUntilAllFlushWorkersInactive();
              break;
            case SHUTDOWN:
              doShutdown();
              message.completed();
              // The messages after SHUTDOWN in this batch have left the inbox, so close() won't drain
              // them. Answer them here, or a flushBlocking call among them would wait forever.
              for (EventProcessorMessage later : batch.subList(i + 1, batch.size())) {
                if (later.waiter != null) {
                  later.waiter.partFailed();
                }
                later.completed();
              }
              return; // deliberately exit the thread loop
            }
            message.completed();
          }
        } catch (InterruptedException e) {
        } catch (Exception e) { // COVERAGE: there is no way to cause this condition in tests
          logger.error("Unexpected error in event processor: {}", e.toString());
          logger.debug(e.toString(), e);
        }
      }
    }

    private void sendAndResetDiagnostics(EventBuffer outbox) {
      if (disabled.get()) {
        return;
      }
      long droppedEvents = outbox.getAndClearDroppedCount();
      // We pass droppedEvents and deduplicatedUsers as parameters here because they are updated frequently in the main loop so we want to avoid synchronization on them.
      DiagnosticEvent diagnosticEvent = diagnosticStore.createEventAndReset(droppedEvents, deduplicatedUsers);
      deduplicatedUsers = 0;
      sharedExecutor.submit(createSendDiagnosticTask(diagnosticEvent));
    }

    private void doShutdown() {
      waitUntilAllFlushWorkersInactive();
      disabled.set(true); // In case there are any more messages, we want to ignore them
      failWaitersOnBuffer();
      for (SendEventsTask task: flushWorkers) {
        task.stop();
      }
      try {
        eventsConfig.eventSender.close();
      } catch (IOException e) {
        logger.error("Unexpected error when closing event sender: {}", LogValues.exceptionSummary(e));
        logger.debug(LogValues.exceptionTrace(e));
      }
    }

    private void waitUntilAllFlushWorkersInactive() {
      while (true) {
        try {
          synchronized(busyFlushWorkersCount) {
            if (busyFlushWorkersCount.get() == 0) {
              return;
            } else {
              busyFlushWorkersCount.wait();
            }
          }
        } catch (InterruptedException e) {} // COVERAGE: there is no way to cause this condition in tests
      }
    }

    // Adds a part to the waiter for each delivery already handed to the workers, since those may
    // carry events recorded before the call. A delivery that finishes first has nothing to wait for.
    private void waitForDeliveriesInProgress(FlushWaiter waiter) {
      for (FlushPayload payload : deliveriesInProgress) {
        payload.addWaiter(waiter);
      }
    }

    private void failWaitersOnBuffer() {
      for (FlushWaiter waiter : waitersOnBuffer) {
        waiter.partFailed();
      }
      waitersOnBuffer.clear();
    }

    private void answerWaitersOnBuffer() {
      for (FlushWaiter waiter : waitersOnBuffer) {
        waiter.partDone();
      }
      waitersOnBuffer.clear();
    }

    private void loseWaitersOnBuffer(long lossMark) {
      for (FlushWaiter waiter : waitersOnBuffer) {
        waiter.partLost(lossMark);
      }
      waitersOnBuffer.clear();
    }

    // Called by a worker when it takes a payload, which leaves room in the payload queue.
    void onPayloadTaken() {
      if (flushWhenWorkerFree.getAndSet(false)) {
        // COVERAGE: the inbox being full can't be caused reliably in tests
        inbox.offer(new EventProcessorMessage(MessageType.FLUSH, null, false));
      }
    }

    // Called by a worker when a delivery finishes, however it ends.
    void onDeliveryFinished(FlushPayload payload, boolean delivered) {
      long lossMark = delivered ? 0 : lostDeliveries.incrementAndGet();
      deliveriesInProgress.remove(payload);
      payload.finish(delivered, lossMark);
    }

    private void processEvent(Event e, EventBuffer outbox) {
      if (disabled.get()) {
        return;
      }

      // For migration events we process them and exit early. They cannot generate additional event types or be
      // summarized.
      if(e instanceof Event.MigrationOp) {
        Event.MigrationOp me = (Event.MigrationOp)e;
        if (Sampler.shouldSample(me.getSamplingRatio())) {
          outbox.add(e);
        }
        return;
      }

      LDContext context = e.getContext();
      if (context == null) {
        return; // LDClient should never give us an event with no context
      }
      
      // Decide whether to add the event to the payload. Feature events may be added twice, once for
      // the event (if tracked) and once for debugging.
      boolean addIndexEvent = false,
          addFullEvent = false;
      Event debugEvent = null;

      if (e instanceof Event.FeatureRequest) {
        Event.FeatureRequest fe = (Event.FeatureRequest)e;
        if(!fe.isExcludeFromSummaries()) {
          outbox.addToSummary(fe);
        }
        // An override-affected evaluation appears only in the summary counters. It produces no
        // individual feature event and no debug event, whatever the flag's configuration requests.
        addFullEvent = fe.isTrackEvents() && !fe.isOverrideAffected();
        if (!fe.isOverrideAffected() && shouldDebugEvent(fe)) {
          debugEvent = fe.toDebugEvent();
        }
      } else {
        addFullEvent = true;
      }

      // For each context we haven't seen before, we add an index event - unless this is already
      // an identify event for that context.
      if (context != null && context.getFullyQualifiedKey() != null) {
        if (e instanceof Event.FeatureRequest || e instanceof Event.Custom) {
          if (contextDeduplicator != null) {
            // Add to the set of contexts we've noticed
            addIndexEvent = contextDeduplicator.processContext(context);
            if (!addIndexEvent) {
              deduplicatedUsers++;
            }
          }
        } else if (e instanceof Event.Identify) {
          if (contextDeduplicator != null) {
            contextDeduplicator.processContext(context); // just mark that we've seen it
          }
        }
      }

      if (addIndexEvent) {
        Event.Index ie = new Event.Index(e.getCreationDate(), e.getContext());
        outbox.add(ie);
      }
      if (addFullEvent && Sampler.shouldSample(e.getSamplingRatio())) {
        outbox.add(e);
      }
      if (debugEvent != null && Sampler.shouldSample(e.getSamplingRatio())) {
        outbox.add(debugEvent);
      }
    }

    private boolean shouldDebugEvent(Event.FeatureRequest fe) {
      Long maybeDate = fe.getDebugEventsUntilDate();
      if (maybeDate == null) {
        return false;
      }
      long debugEventsUntilDate = maybeDate.longValue();
      if (debugEventsUntilDate > 0) {
        // The "last known past time" comes from the last HTTP response we got from the server.
        // In case the client's time is set wrong, at least we know that any expiration date
        // earlier than that point is definitely in the past.  If there's any discrepancy, we
        // want to err on the side of cutting off event debugging sooner.
        long lastPast = lastKnownPastTime.get();
        if (debugEventsUntilDate > lastPast &&
            debugEventsUntilDate > System.currentTimeMillis()) {
          return true;
        }
      }
      return false;
    }

    private void triggerFlush(EventBuffer outbox, BlockingQueue<FlushPayload> payloadQueue) {
      if (disabled.get()) {
        failWaitersOnBuffer(); // COVERAGE: the caller checks this first, so it can't happen in tests
        return;
      }
      // The cooldown check and the token issue are one atomic step, so a window opening
      // concurrently on a worker thread either diverts this flush to the discard path or makes
      // the dispatched payload's token stale.
      DeliveryCooldownTracker.WindowToken token = cooldown.beginDeliveryUnlessInCooldown();
      if (token == null) {
        discardPayloadInCooldown(outbox);
        return;
      }
      if (outbox.isEmpty()) {
        answerWaitersOnBuffer();
        return;
      }
      FlushPayload payload = outbox.getPayload(token);
      if (diagnosticStore != null) {
        int summaryCount = 0;
        for (EventSummary summary : payload.summaries) {
          if (!summary.isEmpty()) {
            summaryCount++;
          }
        }
        int eventCount = payload.events.length + summaryCount;
        diagnosticStore.recordEventsInBatch(eventCount);
      }
      // The waiters join the payload before a worker can take it, so its delivery can't finish
      // without them; each waiter's buffer part passes to the payload.
      for (FlushWaiter waiter : waitersOnBuffer) {
        payload.addWaiter(waiter);
      }
      deliveriesInProgress.add(payload);
      busyFlushWorkersCount.incrementAndGet();
      if (payloadQueue.offer(payload)) {
        // These events now belong to the next available flush worker, so drop them from our state
        outbox.clear();
        answerWaitersOnBuffer();
      } else {
        logger.debug("Skipped flushing because all workers are busy");
        // All the workers are busy so we can't flush now; keep the events in our state. The waiters
        // keep their buffer parts, so they wait for the flush that does take these events.
        outbox.summarizer.restoreTo(payload.summaries);
        deliveriesInProgress.remove(payload);
        payload.abandon();
        synchronized(busyFlushWorkersCount) {
          busyFlushWorkersCount.decrementAndGet();
          busyFlushWorkersCount.notify();
        }
        if (!waitersOnBuffer.isEmpty()) {
          flushWhenWorkerFree.set(true);
          // A worker may have taken the queued payload since the offer failed, before it could see
          // the flag, so check for room here as well.
          if (payloadQueue.remainingCapacity() > 0) {
            onPayloadTaken(); // COVERAGE: this race can't be caused reliably in tests
          }
        }
      }
    }
    
    // While a window is open, a flush of any kind is a no-op that behaves exactly as if the batch
    // had been sent and the service had refused it: the buffered events are disposed of, and any
    // context introductions they carried are forgotten so a later payload can introduce those
    // contexts again. Only the network attempt and the serialization work are skipped.
    private void discardPayloadInCooldown(EventBuffer outbox) {
      if (outbox.isEmpty()) {
        answerWaitersOnBuffer();
        return;
      }
      // The discarded events count as lost, as if the service had refused them.
      loseWaitersOnBuffer(lostDeliveries.incrementAndGet());
      // No batch reached the service, so the diagnostic batch-size stat must not report one.
      if (diagnosticStore != null) {
        diagnosticStore.recordEventsInBatch(0);
      }
      FlushPayload payload = outbox.getPayload(null);
      outbox.clear();
      int eventCount = payload.events.length;
      for (EventSummary summary : payload.summaries) {
        if (!summary.isEmpty()) {
          eventCount++;
        }
      }
      boolean hadContextIntroductions = false;
      for (Event e : payload.events) {
        if (e instanceof Event.Index || e instanceof Event.Identify) {
          hadContextIntroductions = true;
          break;
        }
      }
      if (hadContextIntroductions && contextDeduplicator != null) {
        contextDeduplicator.flush();
      }
      long remainingSeconds = Math.max(1, (cooldown.remainingMillis() + 999) / 1000);
      if (cooldown.takeDiscardWarning()) {
        logger.warn("Discarded {} events: event delivery is cooling down for another {} seconds",
            eventCount, remainingSeconds);
      } else {
        logger.debug("Discarded {} events: event delivery is cooling down for another {} seconds",
            eventCount, remainingSeconds);
      }
    }

    private void handleResponse(EventSender.Result result, DeliveryCooldownTracker.WindowToken token) {
      if (result.getTimeFromServer() != null) {
        lastKnownPastTime.set(result.getTimeFromServer().getTime());
      }
      if (result.isUnexpectedFailure()) {
        noteUnexpectedFailure(token);
      } else if (result.isSuccess()) {
        if (cooldown.recordSuccess(token)) {
          logger.info("Event delivery resumed after cooldown");
        }
      } else {
        cooldown.recordFailure(token);
      }
    }

    // The cooldown governs analytics (flush) delivery only. A diagnostic delivery never touches
    // cooldown state.
    private void handleDiagnosticResponse(EventSender.Result result) {
      if (result.getTimeFromServer() != null) {
        lastKnownPastTime.set(result.getTimeFromServer().getTime());
      }
    }

    private void noteUnexpectedFailure(DeliveryCooldownTracker.WindowToken token) {
      long windowMillis = cooldown.recordUnexpectedFailure(token);
      if (windowMillis > 0) {
        // The refused batch's index and identify events were lost with it, so forget every
        // context key
        if (contextDeduplicator != null) {
          inbox.offer(new EventProcessorMessage(MessageType.FLUSH_USERS, null, false));
        }
        logger.error("Event delivery failed with an unexpected error;"
            + " event delivery will not be attempted for the next {} seconds", windowMillis / 1000);
      }
    }

    private Runnable createSendDiagnosticTask(final DiagnosticEvent diagnosticEvent) {
      return new Runnable() {
        @Override
        public void run() {
          try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(INITIAL_OUTPUT_BUFFER_SIZE);
            Writer writer = new BufferedWriter(new OutputStreamWriter(buffer, Charset.forName("UTF-8")), INITIAL_OUTPUT_BUFFER_SIZE);
            gson.toJson(diagnosticEvent.value, writer);
            writer.flush();
            EventSender.Result result = eventsConfig.eventSender.sendDiagnosticEvent(
                buffer.toByteArray(), eventsConfig.eventsUri);
            handleDiagnosticResponse(result);
            if (diagnosticEvent.initEvent) {
              didSendInitEvent.set(true);
            }
          } catch (Exception e) {
            logger.error("Unexpected error in event processor: {}", e.toString());
            logger.debug(e.toString(), e);
          }
        }
      };
    }
  }
  
  private static final class EventBuffer {
    final List<Event> events = new ArrayList<>();
    final EventSummarizerInterface summarizer;
    private final int capacity;
    private final LDLogger logger;
    private boolean capacityExceeded = false;
    private long droppedEventCount = 0;

    EventBuffer(int capacity, boolean perContextSummarization, LDLogger logger) {
      this.capacity = capacity;
      this.logger = logger;
      this.summarizer = perContextSummarization
          ? new PerContextEventSummarizer()
          : new AggregatedEventSummarizer();
    }

    void add(Event e) {
      if (events.size() >= capacity) {
        if (!capacityExceeded) { // don't need AtomicBoolean, this is only checked on one thread
          capacityExceeded = true;
          logger.warn("Exceeded event queue capacity. Increase capacity to avoid dropping events.");
        }
        droppedEventCount++;
      } else {
        capacityExceeded = false;
        events.add(e);
      }
    }

    void addToSummary(Event.FeatureRequest e) {
      summarizer.summarizeEvent(
          e.getCreationDate(),
          e.getKey(),
          e.getVersion(),
          e.getVariation(),
          e.getValue(),
          e.getDefaultVal(),
          e.getContext(),
          e.isOverrideAffected()
      );
    }

    boolean isEmpty() {
      return events.isEmpty() && summarizer.isEmpty();
    }

    long getAndClearDroppedCount() {
      long res = droppedEventCount;
      droppedEventCount = 0;
      return res;
    }

    FlushPayload getPayload(DeliveryCooldownTracker.WindowToken token) {
      Event[] eventsOut = events.toArray(new Event[events.size()]);
      List<EventSummarizer.EventSummary> summaries = summarizer.getSummariesAndReset();
      return new FlushPayload(eventsOut, summaries, token);
    }

    void clear() {
      events.clear();
      summarizer.clear();
    }
  }

  private static final class FlushPayload {
    final Event[] events;
    final List<EventSummary> summaries;
    final DeliveryCooldownTracker.WindowToken token;
    // The flushBlocking(long) calls waiting for this delivery, guarded by this payload's lock.
    private final List<FlushWaiter> waiters = new ArrayList<>();
    private boolean finished;

    FlushPayload(Event[] events, List<EventSummary> summaries, DeliveryCooldownTracker.WindowToken token) {
      this.events = events;
      this.summaries = summaries;
      this.token = token;
    }

    // Has the waiter wait for this delivery, unless it has already finished.
    synchronized void addWaiter(FlushWaiter waiter) {
      if (!finished) {
        waiter.addPart();
        waiters.add(waiter);
      }
    }

    // Answers the waiters' parts for this delivery. lossMark is used only when delivered is false.
    void finish(boolean delivered, long lossMark) {
      List<FlushWaiter> toAnswer;
      synchronized (this) {
        finished = true;
        toAnswer = new ArrayList<>(waiters);
        waiters.clear();
      }
      for (FlushWaiter waiter : toAnswer) {
        if (delivered) {
          waiter.partDone();
        } else {
          waiter.partLost(lossMark);
        }
      }
    }

    // The payload was not queued, so its events stay in the buffer and nothing was lost.
    void abandon() {
      finish(true, 0);
    }
  }

  private static final class SendEventsTask implements Runnable {
    private final EventsConfiguration eventsConfig;
    private final EventDispatcher dispatcher;
    private final BlockingQueue<FlushPayload> payloadQueue;
    private final AtomicInteger activeFlushWorkersCount;
    private final AtomicBoolean stopping;
    private final EventOutputFormatter formatter;
    private final Thread thread;
    private final LDLogger logger;

    SendEventsTask(
        EventsConfiguration eventsConfig,
        EventDispatcher dispatcher,
        BlockingQueue<FlushPayload> payloadQueue,
        AtomicInteger activeFlushWorkersCount,
        ThreadFactory threadFactory,
        LDLogger logger
        ) {
      this.eventsConfig = eventsConfig;
      this.formatter = new EventOutputFormatter(eventsConfig);
      this.dispatcher = dispatcher;
      this.payloadQueue = payloadQueue;
      this.activeFlushWorkersCount = activeFlushWorkersCount;
      this.stopping = new AtomicBoolean(false);
      this.logger = logger;
      thread = threadFactory.newThread(this);
      thread.setDaemon(true);
      thread.start();
    }

    public void run() {
      while (!stopping.get()) {
        FlushPayload payload = null;
        try {
          payload = payloadQueue.take();
        } catch (InterruptedException e) {
          continue;
        }
        dispatcher.onPayloadTaken();
        boolean delivered = false;
        try {
          EventSender.Result result;
          try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(INITIAL_OUTPUT_BUFFER_SIZE);
            Writer writer = new BufferedWriter(new OutputStreamWriter(buffer, Charset.forName("UTF-8")), INITIAL_OUTPUT_BUFFER_SIZE);
            int outputEventCount = formatter.writeOutputEvents(payload.events, payload.summaries, writer);
            writer.flush();
            result = eventsConfig.eventSender.sendAnalyticsEvents(
                buffer.toByteArray(),
                outputEventCount,
                eventsConfig.eventsUri
                );
          } catch (Throwable e) {
            logger.error("Unexpected error in event processor: {}", LogValues.exceptionSummary(e));
            logger.debug(LogValues.exceptionTrace(e));
            // The batch was not delivered, and the delivery schedule must know that: a failure
            // here counts as an ordinary failure, which breaks the consecutive-success streak
            // without opening a cooldown window. Catching Throwable rather than Exception keeps an
            // Error (such as an OutOfMemoryError while serializing) from killing this worker.
            result = EventSender.Result.failure();
          }
          if (result == null) {
            // A custom EventSender that returns no result reported no delivery, so treat it as an
            // ordinary failure.
            result = EventSender.Result.failure();
          }
          delivered = result.isSuccess();
          try {
            dispatcher.handleResponse(result, payload.token);
          } catch (Throwable e) {
            // Any remaining throw from response handling must not kill this worker thread, so this
            // catches Throwable rather than Exception.
            logger.error("Unexpected error in event processor: {}", LogValues.exceptionSummary(e));
            logger.debug(LogValues.exceptionTrace(e));
          }
        } finally {
          // Answer any flushBlocking(long) calls waiting for this delivery, and restore the
          // busy-worker count for this payload, however the body exits, or a later
          // close() flush would wait forever in waitUntilAllFlushWorkersInactive. The body catches
          // Throwable, so no worker is lost to an Error; on Android, which runs a single worker, a
          // lost worker would leave that close() flush with nobody to drain it.
          dispatcher.onDeliveryFinished(payload, delivered);
          synchronized (activeFlushWorkersCount) {
            activeFlushWorkersCount.decrementAndGet();
            activeFlushWorkersCount.notifyAll();
          }
        }
      }
    }

    void stop() {
      stopping.set(true);
      thread.interrupt();
    }
  }
}
