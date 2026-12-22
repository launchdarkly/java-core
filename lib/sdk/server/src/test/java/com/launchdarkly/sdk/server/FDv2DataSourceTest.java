package com.launchdarkly.sdk.server;

import com.google.common.collect.ImmutableList;
import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogCapture;
import com.launchdarkly.logging.Logs;
import com.launchdarkly.sdk.internal.collections.IterableAsyncQueue;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.server.datasources.FDv2SourceResult;
import com.launchdarkly.sdk.server.datasources.FDv1Fallback;
import com.launchdarkly.sdk.server.datasources.Initializer;
import com.launchdarkly.sdk.server.datasources.Synchronizer;
import com.launchdarkly.sdk.server.interfaces.DataSourceStatusProvider;
import com.launchdarkly.sdk.server.interfaces.DataStoreStatusProvider;
import com.launchdarkly.sdk.fdv2.ChangeSet;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.DataKind;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.ItemDescriptor;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.KeyedItems;
import com.launchdarkly.sdk.server.subsystems.DataSourceUpdateSinkV2;

import java.util.Map;

import org.junit.After;
import org.junit.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@SuppressWarnings("javadoc")
public class FDv2DataSourceTest extends BaseTest {

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
    private final LDLogger logger = LDLogger.withAdapter(Logs.none(), "");
    private final List<AutoCloseable> resourcesToClose = new ArrayList<>();

    @After
    public void tearDown() {
        executor.shutdownNow();
        for (AutoCloseable resource : resourcesToClose) {
            try {
                resource.close();
            } catch (Exception e) {
                // Ignore cleanup exceptions
            }
        }
        resourcesToClose.clear();
    }

    @Test
    public void fallbackDirectiveSurvivesResultCopies() {
        for (Duration ttl : Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(30))) {
            FDv1Fallback fallback = new FDv1Fallback(ttl);
            assertEquals(ttl, fallback.getTtl());
            FDv2SourceResult[] results = {
                FDv2SourceResult.changeSet(makeChangeSet(true), fallback),
                FDv2SourceResult.goodbye("fallback", fallback),
                FDv2SourceResult.interrupted(null, fallback),
                FDv2SourceResult.terminalError(null, fallback)
            };
            for (FDv2SourceResult result : results) {
                AtomicBoolean completed = new AtomicBoolean();
                try (FDv2SourceResult copy = result.withResetThresholdMet().withCompletion(v -> {
                    completed.set(true);
                    return null;
                })) {
                    assertTrue(copy.isFdv1Fallback());
                    assertSame(fallback, copy.getFdv1Fallback().get());
                }
                assertTrue(completed.get());
            }
        }
        FDv2SourceResult result = FDv2SourceResult.goodbye("no directive", null);
        assertFalse(result.isFdv1Fallback());
        assertFalse(result.withResetThresholdMet().withCompletion(v -> null).getFdv1Fallback().isPresent());
        assertFalse(FDv2SourceResult.shutdown().getFdv1Fallback().isPresent());
    }

    @Test
    public void serverFallbackTTLIsUnjitteredAndInvalidValuesUseDefault() {
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), ImmutableList.of(), null,
                new MockDataSourceUpdateSink(), Thread.NORM_PRIORITY, logger);
        resourcesToClose.add(dataSource);
        for (Duration ttl : Arrays.asList(Duration.ofMillis(1), Duration.ofSeconds(30), Duration.ofHours(1))) {
            assertEquals(ttl, dataSource.fallbackTTL(new FDv1Fallback(ttl)));
        }
        for (Duration ttl : Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(3601))) {
            Duration actual = dataSource.fallbackTTL(new FDv1Fallback(ttl));
            assertTrue(actual.compareTo(Duration.ofMinutes(30)) >= 0);
            assertTrue(actual.compareTo(Duration.ofHours(1)) <= 0);
        }
    }

    @Test
    public void serverFallbackTTLControlsInitializerAndSynchronizerRecovery() throws Exception {
        for (int scenario = 0; scenario < 6; scenario++) {
            final int mode = scenario;
            Duration ttl = Duration.ofMillis(50);
            FDv2SourceResult directive = mode == 2
                    ? FDv2SourceResult.goodbye("fallback", new FDv1Fallback(ttl), null)
                    : mode == 3 ? FDv2SourceResult.terminalError(
                            new DataSourceStatusProvider.ErrorInfo(DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
                                    500, null, Instant.now()), new FDv1Fallback(ttl), null)
                    : FDv2SourceResult.changeSet(makeChangeSet(mode != 1), new FDv1Fallback(ttl), null);
            ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = mode < 4
                    ? ImmutableList.of(() -> new MockInitializer(CompletableFuture.completedFuture(directive)))
                    : ImmutableList.of();
            AtomicInteger builds = new AtomicInteger();
            BlockingQueue<Boolean> recovered = new LinkedBlockingQueue<>();
            ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(() -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (mode >= 4 && builds.incrementAndGet() == 1) {
                    results.add(mode == 5 ? FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null)) : directive);
                } else {
                    recovered.offer(true);
                }
                return new MockQueuedSynchronizer(results);
            });
            FDv2DataSource.DataSourceFactory<Synchronizer> fallback = () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (mode == 5) {
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(ttl), null));
                }
                return new MockQueuedSynchronizer(results);
            };
            try (FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, fallback,
                    new MockDataSourceUpdateSink(), Thread.NORM_PRIORITY, logger)) {
                dataSource.start();
                assertNotNull("scenario " + mode + " should recover using the server TTL",
                        recovered.poll(2, TimeUnit.SECONDS));
            }
        }
    }

    private ChangeSet<Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>>> makeChangeSet(boolean withSelector) {
        Selector selector = withSelector ? Selector.make(1, "test-state") : Selector.EMPTY;
        return new ChangeSet<>(
            ChangeSetType.None,
            selector,
            null,
            null,
            true
        );
    }

    private FDv2SourceResult makeInterruptedResult() {
        return FDv2SourceResult.interrupted(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.NETWORK_ERROR,
                500,
                null,
                Instant.now()
            ),
            null
        );
    }

    private FDv2SourceResult makeTerminalErrorResult() {
        return FDv2SourceResult.terminalError(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
                401,
                null,
                Instant.now()
            ),
            null
        );
    }

    // ============================================================================
    // Initializer Scenarios
    // ============================================================================

    @Test
    public void firstInitializerFailsSecondInitializerSucceedsWithSelector() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> firstInitializerFuture = new CompletableFuture<>();
        firstInitializerFuture.completeExceptionally(new RuntimeException("First initializer failed"));

        CompletableFuture<FDv2SourceResult> secondInitializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(firstInitializerFuture),
            () -> new MockInitializer(secondInitializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // In practice this intermediate status will be supressed by the data source updates sink.

        // Should receive INTERRUPTED from the first failed initializer, then VALID from second successful initializer
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(2, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 2 status updates", 2, statuses.size());
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(0));
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(1));

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void firstInitializerFailsSecondInitializerSucceedsWithoutSelector() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> firstInitializerFuture = new CompletableFuture<>();
        firstInitializerFuture.completeExceptionally(new RuntimeException("First initializer failed"));

        CompletableFuture<FDv2SourceResult> secondInitializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        BlockingQueue<Boolean> synchronizerCalledQueue = new LinkedBlockingQueue<>();
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(firstInitializerFuture),
            () -> new MockInitializer(secondInitializerFuture)
        );

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                synchronizerCalledQueue.offer(true);
                return new MockSynchronizer(synchronizerFuture);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Wait for synchronizer to be called
        Boolean synchronizerCalled = synchronizerCalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("Synchronizer should be called", synchronizerCalled);

        // Expected status sequence:
        // 1. INTERRUPTED when first initializer fails
        // 2. VALID after synchronizer completes (second initializer has no selector, so must wait for synchronizer)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(2, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 2 status updates", 2, statuses.size());
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(0));
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(1));

        // Wait for apply to be processed
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount()); // One from initializer, one from synchronizer
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void firstInitializerSucceedsWithSelectorSecondInitializerNotInvoked() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> firstInitializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        AtomicBoolean secondInitializerCalled = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(firstInitializerFuture),
            () -> {
                secondInitializerCalled.set(true);
                return new MockInitializer(CompletableFuture.completedFuture(
                    FDv2SourceResult.changeSet(makeChangeSet(true), null)
                ));
            }
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Expected status: VALID (first initializer succeeds with selector, second not called)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        assertTrue(dataSource.isInitialized());
        assertFalse(secondInitializerCalled.get());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void allInitializersFailSwitchesToSynchronizers() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> firstInitializerFuture = new CompletableFuture<>();
        firstInitializerFuture.completeExceptionally(new RuntimeException("First failed"));

        CompletableFuture<FDv2SourceResult> secondInitializerFuture = new CompletableFuture<>();
        secondInitializerFuture.completeExceptionally(new RuntimeException("Second failed"));

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(firstInitializerFuture),
            () -> new MockInitializer(secondInitializerFuture)
        );

        BlockingQueue<Boolean> synchronizerCalledQueue = new LinkedBlockingQueue<>();
        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                synchronizerCalledQueue.offer(true);
                return new MockSynchronizer(synchronizerFuture);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Wait for synchronizer to be called
        Boolean synchronizerCalled = synchronizerCalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("Synchronizer should be called", synchronizerCalled);

        // Wait for apply to be processed
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void allThreeInitializersFailWithNoSynchronizers() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                future.completeExceptionally(new RuntimeException("Failed"));
                return new MockInitializer(future);
            },
            () -> {
                CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                future.completeExceptionally(new RuntimeException("Failed"));
                return new MockInitializer(future);
            },
            () -> {
                CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                future.completeExceptionally(new RuntimeException("Failed"));
                return new MockInitializer(future);
            }
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Should receive INTERRUPTED for each failing initializer, then OFF when all sources exhausted
        // Expected: 3 INTERRUPTED statuses + 1 OFF status = 4 total
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(4, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 4 status updates", 4, statuses.size());

        // First 3 should be INTERRUPTED (one per failed initializer)
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(0));
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(1));
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(2));

        // Final status should be OFF (all sources exhausted, no synchronizers)
        assertEquals(DataSourceStatusProvider.State.OFF, statuses.get(3));

        assertFalse(dataSource.isInitialized());
        assertEquals(0, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.OFF, sink.getLastState());
        assertNotNull(sink.getLastError());
    }

    @Test
    public void oneInitializerNoSynchronizerIsWellBehaved() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Expected status: VALID (initializer succeeds with selector, no need to wait for synchronizer)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    // ============================================================================
    // Synchronizer Scenarios
    // ============================================================================

    @Test
    public void noInitializersOneSynchronizerIsWellBehaved() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(synchronizerFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Wait for apply to be processed
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void oneInitializerOneSynchronizerIsWellBehaved() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(synchronizerFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Wait for both applies to be processed
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount());
    }

    @Test
    public void noInitializersAndNoSynchronizersIsWellBehaved() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Expected status: VALID (no sources but data source initializes immediately)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        assertTrue(dataSource.isInitialized());
        assertEquals(0, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    // ============================================================================
    // Fallback and Recovery
    // ============================================================================

    @Test
    public void errorWithFDv1FallbackTriggersFallback() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null)) // FDv1 fallback flag
        );

        AtomicBoolean synchronizerCalled = new AtomicBoolean(false);
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                synchronizerCalled.set(true);
                return new MockSynchronizer(synchronizerFuture);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(synchronizerCalled.get());
        assertEquals(1, sink.getApplyCount());
        // TODO: Verify FDv1 fallback behavior when implemented
    }

    @Test
    public void fallbackAndRecoveryTasksWellBehaved() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer sends INTERRUPTED, triggering fallback after timeout
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeInterruptedResult());
        // Keep it alive so fallback timeout triggers

        // The second synchronizer works fine, sends data
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        // Keep alive for recovery

        AtomicInteger firstSyncCallCount = new AtomicInteger(0);
        AtomicInteger secondSyncCallCount = new AtomicInteger(0);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                firstSyncCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(firstSyncResults);
            },
            () -> {
                secondSyncCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(secondSyncResults);
            }
        );

        // Use short timeouts for testing
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(2),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Expected sequence:
        // 1. First sync sends apply (1)
        // 2. First sync sends INTERRUPTED, fallback timer starts (1 second)
        // 3. After fallback, second sync sends apply (2)
        // 4. Recovery timer starts (2 seconds)
        // 5. After recovery, first sync sends apply again (3)
        // Total time: ~3-4 seconds (1s fallback + 2s recovery + processing)

        // Expected status sequence:
        // 1. VALID when first sync sends initial changeset
        // 2. INTERRUPTED when first sync sends interrupted result
        // 3. VALID when second sync (fallback) sends changeset
        // 4. VALID when first sync recovers and sends changeset again
        // Wait for at least the first 3 statuses that happen during initialization
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(3, 6, TimeUnit.SECONDS);
        assertTrue("Should receive at least 3 status updates", statuses.size() >= 3);
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, statuses.get(1));
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(2));

        // Wait for 3 applies with enough time for fallback (1s) + recovery (2s) + overhead
        sink.awaitApplyCount(3, 5, TimeUnit.SECONDS);

        // Both synchronizers should have been called due to fallback and recovery
        assertTrue(firstSyncCallCount.get() >= 2); // Called initially and after recovery
        assertTrue(secondSyncCallCount.get() >= 1); // Called after fallback
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void canDisposeWhenSynchronizersFallingBack() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer that sends INTERRUPTED to trigger fallback
        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(makeInterruptedResult());

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(2),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Close while the fallback condition is active
        dataSource.close();

        // Test passes if we reach here without hanging
    }

    // ============================================================================
    // Initialization Fallback
    // ============================================================================

    // The steady-state fallback timeout is 2 minutes, so only the initialization fallback timeout of
    // 100 milliseconds can move these tests to another synchronizer.
    private FDv2DataSource dataSourceWithShortInitializationFallback(
            ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers,
            ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers,
            DataSourceUpdateSinkV2 sink) {
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, testLogger,
            /* fallbackTimeout= */ Duration.ofMinutes(2),
            /* initializationFallbackTimeout= */ Duration.ofMillis(100),
            /* recoveryTimeout= */ Duration.ofMinutes(5),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);
        return dataSource;
    }

    @Test
    public void silentSynchronizerFallsBackBeforeDataIsApplied() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(new LinkedBlockingQueue<>(), "silent-sync"),
            () -> new MockQueuedSynchronizer(secondSyncResults, "second-sync")
        );

        FDv2DataSource dataSource = dataSourceWithShortInitializationFallback(ImmutableList.of(), synchronizers, sink);
        dataSource.start().get(5, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO,
            "Fallback condition met, falling back from synchronizer 'silent-sync'."));
    }

    @Test
    public void silentSynchronizerAfterAParkedSynchronizerFallsBackBeforeDataIsApplied() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(makeTerminalErrorResult());
        BlockingQueue<FDv2SourceResult> thirdSyncResults = new LinkedBlockingQueue<>();
        thirdSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        // The first synchronizer is parked, the second never sends anything, and the third has data.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults),
            () -> new MockQueuedSynchronizer(new LinkedBlockingQueue<>()),
            () -> new MockQueuedSynchronizer(thirdSyncResults)
        );

        FDv2DataSource dataSource = dataSourceWithShortInitializationFallback(ImmutableList.of(), synchronizers, sink);
        dataSource.start().get(5, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void interruptedSynchronizerFallsBackBeforeDataIsApplied() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(makeInterruptedResult());
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        // The interruption does not replace the initialization fallback time with the 2 minute fallback time.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults),
            () -> new MockQueuedSynchronizer(secondSyncResults)
        );

        FDv2DataSource dataSource = dataSourceWithShortInitializationFallback(ImmutableList.of(), synchronizers, sink);
        dataSource.start().get(5, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void silentFallbackSynchronizerFallsBackToThePrimaryBeforeDataIsApplied() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger primaryBuilds = new AtomicInteger(0);
        BlockingQueue<FDv2SourceResult> primaryResultsOnSecondBuild = new LinkedBlockingQueue<>();
        primaryResultsOnSecondBuild.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        // Both synchronizers are silent until the primary is built for the second time.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> primaryBuilds.incrementAndGet() == 1
                ? new MockQueuedSynchronizer(new LinkedBlockingQueue<>())
                : new MockQueuedSynchronizer(primaryResultsOnSecondBuild),
            () -> new MockQueuedSynchronizer(new LinkedBlockingQueue<>())
        );

        FDv2DataSource dataSource = dataSourceWithShortInitializationFallback(ImmutableList.of(), synchronizers, sink);
        dataSource.start().get(5, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(2, primaryBuilds.get());
    }

    @Test
    public void silentSynchronizerFallsBackWhenTheStoreRejectedInitializerData() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink() {
            @Override
            public boolean apply(ChangeSet<Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>>> changeSet) {
                super.apply(changeSet);
                // The store rejects only the initializer's data.
                return getApplyCount() > 1;
            }
        };
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(CompletableFuture.completedFuture(
                FDv2SourceResult.changeSet(makeChangeSet(true), null)))
        );
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(new LinkedBlockingQueue<>()),
            () -> new MockQueuedSynchronizer(secondSyncResults)
        );

        FDv2DataSource dataSource = dataSourceWithShortInitializationFallback(initializers, synchronizers, sink);
        dataSource.start().get(5, TimeUnit.SECONDS);

        sink.awaitApplyCount(2, 5, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount());
    }

    @Test
    public void synchronizerUsesTheSteadyStateFallbackTimeoutAfterDataIsApplied() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(CompletableFuture.completedFuture(
                FDv2SourceResult.changeSet(makeChangeSet(true), null)))
        );
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(makeInterruptedResult());
        BlockingQueue<Long> buildTimes = new LinkedBlockingQueue<>();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                buildTimes.offer(System.nanoTime());
                return new MockQueuedSynchronizer(firstSyncResults);
            },
            () -> {
                buildTimes.offer(System.nanoTime());
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofMillis(100),
            /* recoveryTimeout= */ Duration.ofMinutes(5),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start after the initializer applies data. The primary reports an interruption and sends nothing else.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The primary falls back after the steady-state fallback timeout, not the initialization one.
        Long primaryBuilt = buildTimes.poll(5, TimeUnit.SECONDS);
        Long fallbackBuilt = buildTimes.poll(5, TimeUnit.SECONDS);
        assertNotNull(primaryBuilt);
        assertNotNull(fallbackBuilt);
        assertTrue(fallbackBuilt - primaryBuilt >= Duration.ofSeconds(1).toNanos());
    }

    @Test
    public void nextSynchronizerUsesTheSteadyStateFallbackTimeoutAfterASynchronizerAppliesData() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        BlockingQueue<FDv2SourceResult> primaryResults = new LinkedBlockingQueue<>();
        primaryResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
        primaryResults.add(makeInterruptedResult());
        BlockingQueue<FDv2SourceResult> fallbackResults = new LinkedBlockingQueue<>();
        fallbackResults.add(makeInterruptedResult());
        BlockingQueue<Long> buildTimes = new LinkedBlockingQueue<>();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                buildTimes.offer(System.nanoTime());
                return new MockQueuedSynchronizer(primaryResults);
            },
            () -> {
                buildTimes.offer(System.nanoTime());
                return new MockQueuedSynchronizer(fallbackResults);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofMillis(100),
            /* recoveryTimeout= */ Duration.ofMinutes(5),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // The primary applies data and then reports an interruption, so it falls back to the fallback synchronizer.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The fallback synchronizer reports an interruption. It falls back to the primary after the steady-state
        // fallback timeout, not the initialization one.
        Long primaryBuilt = buildTimes.poll(5, TimeUnit.SECONDS);
        Long fallbackBuilt = buildTimes.poll(5, TimeUnit.SECONDS);
        Long primaryRebuilt = buildTimes.poll(5, TimeUnit.SECONDS);
        assertNotNull(primaryBuilt);
        assertNotNull(fallbackBuilt);
        assertNotNull(primaryRebuilt);
        assertTrue(primaryRebuilt - fallbackBuilt >= Duration.ofSeconds(1).toNanos());
    }

    // ============================================================================
    // Source Parking
    // ============================================================================

    @Test
    public void terminalErrorFailsOverToNextSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer sends terminal error
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeTerminalErrorResult());

        // The second synchronizer works fine
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Integer> synchronizerCallQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                synchronizerCallQueue.offer(1);
                return new MockQueuedSynchronizer(firstSyncResults);
            },
            () -> {
                synchronizerCallQueue.offer(2);
                return new MockQueuedSynchronizer(secondSyncResults);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());

        // Wait for both synchronizers to be called
        Integer firstCall = synchronizerCallQueue.poll(2, TimeUnit.SECONDS);
        Integer secondCall = synchronizerCallQueue.poll(2, TimeUnit.SECONDS);

        assertNotNull("First synchronizer should be called", firstCall);
        assertNotNull("Second synchronizer should be called after first is parked", secondCall);
        assertEquals(Integer.valueOf(1), firstCall);
        assertEquals(Integer.valueOf(2), secondCall);

        // Expected status sequence:
        // 1. VALID when first synchronizer sends initial changeset
        // 2. Terminal error from first synchronizer (parks it)
        // 3. VALID when second synchronizer sends changeset
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(3, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 3 status updates", 3, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));
        // Note: terminal error might be suppressed or show as INTERRUPTED
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(2));

        // Wait for applies from both
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void terminalErrorParksSynchronizerAndRestartsItAfterUnparkTime() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // The first instance fails with a terminal error, and the second instance delivers data.
        BlockingQueue<FDv2SourceResult> firstInstanceResults = new LinkedBlockingQueue<>();
        firstInstanceResults.add(makeTerminalErrorResult());
        BlockingQueue<FDv2SourceResult> secondInstanceResults = new LinkedBlockingQueue<>();
        secondInstanceResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
        AtomicInteger buildCount = new AtomicInteger();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> buildCount.incrementAndGet() == 1
                ? new MockQueuedSynchronizer(firstInstanceResults)
                : new MockQueuedSynchronizer(secondInstanceResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system with its only synchronizer.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The parked synchronizer is built again after its unpark time, and its data initializes the data system.
        assertEquals(2, buildCount.get());
        assertTrue(dataSource.isInitialized());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void failedNextParksSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger buildCount = new AtomicInteger();

        // The first instance fails from next(), and the second instance delivers data.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> buildCount.incrementAndGet() == 1
                ? new MockSynchronizer(() -> {
                    throw new RuntimeException("next-boom");
                }, "throwing-sync")
                : new MockSynchronizer(
                    CompletableFuture.completedFuture(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
                    "throwing-sync")
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system with its only synchronizer.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The failing synchronizer is parked, and is built again after its unpark time.
        assertEquals(2, buildCount.get());
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN, "Synchronizer 'throwing-sync' is backing off for "));
    }

    @Test
    public void exceptionThrownFromNextParksSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger buildCount = new AtomicInteger();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                if (buildCount.incrementAndGet() == 1) {
                    // The first instance throws from next() instead of returning a future.
                    return new Synchronizer() {
                        @Override
                        public CompletableFuture<FDv2SourceResult> next() {
                            throw new RuntimeException("next-boom");
                        }

                        @Override
                        public void close() {
                        }
                    };
                }
                // The second instance delivers data.
                return new MockSynchronizer(
                    CompletableFuture.completedFuture(FDv2SourceResult.changeSet(makeChangeSet(true), null)));
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system with its only synchronizer.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The throwing synchronizer is parked, and is built again after its unpark time.
        assertEquals(2, buildCount.get());
        assertTrue(dataSource.isInitialized());
    }

    @Test
    public void constructionFailureParksSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger buildCount = new AtomicInteger();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                if (buildCount.incrementAndGet() == 1) {
                    // The first build fails.
                    throw new RuntimeException("build-boom");
                }
                // The second build delivers data.
                return new MockSynchronizer(
                    CompletableFuture.completedFuture(FDv2SourceResult.changeSet(makeChangeSet(true), null)));
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system with its only synchronizer.
        dataSource.start().get(5, TimeUnit.SECONDS);

        // The synchronizer that failed to build is parked, and is built again after its unpark time.
        assertEquals(2, buildCount.get());
        assertTrue(dataSource.isInitialized());
    }

    @Test
    public void constructionFailureSkipsInitializer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                throw new RuntimeException("build-boom");
            },
            () -> new MockInitializer(
                CompletableFuture.completedFuture(FDv2SourceResult.changeSet(makeChangeSet(true), null)))
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, ImmutableList.of(), null, sink, Thread.NORM_PRIORITY, logger);
        resourcesToClose.add(dataSource);

        // The initializer that failed to build is skipped, and the next initializer initializes the data system.
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(dataSource.isInitialized());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void unexpectedErrorThatEndsDataSourceThreadReportsOff() throws Exception {
        // Reporting the initializer error throws, which ends the data source thread.
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink() {
            @Override
            public void updateStatus(DataSourceStatusProvider.State newState, DataSourceStatusProvider.ErrorInfo errorInfo) {
                if (newState == DataSourceStatusProvider.State.INTERRUPTED) {
                    throw new RuntimeException("status-boom");
                }
                super.updateStatus(newState, errorInfo);
            }
        };

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                throw new RuntimeException("build-boom");
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, ImmutableList.of(), null, sink, Thread.NORM_PRIORITY, logger);
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);
        assertFalse(dataSource.isInitialized());
        assertEquals(DataSourceStatusProvider.State.OFF, sink.awaitStatus(2, TimeUnit.SECONDS));
        assertEquals(DataSourceStatusProvider.ErrorKind.UNKNOWN, sink.getLastError().getKind());
    }

    @Test
    public void unexpectedErrorThatEndsSynchronizerLoopReportsOff() throws Exception {
        // Reporting that all synchronizers are backing off throws, which ends the data source thread.
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink() {
            @Override
            public void updateStatus(DataSourceStatusProvider.State newState, DataSourceStatusProvider.ErrorInfo errorInfo) {
                if (newState == DataSourceStatusProvider.State.INTERRUPTED && errorInfo == null) {
                    throw new RuntimeException("status-boom");
                }
                super.updateStatus(newState, errorInfo);
            }
        };

        AtomicBoolean synchronizerClosed = new AtomicBoolean();
        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(makeTerminalErrorResult());
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults) {
                @Override
                public void close() {
                    synchronizerClosed.set(true);
                    super.close();
                }
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);
        assertFalse(dataSource.isInitialized());

        // INTERRUPTED from the terminal error, then OFF from the unexpected error.
        assertEquals(Arrays.asList(DataSourceStatusProvider.State.INTERRUPTED, DataSourceStatusProvider.State.OFF),
            sink.awaitStatuses(2, 2, TimeUnit.SECONDS));
        assertEquals(DataSourceStatusProvider.ErrorKind.UNKNOWN, sink.getLastError().getKind());
        assertTrue(synchronizerClosed.get());
    }

    @Test
    public void startCompletesWhenReportingUnexpectedErrorFails() throws Exception {
        // Every status update throws, so the data source thread ends and the OFF report also fails.
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink() {
            @Override
            public void updateStatus(DataSourceStatusProvider.State newState, DataSourceStatusProvider.ErrorInfo errorInfo) {
                throw new RuntimeException("status-boom");
            }
        };

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                throw new RuntimeException("build-boom");
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, ImmutableList.of(), null, sink, Thread.NORM_PRIORITY, logger);
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);
        assertFalse(dataSource.isInitialized());
    }

    @Test
    public void exceptionThrownFromRunSkipsInitializer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            // The first initializer throws from run() instead of returning a future.
            () -> new Initializer() {
                @Override
                public CompletableFuture<FDv2SourceResult> run() {
                    throw new RuntimeException("run-boom");
                }

                @Override
                public void close() {
                }
            },
            () -> new MockInitializer(
                CompletableFuture.completedFuture(FDv2SourceResult.changeSet(makeChangeSet(true), null)))
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, ImmutableList.of(), null, sink, Thread.NORM_PRIORITY, logger);
        resourcesToClose.add(dataSource);

        // The throwing initializer is skipped, and the next initializer initializes the data system.
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(dataSource.isInitialized());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }


    @Test
    public void resetThresholdMetReturnsParkDelayToBase() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger buildCount = new AtomicInteger();
        BlockingQueue<Long> buildTimes = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                buildTimes.offer(System.nanoTime());
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (buildCount.incrementAndGet() == 3) {
                    // The third instance reports that it met its reset threshold before it fails.
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null).withResetThresholdMet());
                }
                // Every instance fails with a terminal error.
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(10),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system, and record when the synchronizer is built for the third and fourth times.
        dataSource.start();
        buildTimes.poll(5, TimeUnit.SECONDS);
        buildTimes.poll(5, TimeUnit.SECONDS);
        Long thirdBuild = buildTimes.poll(5, TimeUnit.SECONDS);
        Long fourthBuild = buildTimes.poll(5, TimeUnit.SECONDS);

        // After the reset, the park is at most the base delay. Without the reset, it would be at least twice the base.
        assertNotNull(fourthBuild);
        long parkMillis = TimeUnit.NANOSECONDS.toMillis(fourthBuild - thirdBuild);
        assertTrue("park lasted " + parkMillis + "ms", parkMillis < 200);
    }

    @Test
    public void fallbackWithNoOtherAvailableSynchronizerKeepsCurrentSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger secondaryBuildCount = new AtomicInteger();
        IterableAsyncQueue<FDv2SourceResult> secondaryResults = new IterableAsyncQueue<>();
        secondaryResults.put(makeInterruptedResult());

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The primary synchronizer fails, so it is parked for the rest of the test.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            },
            // The first instance of the secondary synchronizer reports that it is interrupted.
            () -> secondaryBuildCount.incrementAndGet() == 1
                ? new MockQueuedSynchronizer(secondaryResults)
                : new MockQueuedSynchronizer(new IterableAsyncQueue<>())
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofMillis(10),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system. After the fallback condition of the secondary synchronizer is met, send a change set
        // to the instance of the secondary synchronizer that was already running.
        dataSource.start();
        executor.schedule(
            () -> secondaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
            60,
            TimeUnit.MILLISECONDS);

        // The data system applies the change set, so it kept that instance.
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(1, sink.getApplyCount());
        assertEquals(1, secondaryBuildCount.get());
    }

    @Test
    public void unparkWhileCurrentSynchronizerIsHealthyKeepsIt() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger primaryBuildCount = new AtomicInteger();
        IterableAsyncQueue<FDv2SourceResult> secondaryResults = new IterableAsyncQueue<>();
        secondaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The primary synchronizer fails, so it is parked briefly.
            () -> {
                primaryBuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            },
            // The secondary synchronizer delivers data and stays healthy.
            () -> new MockQueuedSynchronizer(secondaryResults)
        );

        // The primary synchronizer is parked for 25-50ms. The fallback and recovery timeouts are too long to matter.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(50),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system, and send another change set after the primary synchronizer unparks.
        dataSource.start();
        executor.schedule(
            () -> secondaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
            100,
            TimeUnit.MILLISECONDS);

        // The data system applies both change sets, and does not start the primary synchronizer again.
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount());
        assertEquals(1, primaryBuildCount.get());
    }

    @Test
    public void fallbackSwitchesWhenParkedSynchronizerUnparks() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger primaryBuildCount = new AtomicInteger();
        AtomicInteger secondaryBuildCount = new AtomicInteger();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first instance of the primary synchronizer fails, and the second instance delivers data.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(primaryBuildCount.incrementAndGet() == 1
                    ? makeTerminalErrorResult()
                    : FDv2SourceResult.changeSet(makeChangeSet(true), null));
                return new MockQueuedSynchronizer(results);
            },
            // The secondary synchronizer reports that it is interrupted.
            () -> {
                secondaryBuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeInterruptedResult());
                return new MockQueuedSynchronizer(results);
            }
        );

        // The fallback condition is met after 10ms, and the primary synchronizer unparks after 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofMillis(10),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // When the primary synchronizer unparks, the data system falls back to it and applies its data.
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(2, primaryBuildCount.get());
        assertEquals(1, secondaryBuildCount.get());
    }

    @Test
    public void changeSetAfterFallbackIsMetPreventsSwitchAtUnpark() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger primaryBuildCount = new AtomicInteger();
        IterableAsyncQueue<FDv2SourceResult> secondaryResults = new IterableAsyncQueue<>();
        secondaryResults.put(makeInterruptedResult());

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The primary synchronizer fails, so it is parked briefly.
            () -> {
                primaryBuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            },
            // The secondary synchronizer reports that it is interrupted.
            () -> new MockQueuedSynchronizer(secondaryResults)
        );

        // The fallback condition is met after 10ms, and the primary synchronizer unparks after 80-160ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofMillis(10),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(160),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system, send a change set after the fallback is met, and another after the unpark.
        dataSource.start();
        executor.schedule(
            () -> secondaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
            50,
            TimeUnit.MILLISECONDS);
        executor.schedule(
            () -> secondaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
            210,
            TimeUnit.MILLISECONDS);

        // The data system applies both change sets, and does not start the primary synchronizer again.
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount());
        assertEquals(1, primaryBuildCount.get());
    }

    @Test
    public void recoveryWithPreferredSynchronizerParkedWaitsForItsUnpark() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger primaryBuildCount = new AtomicInteger();
        AtomicInteger secondaryBuildCount = new AtomicInteger();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first instance of the primary synchronizer fails, and the second instance delivers data.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(primaryBuildCount.incrementAndGet() == 1
                    ? makeTerminalErrorResult()
                    : FDv2SourceResult.changeSet(makeChangeSet(true), null));
                return new MockQueuedSynchronizer(results);
            },
            // The secondary synchronizer delivers data and stays healthy.
            () -> {
                secondaryBuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
                return new MockQueuedSynchronizer(results);
            }
        );

        // The recovery condition is met after 50ms, and the primary synchronizer unparks after 100-200ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofMillis(50),
            /* parkInitialDelay= */ Duration.ofMillis(200),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // When the primary synchronizer unparks, the data system recovers to it and applies its data.
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, primaryBuildCount.get());
        assertEquals(1, secondaryBuildCount.get());
    }

    @Test
    public void changeSetDuringInterruptionRestartsFallbackTimeout() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        IterableAsyncQueue<FDv2SourceResult> primaryResults = new IterableAsyncQueue<>();
        primaryResults.put(makeInterruptedResult());
        BlockingQueue<Long> secondaryBuildTimes = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The primary synchronizer reports that it is interrupted.
            () -> new MockQueuedSynchronizer(primaryResults),
            // The secondary synchronizer records when it is built.
            () -> {
                secondaryBuildTimes.offer(System.nanoTime());
                return new MockQueuedSynchronizer(new IterableAsyncQueue<>());
            }
        );

        // The fallback timeout is 100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofMillis(100),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system. Before the fallback timeout, the primary delivers a change set and is interrupted again.
        long start = System.nanoTime();
        dataSource.start();
        executor.schedule(
            () -> primaryResults.put(FDv2SourceResult.changeSet(makeChangeSet(true), null)),
            50,
            TimeUnit.MILLISECONDS);
        executor.schedule(() -> primaryResults.put(makeInterruptedResult()), 90, TimeUnit.MILLISECONDS);

        // The data system falls back a full timeout after the second interruption, not at the original deadline.
        Long secondaryBuild = secondaryBuildTimes.poll(2, TimeUnit.SECONDS);
        assertNotNull(secondaryBuild);
        long fallbackMillis = TimeUnit.NANOSECONDS.toMillis(secondaryBuild - start);
        assertTrue("fell back after " + fallbackMillis + "ms", fallbackMillis >= 150);
    }

    // A synchronizer that shuts down without being closed is parked, like one with any other unexpected failure.
    @Test
    public void unpromptedShutdownParksSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger buildCount = new AtomicInteger();

        // The first instance shuts down, and the second instance delivers data.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(buildCount.incrementAndGet() == 1
                    ? FDv2SourceResult.shutdown()
                    : FDv2SourceResult.changeSet(makeChangeSet(true), null));
                return new MockQueuedSynchronizer(results);
            }
        );

        // The synchronizer is parked for 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start().get(2, TimeUnit.SECONDS);

        // The synchronizer is built again after its unpark time, and its data initializes the data system.
        assertEquals(2, buildCount.get());
        assertTrue(dataSource.isInitialized());
    }

    // While every synchronizer is parked, the synchronizer that was parked last is stopped.
    @Test
    public void parkedSynchronizerIsClosedWhileAllSynchronizersAreParked() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CountDownLatch closed = new CountDownLatch(1);

        // The only synchronizer fails with a terminal error, and records when it is closed.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results) {
                    @Override
                    public void close() {
                        closed.countDown();
                        super.close();
                    }
                };
            }
        );

        // The synchronizer is parked for much longer than the test.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // The parked synchronizer is closed while it waits for its unpark time.
        assertTrue(closed.await(1, TimeUnit.SECONDS));
    }

    @Test
    public void allSynchronizersParkedRestartsAfterEarliestUnparkTime() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Every instance of every synchronizer fails with a terminal error.
        BlockingQueue<Integer> buildOrder = new LinkedBlockingQueue<>();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                buildOrder.offer(1);
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            },
            () -> {
                buildOrder.offer(2);
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            },
            () -> {
                buildOrder.offer(3);
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system, and wait for each synchronizer to be built and then for one more build.
        dataSource.start();
        Integer firstBuild = buildOrder.poll(2, TimeUnit.SECONDS);
        Integer secondBuild = buildOrder.poll(2, TimeUnit.SECONDS);
        Integer thirdBuild = buildOrder.poll(2, TimeUnit.SECONDS);
        Integer buildAfterAllParked = buildOrder.poll(2, TimeUnit.SECONDS);

        // The synchronizers fail over in order, and a parked synchronizer starts again after all of them are parked.
        assertEquals(Integer.valueOf(1), firstBuild);
        assertEquals(Integer.valueOf(2), secondBuild);
        assertEquals(Integer.valueOf(3), thirdBuild);
        assertNotNull(buildAfterAllParked);

        // Each park reports INTERRUPTED.
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(3, 2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList(
            DataSourceStatusProvider.State.INTERRUPTED,
            DataSourceStatusProvider.State.INTERRUPTED,
            DataSourceStatusProvider.State.INTERRUPTED), statuses);
    }

    // ============================================================================
    // Disabled Source Prevention
    // ============================================================================

    @Test
    public void disabledDataSourceCannotTriggerActions() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer that we'll close and try to trigger
        AtomicReference<MockQueuedSynchronizer> firstSyncRef = new AtomicReference<>();
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeTerminalErrorResult());

        // Second synchronizer
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                MockQueuedSynchronizer sync = new MockQueuedSynchronizer(firstSyncResults);
                firstSyncRef.set(sync);
                return sync;
            },
            () -> new MockQueuedSynchronizer(secondSyncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for synchronizers to run and switch
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        int applyCountAfterSwitch = sink.getApplyCount();

        // Try to send more data from the first (now closed) synchronizer
        MockQueuedSynchronizer firstSync = firstSyncRef.get();
        if (firstSync != null) {
            firstSync.addResult(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        }

        // Wait to ensure closed synchronizer's results aren't processed
        try {
            sink.awaitApplyCount(applyCountAfterSwitch + 1, 500, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // Timeout expected
        }

        // Apply count should not have increased from the closed synchronizer
        assertEquals(applyCountAfterSwitch, sink.getApplyCount());
    }

    // ============================================================================
    // Disposal and Cleanup
    // ============================================================================

    @Test
    public void disposeCompletesStartFuture() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer that never completes
        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Expected status: VALID when synchronizer sends initial changeset
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        dataSource.close();

        assertTrue(startFuture.isDone());

        statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.OFF, statuses.get(0));
    }

    @Test
    public void noSourcesProvidedCompletesImmediately() throws Exception{
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Expected status: VALID (no sources but data source initializes immediately)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        assertTrue(dataSource.isInitialized());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    // ============================================================================
    // Thread Safety and Concurrency
    // ============================================================================

    @Test
    public void startFutureCompletesExactlyOnce() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(synchronizerFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        // Multiple completions would throw, so if we get here, it's working correctly
    }

    @Test
    public void concurrentCloseAndStartHandledSafely() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();

        // Close immediately after starting
        dataSource.close();

        // Should not throw or hang
        startFuture.get(2, TimeUnit.SECONDS);
    }

    @Test
    public void multipleStartCallsEventuallyComplete() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture1 = dataSource.start();
        Future<Void> startFuture2 = dataSource.start();
        Future<Void> startFuture3 = dataSource.start();

        // All calls should complete successfully (even if they return different Future wrappers)
        startFuture1.get(2, TimeUnit.SECONDS);
        startFuture2.get(2, TimeUnit.SECONDS);
        startFuture3.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
    }

    @Test
    public void isInitializedThreadSafe() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        dataSource.start();

        // Call isInitialized from multiple threads
        CountDownLatch latch = new CountDownLatch(10);
        for (int i = 0; i < 10; i++) {
            new Thread(() -> {
                try {
                    dataSource.isInitialized();
                } finally {
                    latch.countDown();
                }
            }).start();
        }

        assertTrue(latch.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void dataSourceUpdatesApplyThreadSafe() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        for (int i = 0; i < 10; i++) {
            syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        }

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for all applies to process
        sink.awaitApplyCount(10, 2, TimeUnit.SECONDS);

        // Should have received multiple applies without error
        assertTrue(sink.getApplyCount() >= 10);
    }

    // ============================================================================
    // Exception Handling
    // ============================================================================

    @Test
    public void initializerThrowsExecutionException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> badFuture = new CompletableFuture<>();
        badFuture.completeExceptionally(new RuntimeException("Execution exception"));

        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(badFuture),
            () -> new MockInitializer(goodFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void initializerThrowsInterruptedException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        AtomicBoolean firstCalled = new AtomicBoolean(false);
        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                firstCalled.set(true);
                return new MockInitializer(() -> {
                    throw new InterruptedException("Interrupted");
                });
            },
            () -> new MockInitializer(goodFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(firstCalled.get());
        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void initializerThrowsCancellationException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> cancelledFuture = new CompletableFuture<>();
        cancelledFuture.cancel(true);

        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(cancelledFuture),
            () -> new MockInitializer(goodFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void synchronizerNextThrowsExecutionException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        CompletableFuture<FDv2SourceResult> badFuture = new CompletableFuture<>();
        badFuture.completeExceptionally(new RuntimeException("Execution exception"));

        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(badFuture),
            () -> new MockSynchronizer(goodFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void synchronizerNextThrowsInterruptedException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        AtomicBoolean firstCalled = new AtomicBoolean(false);
        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                firstCalled.set(true);
                return new MockSynchronizer(() -> {
                    throw new InterruptedException("Interrupted");
                });
            },
            () -> new MockSynchronizer(goodFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(firstCalled.get());
        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    @Test
    public void synchronizerNextThrowsCancellationException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        CompletableFuture<FDv2SourceResult> cancelledFuture = new CompletableFuture<>();
        cancelledFuture.cancel(true);

        CompletableFuture<FDv2SourceResult> goodFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(cancelledFuture),
            () -> new MockSynchronizer(goodFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
    }

    // ============================================================================
    // Resource Management
    // ============================================================================

    @Test
    public void closeWithoutStartDoesNotHang() {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        dataSource.close();

        // Test passes if we reach here without hanging
    }

    @Test
    public void closeAfterInitializersCompletesImmediately() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        dataSource.close();

    }

    @Test
    public void closeWhileSynchronizerRunningShutdownsSource() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        AtomicBoolean synchronizerClosed = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults) {
                @Override
                public void close() {
                    synchronizerClosed.set(true);
                    super.close();
                }
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        dataSource.close();

        assertTrue(synchronizerClosed.get());
    }

    @Test
    public void multipleCloseCallsAreIdempotent() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        dataSource.close();
        dataSource.close();
        dataSource.close();

        // Test passes if we reach here without throwing
    }

    @Test
    public void closingDataSourceDuringInitializationReportsOffWithoutErrors() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = new CompletableFuture<>();


        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();

        // Close the data source - this sets closed=true
        dataSource.close();
        // Result shouldn't be used.
//        initializerFuture.complete(FDv2SourceResult.changeSet(makeChangeSet(true), false));

        // Wait for start future (completes when exhaustion happens)
        startFuture.get(2, TimeUnit.SECONDS);
        System.out.println("Start future completed");

        // Wait for the OFF status to be reported
        DataSourceStatusProvider.State status = sink.awaitStatus(2, TimeUnit.SECONDS);
        assertNotNull("Should receive status update", status);
        assertEquals(DataSourceStatusProvider.State.OFF, status);

        // The data source should report OFF with null error because it was closed
        assertNull("Error should be null when closed data source exhausts initializers", sink.getLastError());
        assertFalse(dataSource.isInitialized());
    }

    @Test
    public void dataSourceClosedDuringSynchronizationReportsOffWithoutError() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer that emits a changeset to initialize, then waits.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
                return new MockQueuedSynchronizer(results);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Close the data source - this sets closed=true
        dataSource.close();

        // Expected status sequence:
        // 1. VALID (from first synchronizer's changeset)
        // 4. OFF (from exhaustion, with null error because closed=true)
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(2, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 4 status updates", 2, statuses.size());

        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));
        assertEquals(DataSourceStatusProvider.State.OFF, statuses.get(1));

        assertNull("Error should be null when closed data source exhausts synchronizers", sink.getLastError());
        assertTrue(dataSource.isInitialized());  // Was initialized before close
    }

    // A status that the data source reports while it closes does not replace OFF.
    @Test
    public void closeWhileReportingStatusEndsWithOff() throws Exception {
        CountDownLatch interruptedReporting = new CountDownLatch(1);
        CountDownLatch finishReporting = new CountDownLatch(1);
        CountDownLatch offReported = new CountDownLatch(1);

        // The sink holds the run thread inside the first INTERRUPTED report until the test releases it.
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink() {
            @Override
            public void updateStatus(DataSourceStatusProvider.State newState, DataSourceStatusProvider.ErrorInfo errorInfo) {
                if (newState == DataSourceStatusProvider.State.INTERRUPTED && interruptedReporting.getCount() > 0) {
                    interruptedReporting.countDown();
                    try {
                        finishReporting.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.updateStatus(newState, errorInfo);
                if (newState == DataSourceStatusProvider.State.OFF) {
                    offReported.countDown();
                }
            }
        };

        // The synchronizer reports an interruption.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeInterruptedResult());
                return new MockQueuedSynchronizer(results);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data source, close it while it reports INTERRUPTED, and then let it finish the report.
        dataSource.start();
        assertTrue(interruptedReporting.await(2, TimeUnit.SECONDS));
        Future<?> closeFuture = executor.submit(dataSource::close);
        offReported.await(500, TimeUnit.MILLISECONDS);
        finishReporting.countDown();
        closeFuture.get(5, TimeUnit.SECONDS);

        // The last status is OFF.
        assertEquals(DataSourceStatusProvider.State.OFF, sink.getLastState());
    }

    @Test
    public void closeInterruptsConditionWaiting() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(makeInterruptedResult());
        // Don't add more, so it waits on condition

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Close while condition is waiting
        dataSource.close();

        // Test passes if we reach here without hanging
    }

    // ============================================================================
    // Active Source Management
    // ============================================================================

    @Test
    public void setActiveSourceReturnsShutdownStatus() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        AtomicBoolean shutdownDetected = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture) {
                @Override
                public CompletableFuture<FDv2SourceResult> run() {
                    // This won't be called because close() is called first
                    return super.run();
                }
            }
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        dataSource.close();
        Future<Void> startFuture = dataSource.start();

        // Should complete without hanging since shutdown was already called
        startFuture.get(2, TimeUnit.SECONDS);
        // Test passes if we reach here - shutdown was handled
    }

    @Test
    public void activeSourceClosedWhenSwitchingSynchronizers() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeTerminalErrorResult());

        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        AtomicBoolean firstSyncClosed = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults) {
                @Override
                public void close() {
                    firstSyncClosed.set(true);
                    super.close();
                }
            },
            () -> new MockQueuedSynchronizer(secondSyncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for both synchronizers to run (switch happens after the first sends terminal error)
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);

        assertTrue(firstSyncClosed.get());
    }

    // A synchronizer that shuts down by itself is parked with an error that describes the shutdown.
    @Test
    public void synchronizerShutdownByItselfReportsError() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CountDownLatch secondSyncStarted = new CountDownLatch(1);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first synchronizer shuts down by itself.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.shutdown());
                return new MockQueuedSynchronizer(results);
            },
            // The second synchronizer records when it starts.
            () -> {
                secondSyncStarted.countDown();
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data source, and wait until it moves on to the second synchronizer.
        dataSource.start();
        assertTrue(secondSyncStarted.await(2, TimeUnit.SECONDS));

        // The data source reported INTERRUPTED with an error.
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, sink.getLastState());
        assertNotNull(sink.getLastError());
    }

    // A synchronizer that throws from close does not stop the data source from starting the next synchronizer.
    @Test
    public void exceptionFromSynchronizerCloseDoesNotStopSynchronization() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CountDownLatch secondSyncStarted = new CountDownLatch(1);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first synchronizer reports a terminal error, and throws when the data source closes it.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(results) {
                    @Override
                    public void close() {
                        throw new IllegalStateException("close failed");
                    }
                };
            },
            // The second synchronizer records when it starts.
            () -> {
                secondSyncStarted.countDown();
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data source.
        dataSource.start();

        // The data source starts the second synchronizer.
        assertTrue(secondSyncStarted.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void activeSourceClosedOnShutdown() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        AtomicBoolean syncClosed = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults) {
                @Override
                public void close() {
                    syncClosed.set(true);
                    super.close();
                }
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        dataSource.close();

        assertTrue(syncClosed.get());
    }

    @Test
    public void setActiveSourceOnInitializerChecksShutdown() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CountDownLatch initializerStarted = new CountDownLatch(1);
        CompletableFuture<FDv2SourceResult> slowResult = new CompletableFuture<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(() -> {
                initializerStarted.countDown();
                // Wait for the future to complete (will be completed by shutdown check)
                try {
                    return slowResult.get(2, TimeUnit.SECONDS);
                } catch (Exception e) {
                    return FDv2SourceResult.changeSet(makeChangeSet(true), null);
                }
            })
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));

        Future<Void> startFuture = dataSource.start();

        // Wait for initializer to start
        assertTrue(initializerStarted.await(2, TimeUnit.SECONDS));

        // Close while the initializer is running
        dataSource.close();

        // Complete the future so initializer can finish
        slowResult.complete(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        // Wait for the start method to complete
        startFuture.get(2, TimeUnit.SECONDS);

        // Test passes if we reach here - shutdown handled gracefully
    }

    // ============================================================================
    // Synchronizer State Transitions
    // ============================================================================

    @Test
    public void parkedSynchronizerSkippedInRotation() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First: terminal error (parked)
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(makeTerminalErrorResult());

        // Second: works
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        // Third: works
        BlockingQueue<FDv2SourceResult> thirdSyncResults = new LinkedBlockingQueue<>();
        thirdSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        AtomicInteger firstCallCount = new AtomicInteger(0);
        AtomicInteger secondCallCount = new AtomicInteger(0);
        AtomicInteger thirdCallCount = new AtomicInteger(0);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                firstCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(firstSyncResults);
            },
            () -> {
                secondCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(secondSyncResults);
            },
            () -> {
                thirdCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(thirdSyncResults);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertEquals(1, firstCallCount.get()); // Called once, then parked
        assertTrue(secondCallCount.get() >= 1); // Called
    }

    @Test
    public void recoveryResetsToFirstAvailableSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer: send data, then INTERRUPTED
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeInterruptedResult());

        // Second synchronizer: send data
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        AtomicInteger firstCallCount = new AtomicInteger(0);
        AtomicInteger secondCallCount = new AtomicInteger(0);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                firstCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(firstSyncResults);
            },
            () -> {
                secondCallCount.incrementAndGet();
                return new MockQueuedSynchronizer(secondSyncResults);
            }
        );

        // Short recovery timeout
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(2),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for 3 applies with enough time for recovery (2s) + overhead
        sink.awaitApplyCount(3, 5, TimeUnit.SECONDS);

        // Should have called first synchronizer again after recovery
        assertTrue(firstCallCount.get() >= 2 || secondCallCount.get() >= 1);
    }

    @Test
    public void fallbackMovesToNextSynchronizer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First: send INTERRUPTED to trigger fallback
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();
        firstSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstSyncResults.add(makeInterruptedResult());

        // Second: works
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> secondCalledQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults),
            () -> {
                secondCalledQueue.offer(true);
                return new MockQueuedSynchronizer(secondSyncResults);
            }
        );

        // Short fallback timeout
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(3, TimeUnit.SECONDS);

        // Wait for the second synchronizer to be called after fallback timeout
        Boolean secondCalled = secondCalledQueue.poll(3, TimeUnit.SECONDS);
        assertNotNull("Second synchronizer should be called after fallback", secondCalled);
    }

    @Test
    public void fallbackMovesToNextSynchronizerWhenNoDataArrivesBeforeInitializationTimeout() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First: sends nothing
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();

        // Second: works
        BlockingQueue<FDv2SourceResult> secondSyncResults = new LinkedBlockingQueue<>();
        secondSyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> secondCalledQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults),
            () -> {
                secondCalledQueue.offer(true);
                return new MockQueuedSynchronizer(secondSyncResults);
            }
        );

        // Long fallback timeout, short initialization fallback timeout
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofMillis(100),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        dataSource.start();

        // Wait for the second synchronizer to be called after the initialization fallback timeout
        Boolean secondCalled = secondCalledQueue.poll(3, TimeUnit.SECONDS);
        assertNotNull("Second synchronizer should be called after the initialization fallback timeout", secondCalled);
    }

    @Test
    public void noFallbackAfterInitializationTimeoutWhenInitializerProvidedData() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        // First: sends nothing
        BlockingQueue<FDv2SourceResult> firstSyncResults = new LinkedBlockingQueue<>();

        BlockingQueue<Boolean> secondCalledQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(firstSyncResults),
            () -> {
                secondCalledQueue.offer(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofMillis(100),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // The data system has data from the initializer, so the first synchronizer keeps running
        Boolean secondCalled = secondCalledQueue.poll(500, TimeUnit.MILLISECONDS);
        assertNull("Second synchronizer should not be called once the data system has data", secondCalled);
    }

    // ============================================================================
    // Condition Lifecycle
    // ============================================================================

    @Test
    public void conditionsInformedOfAllResults() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(makeInterruptedResult());
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(10),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(20),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // All results should be processed
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertTrue(sink.getApplyCount() >= 2);
    }

    @Test
    public void conditionFutureNeverCompletesWhenNoConditions() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(1),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(2),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Should process both ChangeSet results without condition interruption
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertTrue(sink.getApplyCount() >= 2);
    }

    // ============================================================================
    // Data Flow Verification
    // ============================================================================

    @Test
    public void changeSetAppliedToDataSourceUpdates() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertEquals(1, sink.getApplyCount());
        assertNotNull(sink.getLastChangeSet());
    }

    @Test
    public void multipleChangeSetsAppliedInOrder() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for all 3 ChangeSets to be applied
        sink.awaitApplyCount(3, 2, TimeUnit.SECONDS);

        assertEquals(3, sink.getApplyCount());
    }

    @Test
    public void selectorNonEmptyCompletesInitialization() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> firstInitializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );

        BlockingQueue<Boolean> secondInitializerCalledQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(firstInitializerFuture),
            () -> {
                secondInitializerCalledQueue.offer(true);
                return new MockInitializer(CompletableFuture.completedFuture(
                    FDv2SourceResult.changeSet(makeChangeSet(false), null)
                ));
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, ImmutableList.of(), null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());

        // Second initializer should not be called since first had non-empty selector
        Boolean secondInitializerCalled = secondInitializerCalledQueue.poll(500, TimeUnit.MILLISECONDS);
        assertNull("Second initializer should not be called when first returns non-empty selector", secondInitializerCalled);
    }

    @Test
    public void initializerChangeSetWithoutSelectorCompletesIfLastInitializer() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // A single initializer applied a full payload without a selector and there are no
        // synchronizers, so once the initializer chain exhausts the applied data is enough to
        // mark the data source VALID and complete startFuture.
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(1, 2, TimeUnit.SECONDS);
        assertEquals("Should receive 1 status update", 1, statuses.size());
        assertEquals(DataSourceStatusProvider.State.VALID, statuses.get(0));

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
    }

    @Test
    public void synchronizerChangeSetAlwaysCompletesStartFuture() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockSynchronizer(synchronizerFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
    }

    // ============================================================================
    // Status Result Handling
    // ============================================================================

    @Test
    public void goodbyeStatusHandledGracefully() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.goodbye("server-requested", null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for applies to be processed
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertTrue(sink.getApplyCount() >= 2);
    }

    @Test
    public void shutdownStatusExitsImmediately() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.shutdown());

        AtomicBoolean secondSynchronizerCalled = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults),
            () -> {
                secondSynchronizerCalled.set(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for first synchronizer's apply
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);

        // Verify the second synchronizer was not called (SHUTDOWN exits immediately)
        assertFalse(secondSynchronizerCalled.get());
    }

    @Test
    public void fdv1FallbackFlagHonored() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))); // FDv1 fallback

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        // TODO: Verify FDv1 fallback behavior when implemented
    }

    // ============================================================================
    // Edge Cases and Initialization
    // ============================================================================

    @Test
    public void emptyInitializerListSkipsToSynchronizers() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        AtomicBoolean synchronizerCalled = new AtomicBoolean(false);
        CompletableFuture<FDv2SourceResult> synchronizerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                synchronizerCalled.set(true);
                return new MockSynchronizer(synchronizerFuture);
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        assertTrue(synchronizerCalled.get());
        assertTrue(dataSource.isInitialized());
    }

    @Test
    public void startedFlagPreventsMultipleRuns() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        AtomicInteger runCount = new AtomicInteger(0);

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> {
                runCount.incrementAndGet();
                return new MockInitializer(CompletableFuture.completedFuture(
                    FDv2SourceResult.changeSet(makeChangeSet(true), null)
                ));
            }
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of();

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        Future<Void> startFuture1 = dataSource.start();
        Future<Void> startFuture2 = dataSource.start();
        Future<Void> startFuture3 = dataSource.start();

        // Wait for all start futures to complete
        // The data sources use Future<Void> instead of CompletableFuture<Void>, so we cannot use CompletableFuture.allOf.
        startFuture1.get(2, TimeUnit.SECONDS);
        startFuture2.get(2, TimeUnit.SECONDS);
        startFuture3.get(2, TimeUnit.SECONDS);

        // Verify initializer was only called once despite multiple start() calls
        assertEquals(1, runCount.get());
    }

    @Test
    public void startBeforeRunCompletesAllComplete() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Call start multiple times before completion
        Future<Void> future1 = dataSource.start();
        Future<Void> future2 = dataSource.start();

        // Both should complete successfully
        future1.get(2, TimeUnit.SECONDS);
        future2.get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
    }

    // ============================================================================
    // Data Source Status Tests
    // ============================================================================

    @Test
    public void statusTransitionsToValidAfterInitialization() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initializerFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), null)
        );

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initializerFuture)
        );

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            ImmutableList.of(),
            null,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        DataSourceStatusProvider.State status = sink.awaitStatus(2, TimeUnit.SECONDS);
        assertNotNull("Should receive status update", status);
        assertEquals(DataSourceStatusProvider.State.VALID, status);
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        assertNull("Should not have error when VALID", sink.getLastError());
    }

    @Test
    public void statusIncludesErrorInfoOnFailure() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer that sends terminal error
        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.terminalError(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
                401,
                "Unauthorized",
                Instant.now()
            ),
            null
        ));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        // Start the data system with a synchronizer that fails with a 401.
        dataSource.start();
        DataSourceStatusProvider.State status = sink.awaitStatus(2, TimeUnit.SECONDS);

        // The data system reports INTERRUPTED with the error from the synchronizer.
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, status);
        assertNotNull("Should have error info", sink.getLastError());
        assertEquals(DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE, sink.getLastError().getKind());
        assertEquals(401, sink.getLastError().getStatusCode());
    }

    @Test
    public void statusRemainsValidDuringSynchronizerOperation() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer that sends multiple changesets
        BlockingQueue<FDv2SourceResult> syncResults = new LinkedBlockingQueue<>();
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        syncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(syncResults)
        );

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for all changesets to be applied
        sink.awaitApplyCount(3, 2, TimeUnit.SECONDS);

        // Status should be VALID throughout
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        assertEquals(3, sink.getApplyCount());
    }

    @Test
    public void statusStaysInterruptedWhileOnlySynchronizerIsParked() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // The first instance sends a changeset and then a terminal error. Later instances send nothing.
        BlockingQueue<FDv2SourceResult> firstInstanceResults = new LinkedBlockingQueue<>();
        firstInstanceResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        firstInstanceResults.add(FDv2SourceResult.terminalError(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.NETWORK_ERROR,
                500,
                "Server error",
                Instant.now()
            ),
            null
        ));
        AtomicInteger buildCount = new AtomicInteger();
        BlockingQueue<Integer> builds = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                int build = buildCount.incrementAndGet();
                builds.offer(build);
                return build == 1
                    ? new MockQueuedSynchronizer(firstInstanceResults)
                    : new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        // Start the data system, and wait until the parked synchronizer is built again.
        dataSource.start();
        Integer firstBuild = builds.poll(2, TimeUnit.SECONDS);
        Integer rebuild = builds.poll(2, TimeUnit.SECONDS);

        // The status goes from VALID to INTERRUPTED, and stays INTERRUPTED through the park.
        assertEquals(Integer.valueOf(1), firstBuild);
        assertEquals(Integer.valueOf(2), rebuild);
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(2, 2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList(
            DataSourceStatusProvider.State.VALID,
            DataSourceStatusProvider.State.INTERRUPTED), statuses);
        assertEquals(DataSourceStatusProvider.State.INTERRUPTED, sink.getLastState());
    }

    // ============================================================================
    // FDv1 Fallback Tests
    // ============================================================================

    @Test
    public void fdv1FallbackActivatesWhenFlagSet() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer sends a result with FDv1 fallback flag set
        BlockingQueue<FDv2SourceResult> fdv2SyncResults = new LinkedBlockingQueue<>();
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))); // FDv1 fallback triggered

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(fdv2SyncResults)
        );

        // Create FDv1 fallback synchronizer
        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for FDv1 to be called
        Boolean fdv1Called = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback synchronizer should be activated", fdv1Called);

        // Wait for changesets from both FDv2 and FDv1
        sink.awaitApplyCount(3, 2, TimeUnit.SECONDS);
        assertTrue("Should have at least 2 changesets", sink.getApplyCount() >= 2);
    }

    @Test
    public void fdv1FallbackSynchronizerIsParkedAndRestartedDuringDirectedFallback() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv1BuildCount = new AtomicInteger();

        // The FDv2 synchronizer reports an interruption that carries the FDv1 fallback directive.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.interrupted(
                    new DataSourceStatusProvider.ErrorInfo(
                        DataSourceStatusProvider.ErrorKind.NETWORK_ERROR, 500, null, Instant.now()),
                    new FDv1Fallback(null)));
                return new MockQueuedSynchronizer(results);
            }
        );

        // The first instance of the FDv1 fallback synchronizer fails, and the second instance delivers data.
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
            results.add(fdv1BuildCount.incrementAndGet() == 1
                ? makeTerminalErrorResult()
                : FDv2SourceResult.changeSet(makeChangeSet(true), null));
            return new MockQueuedSynchronizer(results);
        };

        // The FDv1 fallback synchronizer is parked for 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, fdv1Fallback, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // The FDv1 fallback synchronizer is built again after its unpark time, and its data is applied.
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(1, sink.getApplyCount());
        assertEquals(2, fdv1BuildCount.get());
    }

    @Test
    public void fdv1FallbackNotCalledWithoutFlag() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer sends normal results without FDv1 fallback flag
        BlockingQueue<FDv2SourceResult> fdv2SyncResults = new LinkedBlockingQueue<>();
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(fdv2SyncResults)
        );

        // Create FDv1 fallback synchronizer
        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait to see if FDv1 gets called (it shouldn't)
        Boolean fdv1Called = fdv1CalledQueue.poll(500, TimeUnit.MILLISECONDS);
        assertNull("FDv1 fallback should not be activated without flag", fdv1Called);

        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertEquals(2, sink.getApplyCount());
    }

    @Test
    public void fdv1FallbackWorksAfterInterruption() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer sends data, then INTERRUPTED with fallback flag
        BlockingQueue<FDv2SourceResult> fdv2SyncResults = new LinkedBlockingQueue<>();
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv2SyncResults.add(FDv2SourceResult.interrupted(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.NETWORK_ERROR,
                500,
                "Network error",
                Instant.now()
            ),
            new FDv1Fallback(null)
        ));

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(fdv2SyncResults)
        );

        // Create FDv1 fallback synchronizer that sends data
        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for FDv1 to be called
        Boolean fdv1Called = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback should be activated after interruption with flag", fdv1Called);

        // Wait for changesets from both FDv2 and FDv1
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertTrue("Should have at least 2 changesets", sink.getApplyCount() >= 2);
    }

    // Synchronizer-phase analogue of the initializer recovery path: when a synchronizer signals FDv1 fallback but no
    // FDv1 fallback synchronizer is configured, the data system reports INTERRUPTED, runs no synchronizer until the
    // fallback TTL ends, and then restarts the FDv2 synchronizers.
    @Test
    public void fdv1FallbackOnSynchronizerWithoutFDv1ConfiguredRecoversAfterTTL() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger firstSyncBuildCount = new AtomicInteger();
        AtomicBoolean secondSyncCalled = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first instance sends a payload, then one with the directive. The second sends a payload.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (firstSyncBuildCount.incrementAndGet() == 1) {
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null)));
                } else {
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
                }
                return new MockQueuedSynchronizer(results);
            },
            // The second synchronizer must never run.
            () -> {
                secondSyncCalled.set(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        // No FDv1 fallback synchronizer is configured, and the fallback TTL ends after 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(100));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start().get(2, TimeUnit.SECONDS);

        // The data system reports INTERRUPTED, and restarts the first synchronizer after the TTL.
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(3, 2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList(
            DataSourceStatusProvider.State.VALID,
            DataSourceStatusProvider.State.INTERRUPTED,
            DataSourceStatusProvider.State.VALID), statuses);
        assertEquals(2, firstSyncBuildCount.get());
        assertFalse(secondSyncCalled.get());
    }

    // While no FDv1 fallback synchronizer is configured, the FDv2 synchronizer that sent the directive is stopped.
    @Test
    public void directiveWithoutFDv1ClosesFDv2SynchronizerDuringFallback() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CountDownLatch closed = new CountDownLatch(1);

        // The synchronizer sends a payload with the directive, and records when it is closed.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null)));
                return new MockQueuedSynchronizer(results) {
                    @Override
                    public void close() {
                        closed.countDown();
                        super.close();
                    }
                };
            }
        );

        // No FDv1 fallback synchronizer is configured, and the fallback lasts much longer than the test.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // The synchronizer is closed during the fallback.
        assertTrue(closed.await(1, TimeUnit.SECONDS));
    }

    // When the fallback TTL ends, the data system stops the FDv1 synchronizer and restarts the FDv2 synchronizers.
    @Test
    public void fdv1FallbackEndsAfterTTL() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv2BuildCount = new AtomicInteger();
        AtomicBoolean fdv1Closed = new AtomicBoolean(false);

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first instance sends a payload with the directive. The second sends a payload.
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(true), fdv2BuildCount.incrementAndGet() == 1 ? new FDv1Fallback(null) : null));
                return new MockQueuedSynchronizer(results);
            }
        );

        // The FDv1 fallback synchronizer sends a payload, and records when it is closed.
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
            results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
            return new MockQueuedSynchronizer(results) {
                @Override
                public void close() {
                    fdv1Closed.set(true);
                    super.close();
                }
            };
        };

        // The fallback TTL ends after 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, fdv1Fallback, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(100));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // After the TTL, the data system has stopped the FDv1 fallback synchronizer and applied FDv2 data again.
        sink.awaitApplyCount(3, 2, TimeUnit.SECONDS);
        assertEquals(2, fdv2BuildCount.get());
        assertTrue(fdv1Closed.get());
    }

    // When the fallback TTL ends before the FDv1 synchronizer's unpark time, the FDv2 synchronizers restart at the TTL.
    @Test
    public void fdv1FallbackEndsWhileFDv1SynchronizerIsParked() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv2BuildCount = new AtomicInteger();
        AtomicInteger fdv1BuildCount = new AtomicInteger();

        // The first instance reports an interruption with the directive. The second sends a payload with the directive.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (fdv2BuildCount.incrementAndGet() == 1) {
                    results.add(FDv2SourceResult.interrupted(
                        new DataSourceStatusProvider.ErrorInfo(
                            DataSourceStatusProvider.ErrorKind.NETWORK_ERROR, 500, null, Instant.now()),
                        new FDv1Fallback(null)));
                } else {
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null)));
                }
                return new MockQueuedSynchronizer(results);
            }
        );

        // The FDv1 fallback synchronizer fails, so the data system parks it.
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1BuildCount.incrementAndGet();
            BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
            results.add(makeTerminalErrorResult());
            return new MockQueuedSynchronizer(results);
        };

        // The FDv1 fallback synchronizer is parked for minutes, and the fallback TTL ends after 100-200ms.
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(200)
        );
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // The FDv2 synchronizer is built again after the TTL, and its data is applied.
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertEquals(1, sink.getApplyCount());
        assertEquals(2, fdv2BuildCount.get());

        // Each directive falls back to the FDv1 synchronizer, which is still parked, so nothing runs until the TTL.
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(4, 2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList(
            DataSourceStatusProvider.State.INTERRUPTED,
            DataSourceStatusProvider.State.INTERRUPTED,
            DataSourceStatusProvider.State.VALID,
            DataSourceStatusProvider.State.INTERRUPTED), statuses);
        assertEquals(1, fdv1BuildCount.get());
    }

    // A directive during the FDv1 fallback replaces the TTL, and the FDv1 synchronizer keeps running.
    @Test
    public void directiveDuringFDv1FallbackExtendsTTL() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv2BuildCount = new AtomicInteger();
        AtomicInteger fdv1BuildCount = new AtomicInteger();
        BlockingQueue<Long> fdv2RestartTimes = new LinkedBlockingQueue<>();
        IterableAsyncQueue<FDv2SourceResult> fdv1Results = new IterableAsyncQueue<>();

        // The first instance sends a payload with the directive. The second records when it is built.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                if (fdv2BuildCount.incrementAndGet() == 1) {
                    results.add(FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null)));
                } else {
                    fdv2RestartTimes.offer(System.nanoTime());
                }
                return new MockQueuedSynchronizer(results);
            }
        );

        // The FDv1 fallback synchronizer sends the results that the test puts in its queue.
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1BuildCount.incrementAndGet();
            return new MockQueuedSynchronizer(fdv1Results);
        };

        // The fallback TTL ends after 100-200ms.
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(200)
        );
        resourcesToClose.add(dataSource);

        // Start the data system. FDv1 sends a directive every 50ms until 300ms, which is longer than the TTL.
        long start = System.nanoTime();
        dataSource.start();
        for (int delay = 50; delay <= 300; delay += 50) {
            executor.schedule(
                () -> fdv1Results.put(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))),
                delay,
                TimeUnit.MILLISECONDS);
        }

        // FDv2 restarts at least the shortest TTL after the last directive, and FDv1 never restarts.
        Long fdv2Restart = fdv2RestartTimes.poll(2, TimeUnit.SECONDS);
        assertNotNull(fdv2Restart);
        long restartMillis = TimeUnit.NANOSECONDS.toMillis(fdv2Restart - start);
        assertTrue("restarted FDv2 after " + restartMillis + "ms", restartMillis >= 400);
        assertEquals(1, fdv1BuildCount.get());
    }

    // When the FDv2 synchronizers send the directive again after the fallback TTL ends, the data system falls back again.
    @Test
    public void directiveDuringRecoveryFallsBackToFDv1Again() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv2BuildCount = new AtomicInteger();
        AtomicInteger fdv1BuildCount = new AtomicInteger();

        // Every instance of the FDv2 synchronizer sends a payload with the directive.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                fdv2BuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null)));
                return new MockQueuedSynchronizer(results);
            }
        );

        // Every instance of the FDv1 fallback synchronizer sends a payload.
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1BuildCount.incrementAndGet();
            BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
            results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
            return new MockQueuedSynchronizer(results);
        };

        // The fallback TTL ends after 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(ImmutableList.of(), synchronizers, fdv1Fallback, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(100));
        resourcesToClose.add(dataSource);

        // Start the data system.
        dataSource.start();

        // After the TTL, the FDv2 synchronizer sends the directive again, and the data system starts FDv1 again.
        sink.awaitApplyCount(4, 2, TimeUnit.SECONDS);
        assertEquals(2, fdv2BuildCount.get());
        assertEquals(2, fdv1BuildCount.get());
    }

    @Test
    public void fdv1FallbackBlocksOtherSynchronizers() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // First synchronizer sends result with FDv1 fallback flag
        BlockingQueue<FDv2SourceResult> fdv2SyncResults = new LinkedBlockingQueue<>();
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))); // FDv1 fallback

        // Second synchronizer that should not be called after fallback
        BlockingQueue<Boolean> secondSyncCalledQueue = new LinkedBlockingQueue<>();

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(fdv2SyncResults),
            () -> {
                secondSyncCalledQueue.offer(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        // Create FDv1 fallback synchronizer
        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for FDv1 to be called
        Boolean fdv1Called = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback should be activated", fdv1Called);

        // Second synchronizer should not be called
        Boolean secondSyncCalled = secondSyncCalledQueue.poll(500, TimeUnit.MILLISECONDS);
        assertNull("Second synchronizer should not be called after FDv1 fallback", secondSyncCalled);
    }

    @Test
    public void fdv1FallbackOnlyCalledOncePerDataSource() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of();

        // Synchronizer sends multiple results with FDv1 fallback flags
        BlockingQueue<FDv2SourceResult> fdv2SyncResults = new LinkedBlockingQueue<>();
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv2SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))); // First fallback

        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(fdv2SyncResults)
        );

        // Create FDv1 fallback synchronizer that also sends a fallback flag
        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))); // Second fallback attempt

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        Future<Void> startFuture = dataSource.start();
        startFuture.get(2, TimeUnit.SECONDS);

        // Wait for first FDv1 call
        Boolean firstCall = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback should be called once", firstCall);

        // Should not be called again even if FDv1 sends fallback flag
        Boolean secondCall = fdv1CalledQueue.poll(500, TimeUnit.MILLISECONDS);
        assertNull("FDv1 fallback should only be called once", secondCall);
    }

    // ============================================================================
    // FDv1 Fallback (Initializer Phase) Tests
    // ============================================================================

    // An initializer that returns a successful payload with the FDv1 fallback flag must
    // (1) apply the payload, then (2) hand off directly to the FDv1 fallback synchronizer
    // without giving any of the configured FDv2 synchronizers a chance to run.
    @Test
    public void fdv1FallbackOnInitializerSuccessAppliesPayloadAndSwitches() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        // Initializer returns a payload with a selector AND the FDv1 fallback signal.
        CompletableFuture<FDv2SourceResult> initFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null))
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initFuture)
        );

        AtomicBoolean fdv2SyncCalled = new AtomicBoolean(false);
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                fdv2SyncCalled.set(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);

        // Initializer payload was applied.
        sink.awaitApplyCount(1, 2, TimeUnit.SECONDS);
        assertTrue("Initializer payload should be applied before fallback", sink.getApplyCount() >= 1);

        // FDv1 fallback was activated.
        Boolean fdv1Called = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback should be activated by initializer-phase directive", fdv1Called);

        // FDv2 synchronizer was never asked to run.
        assertFalse("FDv2 synchronizers must be skipped after initializer-phase fallback",
            fdv2SyncCalled.get());
    }

    // An initializer that fails with the FDv1 fallback flag (e.g. 500 + header) must hand off
    // to the FDv1 fallback synchronizer without trying FDv2 synchronizers.
    @Test
    public void fdv1FallbackOnInitializerErrorSwitchesToFDv1() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.terminalError(
                new DataSourceStatusProvider.ErrorInfo(
                    DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
                    500,
                    "fallback requested",
                    Instant.now()
                ),
                new FDv1Fallback(null)
            )
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initFuture)
        );

        AtomicBoolean fdv2SyncCalled = new AtomicBoolean(false);
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                fdv2SyncCalled.set(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(false), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);

        Boolean fdv1Called = fdv1CalledQueue.poll(2, TimeUnit.SECONDS);
        assertNotNull("FDv1 fallback should be activated even when initializer signals error",
            fdv1Called);
        assertFalse("FDv2 synchronizers must be skipped after initializer-phase fallback",
            fdv2SyncCalled.get());
    }

    // When an initializer signals FDv1 fallback but no FDv1 synchronizer is configured, the data system reports
    // INTERRUPTED, runs no synchronizer until the fallback TTL ends, and then starts the FDv2 synchronizers.
    @Test
    public void fdv1FallbackOnInitializerWithoutFDv1ConfiguredRecoversAfterTTL() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger syncBuildCount = new AtomicInteger();

        // The initializer fails with the directive.
        DataSourceStatusProvider.ErrorInfo initError = new DataSourceStatusProvider.ErrorInfo(
            DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
            500,
            "fallback requested without fallback configured",
            Instant.now()
        );
        CompletableFuture<FDv2SourceResult> initFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.terminalError(initError, new FDv1Fallback(null))
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initFuture)
        );

        // The synchronizer delivers data.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                syncBuildCount.incrementAndGet();
                BlockingQueue<FDv2SourceResult> results = new LinkedBlockingQueue<>();
                results.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));
                return new MockQueuedSynchronizer(results);
            }
        );

        // No FDv1 fallback synchronizer is configured, and the fallback TTL ends after 50-100ms.
        FDv2DataSource dataSource = new FDv2DataSource(initializers, synchronizers, null, sink, Thread.NORM_PRIORITY, logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(100));
        resourcesToClose.add(dataSource);

        // Start the data system, and wait for it to be initialized by the synchronizer.
        dataSource.start().get(2, TimeUnit.SECONDS);

        // The data system never reported OFF, and started the synchronizer after the TTL.
        List<DataSourceStatusProvider.State> statuses = sink.awaitStatuses(3, 2, TimeUnit.SECONDS);
        assertFalse(statuses.contains(DataSourceStatusProvider.State.OFF));
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        assertEquals(1, syncBuildCount.get());
    }

    // When an initializer returns a full payload without a selector AND the FDv1 fallback
    // flag, the payload should still be applied (so evaluations can serve it) and the
    // SDK should move on to the FDv1 synchronizer rather than scanning further FDv2 sources.
    // A full payload without a selector is not a basis, so it does not raise the readiness
    // signal -- the FDv1 synchronizer raises it when it serves a full payload. Match Go/Python/
    // Ruby behavior on initialization gating.
    @Test
    public void fdv1FallbackOnInitializerSuccessNoSelectorAppliesPayloadAndSwitches() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();

        CompletableFuture<FDv2SourceResult> initFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null))
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initFuture)
        );

        // The FDv1 fallback only replaces FDv2 synchronizers, so the directive needs one to take effect.
        AtomicBoolean fdv2SyncCalled = new AtomicBoolean(false);
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                fdv2SyncCalled.set(true);
                return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
            }
        );

        // The FDv1 synchronizer serves a full payload, which raises the readiness signal.
        BlockingQueue<FDv2SourceResult> fdv1SyncResults = new LinkedBlockingQueue<>();
        fdv1SyncResults.add(FDv2SourceResult.changeSet(makeChangeSet(true), null));

        BlockingQueue<Boolean> fdv1CalledQueue = new LinkedBlockingQueue<>();
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1CalledQueue.offer(true);
            return new MockQueuedSynchronizer(fdv1SyncResults);
        };

        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            synchronizers,
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            logger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        dataSource.start().get(2, TimeUnit.SECONDS);

        // Both payloads applied: the initializer's payload without a selector and the FDv1 payload.
        sink.awaitApplyCount(2, 2, TimeUnit.SECONDS);
        assertTrue("Both initializer and FDv1 payloads should have been applied",
            sink.getApplyCount() >= 2);
        assertNotNull(fdv1CalledQueue.poll(2, TimeUnit.SECONDS));

        // The FDv1 synchronizer's full payload raised the readiness signal.
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        assertTrue("isInitialized() must be true after FDv1 served a full payload",
            dataSource.isInitialized());
        assertFalse("FDv2 synchronizers must be skipped after initializer-phase fallback",
            fdv2SyncCalled.get());
    }

    // Builds a data source with the given initializers, no FDv2 synchronizer, and an FDv1 fallback synchronizer
    // that records each build in fdv1Builds.
    private FDv2DataSource dataSourceWithFDv1FallbackAndNoSynchronizers(
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers,
        MockDataSourceUpdateSink sink,
        AtomicInteger fdv1Builds
    ) {
        FDv2DataSource.DataSourceFactory<Synchronizer> fdv1Fallback = () -> {
            fdv1Builds.incrementAndGet();
            return new MockQueuedSynchronizer(new LinkedBlockingQueue<>());
        };
        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            ImmutableList.of(),
            fdv1Fallback,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofMillis(100)
        );
        resourcesToClose.add(dataSource);
        return dataSource;
    }

    // With no FDv2 synchronizer, a directive on an initializer payload does not start the FDv1 fallback. The
    // payload is applied, and the data system is initialized as if the payload had no directive.
    @Test
    public void fdv1FallbackOnInitializerPayloadWithoutSynchronizersIsIgnored() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv1Builds = new AtomicInteger();
        FDv2DataSource dataSource = dataSourceWithFDv1FallbackAndNoSynchronizers(
            ImmutableList.of(() -> new MockInitializer(CompletableFuture.completedFuture(
                FDv2SourceResult.changeSet(makeChangeSet(true), new FDv1Fallback(null))))),
            sink,
            fdv1Builds);

        dataSource.start().get(2, TimeUnit.SECONDS);

        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        // Wait past the fallback TTL. The FDv1 fallback synchronizer must not start after it.
        Thread.sleep(300);
        assertEquals(0, fdv1Builds.get());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN,
            "no FDv2 synchronizer is configured; not falling back"));
    }

    // With no FDv2 synchronizer, a directive on an initializer payload without a selector does not stop the
    // initializers. The data system is initialized after the last initializer, as if the payload had no directive.
    @Test
    public void fdv1FallbackOnInitializerPayloadWithoutSelectorOrSynchronizersIsIgnored() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv1Builds = new AtomicInteger();
        AtomicBoolean secondInitializerCalled = new AtomicBoolean(false);
        FDv2DataSource dataSource = dataSourceWithFDv1FallbackAndNoSynchronizers(
            ImmutableList.of(
                () -> new MockInitializer(CompletableFuture.completedFuture(
                    FDv2SourceResult.changeSet(makeChangeSet(false), new FDv1Fallback(null)))),
                () -> {
                    secondInitializerCalled.set(true);
                    CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                    future.completeExceptionally(new RuntimeException("second initializer fails"));
                    return new MockInitializer(future);
                }),
            sink,
            fdv1Builds);

        dataSource.start().get(2, TimeUnit.SECONDS);

        assertTrue(secondInitializerCalled.get());
        assertTrue(dataSource.isInitialized());
        assertEquals(1, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.VALID, sink.getLastState());
        Thread.sleep(300);
        assertEquals(0, fdv1Builds.get());
    }

    // With no FDv2 synchronizer, a directive on an initializer error does not start the FDv1 fallback. The data
    // system reports OFF after the initializers, as it does when an initializer fails without a directive.
    @Test
    public void fdv1FallbackOnInitializerErrorWithoutSynchronizersIsIgnored() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        AtomicInteger fdv1Builds = new AtomicInteger();
        FDv2DataSource dataSource = dataSourceWithFDv1FallbackAndNoSynchronizers(
            ImmutableList.of(() -> new MockInitializer(CompletableFuture.completedFuture(
                FDv2SourceResult.terminalError(
                    new DataSourceStatusProvider.ErrorInfo(
                        DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE,
                        500,
                        "fallback requested",
                        Instant.now()
                    ),
                    new FDv1Fallback(null))))),
            sink,
            fdv1Builds);

        dataSource.start().get(2, TimeUnit.SECONDS);

        assertFalse(dataSource.isInitialized());
        assertEquals(0, sink.getApplyCount());
        assertEquals(DataSourceStatusProvider.State.OFF, sink.getLastState());
        Thread.sleep(300);
        assertEquals(0, fdv1Builds.get());
        assertEquals(DataSourceStatusProvider.State.OFF, sink.getLastState());
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN,
            "no FDv2 synchronizer is configured; not falling back"));
    }

    @Test
    public void orchestrationLogging_warnsWhenNoInitializersOrSynchronizersConfigured() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            ImmutableList.of(),
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(
            logTextContains(logCapture, LDLogLevel.WARN, "no initializers or synchronizers configured")
        );
    }

    @Test
    public void orchestrationLogging_logsInitializerStartSuccessAndErrorOnException() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CompletableFuture<FDv2SourceResult> first = new CompletableFuture<>();
        first.completeExceptionally(new RuntimeException("first-init-failure"));
        CompletableFuture<FDv2SourceResult> second = CompletableFuture.completedFuture(
            FDv2SourceResult.changeSet(makeChangeSet(true), null)
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(first, "first-init"),
            () -> new MockInitializer(second, "second-init")
        );
        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            ImmutableList.of(),
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Initializer 'first-init' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.ERROR, "Error running initializer 'first-init':"));
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Initializer 'second-init' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Initialized via 'second-init'."));
    }

    @Test
    public void orchestrationLogging_logsInitializerFailedOnStatusResult() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        CompletableFuture<FDv2SourceResult> initFuture = CompletableFuture.completedFuture(
            FDv2SourceResult.interrupted(
                new DataSourceStatusProvider.ErrorInfo(
                    DataSourceStatusProvider.ErrorKind.NETWORK_ERROR,
                    0,
                    "bootstrap read failed",
                    Instant.now()
                ),
                null
            )
        );
        ImmutableList<FDv2DataSource.DataSourceFactory<Initializer>> initializers = ImmutableList.of(
            () -> new MockInitializer(initFuture, "file-like-init")
        );
        FDv2DataSource dataSource = new FDv2DataSource(
            initializers,
            ImmutableList.of(),
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Initializer 'file-like-init' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN, "Initializer 'file-like-init' failed:"));
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN, "bootstrap read failed"));
    }

    @Test
    public void orchestrationLogging_logsSynchronizerStartingStatusInterruptedAndShutdown() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        IterableAsyncQueue<FDv2SourceResult> q = new IterableAsyncQueue<>();
        q.put(FDv2SourceResult.interrupted(
            new DataSourceStatusProvider.ErrorInfo(
                DataSourceStatusProvider.ErrorKind.NETWORK_ERROR,
                0,
                "temp outage",
                Instant.now()
            ),
            null
        ));
        q.put(FDv2SourceResult.shutdown());
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> new MockQueuedSynchronizer(q, "primary-sync")
        );
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofSeconds(1),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);
        dataSource.start();
        // Wait for the status from the interruption, and the status from parking the synchronizer after it shuts down.
        sink.awaitStatuses(2, 2, TimeUnit.SECONDS);
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'primary-sync' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'primary-sync' reported status: INTERRUPTED."));
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'primary-sync' reported status: SHUTDOWN."));
    }

    @Test
    public void orchestrationLogging_logsSynchronizerParkedAndAllParked() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        BlockingQueue<Integer> builds = new LinkedBlockingQueue<>();
        // Every instance of the only synchronizer fails with a terminal error. Each build is recorded.
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            () -> {
                builds.offer(1);
                IterableAsyncQueue<FDv2SourceResult> q = new IterableAsyncQueue<>();
                q.put(makeTerminalErrorResult());
                return new MockQueuedSynchronizer(q, "failing-sync");
            }
        );
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMillis(100),
            /* parkMaxDelay= */ Duration.ofSeconds(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);

        // Start the data system, and wait until the parked synchronizer is built again.
        dataSource.start();
        builds.poll(2, TimeUnit.SECONDS);
        Integer rebuild = builds.poll(2, TimeUnit.SECONDS);

        // The data system logs the park, and logs that every synchronizer is parked.
        assertNotNull(rebuild);
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'failing-sync' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'failing-sync' reported status: TERMINAL_ERROR."));
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN, "Synchronizer 'failing-sync' is backing off for "));
        assertTrue(logTextContains(logCapture, LDLogLevel.WARN, "All synchronizers are backing off for at least "));
    }

    @Test
    public void orchestrationLogging_logsErrorWhenSynchronizerNextThrows() throws Exception {
        MockDataSourceUpdateSink sink = new MockDataSourceUpdateSink();
        // The second synchronizer delivers data, so start() completes.
        IterableAsyncQueue<FDv2SourceResult> followUpQueue = new IterableAsyncQueue<>();
        followUpQueue.put(FDv2SourceResult.changeSet(makeChangeSet(true), null));
        ImmutableList<FDv2DataSource.DataSourceFactory<Synchronizer>> synchronizers = ImmutableList.of(
            // The first synchronizer fails from next().
            () -> new MockSynchronizer(() -> {
                throw new RuntimeException("next-boom");
            }, "throwing-sync"),
            () -> new MockQueuedSynchronizer(followUpQueue, "followup-sync")
        );
        FDv2DataSource dataSource = new FDv2DataSource(
            ImmutableList.of(),
            synchronizers,
            null,
            sink,
            Thread.NORM_PRIORITY,
            testLogger,
            /* fallbackTimeout= */ Duration.ofSeconds(120),
            /* initializationFallbackTimeout= */ Duration.ofSeconds(10),
            /* recoveryTimeout= */ Duration.ofSeconds(300),
            /* parkInitialDelay= */ Duration.ofMinutes(5),
            /* parkMaxDelay= */ Duration.ofHours(1),
            /* failoverDelay= */ Duration.ofMillis(10),
            /* defaultFDv1FallbackTTL= */ Duration.ofHours(1)
        );
        resourcesToClose.add(dataSource);
        dataSource.start().get(2, TimeUnit.SECONDS);
        assertTrue(logTextContains(logCapture, LDLogLevel.INFO, "Synchronizer 'throwing-sync' is starting."));
        assertTrue(logTextContains(logCapture, LDLogLevel.ERROR, "Error running synchronizer 'throwing-sync':"));
        assertTrue(logTextContains(logCapture, LDLogLevel.ERROR, "next-boom"));
    }

    // ============================================================================
    // Mock Implementations
    // ============================================================================

    private static class MockDataSourceUpdateSink implements DataSourceUpdateSinkV2 {
        private final AtomicInteger applyCount = new AtomicInteger(0);
        private final AtomicReference<ChangeSet<Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>>>> lastChangeSet = new AtomicReference<>();
        private final BlockingQueue<Boolean> applySignals = new LinkedBlockingQueue<>();
        private final AtomicReference<DataSourceStatusProvider.State> lastState = new AtomicReference<>();
        private final AtomicReference<DataSourceStatusProvider.ErrorInfo> lastError = new AtomicReference<>();
        private final BlockingQueue<DataSourceStatusProvider.State> statusUpdates = new LinkedBlockingQueue<>();

        @Override
        public boolean apply(ChangeSet<Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>>> changeSet) {
            applyCount.incrementAndGet();
            lastChangeSet.set(changeSet);
            applySignals.offer(true);
            return true;
        }

        @Override
        public void updateStatus(DataSourceStatusProvider.State newState, DataSourceStatusProvider.ErrorInfo errorInfo) {
            // Like DataSourceUpdatesImpl, broadcast only a new state or a new error.
            DataSourceStatusProvider.State oldState = lastState.getAndSet(newState);
            lastError.set(errorInfo);
            if (newState != oldState || errorInfo != null) {
                statusUpdates.offer(newState);
            }
        }

        @Override
        public DataStoreStatusProvider getDataStoreStatusProvider() {
            return null; // Not needed for these tests
        }

        public int getApplyCount() {
            return applyCount.get();
        }

        public ChangeSet<Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>>> getLastChangeSet() {
            return lastChangeSet.get();
        }

        public DataSourceStatusProvider.State getLastState() {
            return lastState.get();
        }

        public DataSourceStatusProvider.ErrorInfo getLastError() {
            return lastError.get();
        }

        public DataSourceStatusProvider.State awaitStatus(long timeout, TimeUnit unit) throws InterruptedException {
            return statusUpdates.poll(timeout, unit);
        }

        public List<DataSourceStatusProvider.State> awaitStatuses(int count, long timeout, TimeUnit unit) throws InterruptedException {
            List<DataSourceStatusProvider.State> statuses = new ArrayList<>();
            long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
            for (int i = 0; i < count; i++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                DataSourceStatusProvider.State status = statusUpdates.poll(remaining, TimeUnit.MILLISECONDS);
                if (status == null) {
                    break;
                }
                statuses.add(status);
            }
            return statuses;
        }

        public void awaitApplyCount(int expectedCount, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
            while (applyCount.get() < expectedCount && System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining > 0) {
                    applySignals.poll(remaining, TimeUnit.MILLISECONDS);
                }
            }
        }
    }

    private static class MockInitializer implements Initializer {
        private final CompletableFuture<FDv2SourceResult> result;
        private final ThrowingSupplier<FDv2SourceResult> supplier;
        private final String displayName;

        public MockInitializer(CompletableFuture<FDv2SourceResult> result) {
            this(result, null);
        }

        public MockInitializer(CompletableFuture<FDv2SourceResult> result, String displayName) {
            this.result = result;
            this.supplier = null;
            this.displayName = displayName;
        }

        public MockInitializer(ThrowingSupplier<FDv2SourceResult> supplier) {
            this.result = null;
            this.supplier = supplier;
            this.displayName = null;
        }

        @Override
        public String name() {
            return displayName != null ? displayName : "MockInitializer";
        }

        @Override
        public CompletableFuture<FDv2SourceResult> run() {
            if (supplier != null) {
                CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                try {
                    future.complete(supplier.get());
                } catch (Exception e) {
                    future.completeExceptionally(e);
                }
                return future;
            }
            return result;
        }

        @Override
        public void close() {
            // Nothing to close
        }
    }

    private static class MockSynchronizer implements Synchronizer {
        private final CompletableFuture<FDv2SourceResult> result;
        private final ThrowingSupplier<FDv2SourceResult> supplier;
        private final String displayName;
        private volatile boolean closed = false;
        private volatile boolean resultReturned = false;

        public MockSynchronizer(CompletableFuture<FDv2SourceResult> result) {
            this(result, null);
        }

        public MockSynchronizer(CompletableFuture<FDv2SourceResult> result, String displayName) {
            this.result = result;
            this.supplier = null;
            this.displayName = displayName;
        }

        public MockSynchronizer(ThrowingSupplier<FDv2SourceResult> supplier) {
            this(supplier, null);
        }

        public MockSynchronizer(ThrowingSupplier<FDv2SourceResult> supplier, String displayName) {
            this.result = null;
            this.supplier = supplier;
            this.displayName = displayName;
        }

        @Override
        public String name() {
            return displayName != null ? displayName : "MockSynchronizer";
        }

        @Override
        public CompletableFuture<FDv2SourceResult> next() {
            if (closed) {
                return CompletableFuture.completedFuture(FDv2SourceResult.shutdown());
            }
            if (supplier != null) {
                CompletableFuture<FDv2SourceResult> future = new CompletableFuture<>();
                try {
                    future.complete(supplier.get());
                } catch (Exception e) {
                    future.completeExceptionally(e);
                }
                return future;
            }
            // Only return the result once, then return a never-completing future
            if (!resultReturned) {
                resultReturned = true;
                return result;
            } else {
                return new CompletableFuture<>(); // Never completes
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static class MockQueuedSynchronizer implements Synchronizer {
        private final IterableAsyncQueue<FDv2SourceResult> results;
        private final String displayName;
        private volatile boolean closed = false;

        public MockQueuedSynchronizer(BlockingQueue<FDv2SourceResult> results) {
            this(results, null);
        }

        public MockQueuedSynchronizer(BlockingQueue<FDv2SourceResult> results, String displayName) {
            // Convert BlockingQueue to IterableAsyncQueue by draining it
            this.results = new IterableAsyncQueue<>();
            this.displayName = displayName;
            java.util.ArrayList<FDv2SourceResult> temp = new java.util.ArrayList<>();
            results.drainTo(temp);
            temp.forEach(this.results::put);
        }

        public MockQueuedSynchronizer(IterableAsyncQueue<FDv2SourceResult> results) {
            this(results, null);
        }

        public MockQueuedSynchronizer(IterableAsyncQueue<FDv2SourceResult> results, String displayName) {
            this.results = results;
            this.displayName = displayName;
        }

        @Override
        public String name() {
            return displayName != null ? displayName : "MockQueuedSynchronizer";
        }

        public void addResult(FDv2SourceResult result) {
            if (!closed) {
                results.put(result);
            }
        }

        @Override
        public CompletableFuture<FDv2SourceResult> next() {
            return results.take();
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                // Emit shutdown result - this will complete any pending take() or queue it for next take()
                results.put(FDv2SourceResult.shutdown());
            }
        }
    }

    private static boolean logTextContains(LogCapture capture, LDLogLevel level, String substring) {
        for (LogCapture.Message m : capture.getMessages()) {
            if (m.getLevel() == level && m.getText() != null && m.getText().contains(substring)) {
                return true;
            }
        }
        return false;
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}