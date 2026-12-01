package com.launchdarkly.sdk.server;

import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.internal.events.DiagnosticStore;
import com.launchdarkly.sdk.fdv2.ChangeSetType;
import com.launchdarkly.sdk.fdv2.Selector;
import com.launchdarkly.sdk.internal.http.HttpProperties;
import com.launchdarkly.sdk.fdv2.SourceResultType;
import com.launchdarkly.sdk.fdv2.SourceSignal;
import com.launchdarkly.sdk.server.datasources.FDv2SourceResult;
import com.launchdarkly.sdk.server.datasources.SelectorSource;
import com.launchdarkly.sdk.server.interfaces.DataSourceStatusProvider;
import com.launchdarkly.testhelpers.httptest.Handlers;
import com.launchdarkly.testhelpers.httptest.HttpServer;
import com.launchdarkly.testhelpers.httptest.RequestInfo;
import com.launchdarkly.testhelpers.httptest.ServerTLSConfiguration;
import com.launchdarkly.testhelpers.tcptest.TcpHandler;
import com.launchdarkly.testhelpers.tcptest.TcpHandlers;
import com.launchdarkly.testhelpers.tcptest.TcpServer;
import org.junit.After;
import org.junit.Test;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.launchdarkly.sdk.server.ComponentsImpl.toHttpProperties;
import static com.launchdarkly.sdk.server.TestComponents.basicDiagnosticStore;
import static com.launchdarkly.sdk.server.TestComponents.clientContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class StreamingSynchronizerImplTest extends BaseTest {

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

    @After
    public void shutDownExecutor() {
        executor.shutdownNow();
    }

    private SelectorSource mockSelectorSource() {
        SelectorSource source = mock(SelectorSource.class);
        when(source.getSelector()).thenReturn(Selector.EMPTY);
        return source;
    }

    private static String makeEvent(String type, String data) {
        return "event: " + type + "\ndata: " + data;
    }

    @Test
    public void emptySelectorSendsNoBasis() throws Exception {
        String intent = makeEvent("server-intent",
            "{\"payloads\":[{\"id\":\"current\",\"target\":1,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String transferred = makeEvent("payload-transferred", "{\"state\":\"current\",\"version\":1}");
        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(), Handlers.SSE.event(intent), Handlers.SSE.event(transferred),
                Handlers.SSE.leaveOpen()))) {
            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                httpProperties, server.getUri(), "/stream", testLogger, mockSelectorSource(), executor,
                null, Duration.ofMillis(100), StreamingSynchronizerImpl.RESET_THRESHOLD, Thread.NORM_PRIORITY, null);
            try {
                FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
                assertEquals(ChangeSetType.Full, result.getChangeSet().getType());
                assertEquals(Selector.make(1, "current"), result.getChangeSet().getSelector());
                assertNull(server.getRecorder().requireRequest().getQuery());
            } finally {
                synchronizer.close();
            }
        }
    }

    @Test
    public void receivesMultipleChangesets() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred1 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String putObject1 = makeEvent("put-object", "{\"kind\":\"flag\",\"key\":\"flag1\",\"version\":1,\"object\":{}}");
        String payloadTransferred2 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:101)\",\"version\":101}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred1),
                Handlers.SSE.event(putObject1),
                Handlers.SSE.event(payloadTransferred2),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // First changeset
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);

            assertNotNull(result1);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());
            assertNotNull(result1.getChangeSet());

            // Second changeset
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);

            assertNotNull(result2);
            assertEquals(SourceResultType.CHANGE_SET, result2.getResultType());
            assertNotNull(result2.getChangeSet());

            synchronizer.close();
        }
    }

    @Test
    public void httpNonRecoverableError() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(401))) {
            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE, result.getStatus().getErrorInfo().getKind());

            synchronizer.close();
        }
    }

    @Test
    public void httpRecoverableError() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.status(503))) {
            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.ERROR_RESPONSE, result.getStatus().getErrorInfo().getKind());
            assertNull(result.getStatus().getReason());

            synchronizer.close();
        }
    }

    @Test
    public void networkError() throws Exception {
        // Use an invalid port to simulate network error
        HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
        SelectorSource selectorSource = mockSelectorSource();

        StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                httpProperties,
                URI.create("http://localhost:1"), // invalid port
                "/stream",
                testLogger,
                selectorSource,
                executor,
                    null,
                Duration.ofMillis(100),
                StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
        );

        CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
        FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

        assertNotNull(result);
        assertEquals(SourceResultType.STATUS, result.getResultType());
        assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
        assertEquals(DataSourceStatusProvider.ErrorKind.NETWORK_ERROR, result.getStatus().getErrorInfo().getKind());

        synchronizer.close();
    }

    @Test
    public void invalidEventData() throws Exception {
        String badEvent = makeEvent("server-intent", "invalid json");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(badEvent),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.INVALID_DATA, result.getStatus().getErrorInfo().getKind());

            synchronizer.close();
        }
    }

    @Test
    public void shutdownBeforeEventReceived() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.hang()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> nextFuture = synchronizer.next();

            // Wait a bit then shutdown
            Thread.sleep(100);
            synchronizer.close();

            FDv2SourceResult result = nextFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.SHUTDOWN, result.getStatus().getState());
            assertNull(result.getStatus().getErrorInfo());
            assertNull(result.getStatus().getReason());
        }
    }

    @Test
    public void shutdownAfterEventReceived() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            // Shutdown after receiving event should still work
            synchronizer.close();
        }
    }

    @Test
    public void goodbyeFallbackTTL() throws Exception {
        String[] fields = {"", ",\"protocolFallbackTTL\":0.05", ",\"protocolFallbackTTL\":\"invalid\"", ",\"protocolFallbackTTL\":null"};
        Duration[] expected = {null, Duration.ofMillis(50), Duration.ZERO, null};
        for (int i = 0; i < fields.length; i++) {
            String event = makeEvent("goodbye", "{\"reason\":\"fallback\"" + fields[i] + "}");
            try (HttpServer server = HttpServer.start(Handlers.all(
                    Handlers.SSE.start(), Handlers.SSE.event(event), Handlers.SSE.leaveOpen()));
                 StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                         toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp()),
                         server.getUri(), "/stream", testLogger, mockSelectorSource(), executor, null,
                         Duration.ofMillis(100), StreamingSynchronizerImpl.RESET_THRESHOLD, Thread.NORM_PRIORITY, null)) {
                FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceSignal.GOODBYE, result.getStatus().getState());
                assertEquals(expected[i] != null, result.isFdv1Fallback());
                if (expected[i] == null) {
                    assertFalse(result.getFdv1Fallback().isPresent());
                } else {
                    assertEquals(expected[i], result.getFdv1Fallback().get().getTtl());
                }
            }
        }
    }

    @Test
    public void headerFallbackTTL() throws Exception {
        String[] values = {"30", "invalid", "1.5"};
        Duration[] expected = {Duration.ofSeconds(30), null, null};
        for (int i = 0; i < values.length; i++) {
            try (HttpServer server = HttpServer.start(Handlers.all(
                    Handlers.header("x-ld-fd-fallback", "true"),
                    Handlers.header("x-ld-fd-fallback-ttl", values[i]),
                    Handlers.SSE.start(),
                    Handlers.SSE.event(makeEvent("goodbye", "{\"reason\":\"fallback\"}")),
                    Handlers.SSE.leaveOpen()));
                 StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                         toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp()),
                         server.getUri(), "/stream", testLogger, mockSelectorSource(), executor, null,
                         Duration.ofMillis(100), StreamingSynchronizerImpl.RESET_THRESHOLD, Thread.NORM_PRIORITY, null)) {
                FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);
                assertTrue(result.isFdv1Fallback());
                assertEquals(expected[i], result.getFdv1Fallback().get().getTtl());
            }
        }
    }

    @Test
    public void goodbyeEventInResponse() throws Exception {
        String goodbyeEvent = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // First connection: send goodbye, then second connection: send changeset to verify restart
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(goodbyeEvent),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // First result should be goodbye
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);

            assertNotNull(result1);
            assertEquals(SourceResultType.STATUS, result1.getResultType());
            assertEquals(SourceSignal.GOODBYE, result1.getStatus().getState());
            assertEquals("service-unavailable", result1.getStatus().getReason());

            // Second result should be a changeset from the restarted stream
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);

            assertNotNull(result2);
            assertEquals(SourceResultType.CHANGE_SET, result2.getResultType());
            assertNotNull(result2.getChangeSet());

            // Verify we made 2 requests (initial connection + reconnection after goodbye)
            assertTrue("Should have made at least 2 requests", server.getRecorder().count() >= 2);

            synchronizer.close();
        }
    }

    @Test
    public void reconnectOpensNewConnection() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // The first stream ends normally. This leaves a connection that the HTTP client could reuse.
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {
            AtomicInteger connectionCount = new AtomicInteger();
            TcpHandler forwardToServer = TcpHandlers.forwardToPort(server.getPort());
            TcpHandler countConnections = socket -> {
                connectionCount.incrementAndGet();
                forwardToServer.apply(socket);
            };

            try (TcpServer countingServer = TcpServer.start(countConnections)) {
                HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

                StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                        httpProperties,
                        countingServer.getHttpUri(),
                        "/stream",
                        testLogger,
                        mockSelectorSource(),
                        executor,
                        null,
                        Duration.ofMillis(100),
                        StreamingSynchronizerImpl.RESET_THRESHOLD,
                        Thread.NORM_PRIORITY,
                        null
                );

                FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);
                assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

                server.getRecorder().requireRequest();
                server.getRecorder().requireRequest();

                assertEquals(2, connectionCount.get());

                synchronizer.close();
            }
        }
    }

    @Test
    public void heartbeatEvent() throws Exception {
        String heartbeatEvent = makeEvent("heartbeat", "{}");
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(heartbeatEvent),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            // Heartbeat should be ignored, and we should get the changeset
            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertNotNull(result.getChangeSet());

            synchronizer.close();
        }
    }

    @Test
    public void selectorWithVersionAndState() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector()).thenReturn(Selector.make(50, "(p:old:50)"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            // Verify selector was fetched when connecting
            verify(selectorSource, atLeastOnce()).getSelector();

            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), containsString("basis=%28p%3Aold%3A50%29"));

            synchronizer.close();
        }
    }

    @Test
    public void selectorRefetchedOnReconnection() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // Test reconnection with a 503 error followed by successful connection
        // Add multiple successful handlers in case EventSource reconnects multiple times
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.status(503),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector())
                    .thenReturn(Selector.make(50, "(p:old:50)"))
                    .thenReturn(Selector.make(100, "(p:new:100)"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // First result should be an error from the 503
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertNotNull(result1);
            assertEquals(SourceResultType.STATUS, result1.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result1.getStatus().getState());

            // Keep getting results until we get a CHANGE_SET (reconnection successful)
            // There may be multiple STATUS results if reconnection takes multiple attempts
            FDv2SourceResult changesetResult = null;
            for (int i = 0; i < 5; i++) {  // Try up to 5 times
                CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
                FDv2SourceResult result = resultFuture.get(15, TimeUnit.SECONDS);
                assertNotNull(result);
                if (result.getResultType() == SourceResultType.CHANGE_SET) {
                    changesetResult = result;
                    break;
                }
                // If it's another STATUS, that's fine, just keep waiting for the changeset
                assertEquals(SourceResultType.STATUS, result.getResultType());
            }

            assertNotNull("Should eventually get a CHANGE_SET after reconnection", changesetResult);

            // Verify selector was fetched at least twice (initial failed connect + successful reconnect)
            verify(selectorSource, atLeast(2)).getSelector();

            // Verify we made at least 2 requests
            assertTrue("Should have made at least 2 requests", server.getRecorder().count() >= 2);

            synchronizer.close();
        }
    }

    @Test
    public void errorEventFromServer() throws Exception {
        String errorEvent = makeEvent("error", "{\"id\":\"error-123\",\"reason\":\"some server error\"}");
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(errorEvent),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // Error event should be logged but not queued, so we should get the changeset
            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertNotNull(result.getChangeSet());

            synchronizer.close();
        }
    }

    @Test
    public void selectorWithVersionOnly() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector()).thenReturn(Selector.make(75, "(p:test:75)"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), containsString("basis=%28p%3Atest%3A75%29"));

            synchronizer.close();
        }
    }

    @Test
    public void selectorWithEmptyState() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector()).thenReturn(Selector.make(80, "(p:empty-test:80)"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), containsString("basis=%28p%3Aempty-test%3A80%29"));

            synchronizer.close();
        }
    }

    @Test
    public void closeCalledMultipleTimes() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.hang()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // Call close multiple times - should not throw exceptions
            synchronizer.close();
            synchronizer.close();
            synchronizer.close();

            // next() should still return shutdown
            FDv2SourceResult result = synchronizer.next().get(1, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.SHUTDOWN, result.getStatus().getState());
        }
    }

    @Test
    public void invalidEventStructureCausesInterrupt() throws Exception {
        // Event with missing required fields - should cause protocol handler to fail
        String badEventStructure = makeEvent("put-object", "{}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(badEventStructure),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());

            synchronizer.close();
        }
    }

    @Test
    public void payloadFilterIsAddedToRequest() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    "myFilter",
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            // Verify the request had the filter parameter
            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), containsString("filter=myFilter"));

            synchronizer.close();
        }
    }

    @Test
    public void payloadFilterWithSelectorBothAddedToRequest() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector()).thenReturn(Selector.make(42, "(p:test:42)"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    "testFilter",
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), containsString("filter=testFilter"));
            assertThat(request.getQuery(), containsString("basis=%28p%3Atest%3A42%29"));

            synchronizer.close();
        }
    }

    @Test
    public void emptyPayloadFilterNotAddedToRequest() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    "",
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            // Verify the request did not have the filter parameter
            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), not(containsString("filter")));

            synchronizer.close();
        }
    }

    @Test
    public void nullPayloadFilterNotAddedToRequest() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            // Verify the request did not have the filter parameter
            assertEquals(1, server.getRecorder().count());
            RequestInfo request = server.getRecorder().requireRequest();
            assertThat(request.getQuery(), not(containsString("filter")));

            synchronizer.close();
        }
    }

    @Test
    public void fdv1FallbackFlagSetToTrueInSuccessResponse() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.header("x-ld-fd-fallback", "true"),
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertEquals(true, result.isFdv1Fallback());

            synchronizer.close();
        }
    }

    @Test
    public void fdv1FallbackFlagSetToFalseWhenHeaderNotPresent() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertEquals(false, result.isFdv1Fallback());

            synchronizer.close();
        }
    }

    @Test
    public void fdv1FallbackFlagSetToTrueInErrorResponse() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.status(503),
                Handlers.header("x-ld-fd-fallback", "true")))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(true, result.isFdv1Fallback());

            synchronizer.close();
        }
    }

    @Test
    public void environmentIdExtractedFromHeaders() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.header("x-ld-envid", "test-env-streaming"),
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertNotNull(result.getChangeSet());
            assertEquals("test-env-streaming", result.getChangeSet().getEnvironmentId());

            synchronizer.close();
        }
    }

    @Test
    public void bothFdv1FallbackAndEnvironmentIdExtractedFromHeaders() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.header("x-ld-fd-fallback", "true"),
                Handlers.header("x-ld-envid", "test-env-combined-streaming"),
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertEquals(true, result.isFdv1Fallback());
            assertNotNull(result.getChangeSet());
            assertEquals("test-env-combined-streaming", result.getChangeSet().getEnvironmentId());

            synchronizer.close();
        }
    }

    @Test
    public void serializationExceptionWithoutFallbackHeader() throws Exception {
        // Verify that fallback is false when header is not present
        // Use malformed JSON that will cause parsing to fail
        String badEvent = makeEvent("server-intent", "{");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(badEvent),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.INVALID_DATA, result.getStatus().getErrorInfo().getKind());
            assertEquals(false, result.isFdv1Fallback());

            synchronizer.close();
        }
    }

    @Test
    public void serializationExceptionPreservesFallbackHeader() throws Exception {
        // Test that when SerializationException occurs, the fallback header from the event is preserved
        // Use definitely malformed JSON that will cause parsing to fail
        String badEvent = makeEvent("server-intent", "{");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.header("x-ld-fd-fallback", "true"),
                Handlers.SSE.start(),
                Handlers.SSE.event(badEvent),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.INVALID_DATA, result.getStatus().getErrorInfo().getKind());
            assertEquals(true, result.isFdv1Fallback());

            synchronizer.close();
        }
    }

    @Test
    public void streamInitDiagnosticRecordedOnSuccessfulChangeset() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();
        long startTime = System.currentTimeMillis();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());

            long timeAfterOpen = System.currentTimeMillis();
            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(1, streamInits.size());
            LDValue init = streamInits.get(0);
            assertFalse(init.get("failed").booleanValue());
            assertThat(init.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(startTime), lessThanOrEqualTo(timeAfterOpen)));
            assertThat(init.get("durationMillis").longValue(), lessThanOrEqualTo(timeAfterOpen - startTime));

            synchronizer.close();
        }
    }

    @Test
    public void streamInitDiagnosticRecordedOnErrorDuringInit() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();
        long startTime = System.currentTimeMillis();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // First connection: 503 error, second connection: successful changeset
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.status(503),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First result should be the error
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result1.getResultType());

            // Second result should be the successful changeset
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result2.getResultType());

            long timeAfterOpen = System.currentTimeMillis();
            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();

            LDValue streamInits = event.get("streamInits");
            assertEquals(2, streamInits.size());
            LDValue init0 = streamInits.get(0);
            assertTrue(init0.get("failed").booleanValue());
            assertThat(init0.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(startTime), lessThanOrEqualTo(timeAfterOpen)));
            assertThat(init0.get("durationMillis").longValue(), lessThanOrEqualTo(timeAfterOpen - startTime));

            LDValue init1 = streamInits.get(1);
            assertFalse(init1.get("failed").booleanValue());
            assertThat(init1.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(init0.get("timestamp").longValue()), lessThanOrEqualTo(timeAfterOpen)));

            synchronizer.close();
        }
    }

    @Test
    public void streamRestartNotRecordedAsFailed() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred1 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String goodbyeEvent = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");
        String payloadTransferred2 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:101)\",\"version\":101}");

        // First connection: changeset + goodbye, second connection: changeset
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred1),
                        Handlers.SSE.event(goodbyeEvent),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred2),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First changeset
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());

            // Goodbye
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());
            assertEquals(SourceSignal.GOODBYE, result2.getStatus().getState());

            // Second changeset after reconnect
            CompletableFuture<FDv2SourceResult> result3Future = synchronizer.next();
            FDv2SourceResult result3 = result3Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result3.getResultType());

            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(2, streamInits.size());
            // Both inits should be successful (goodbye is a deliberate restart, not a failure)
            assertFalse(streamInits.get(0).get("failed").booleanValue());
            assertFalse(streamInits.get(1).get("failed").booleanValue());

            synchronizer.close();
        }
    }

    @Test
    public void nullDiagnosticStoreDoesNotCauseError() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null  // null diagnosticStore
            );

            CompletableFuture<FDv2SourceResult> resultFuture = synchronizer.next();
            FDv2SourceResult result = resultFuture.get(5, TimeUnit.SECONDS);

            assertNotNull(result);
            assertEquals(SourceResultType.CHANGE_SET, result.getResultType());
            assertNotNull(result.getChangeSet());

            synchronizer.close();
        }
    }

    @Test
    public void multipleRestartsRecordMultipleDiagnostics() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred1 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String goodbyeEvent1 = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");
        String payloadTransferred2 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:101)\",\"version\":101}");
        String goodbyeEvent2 = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");
        String payloadTransferred3 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:102)\",\"version\":102}");

        // Three connections: changeset+goodbye, changeset+goodbye, changeset
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred1),
                        Handlers.SSE.event(goodbyeEvent1),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred2),
                        Handlers.SSE.event(goodbyeEvent2),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred3),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First changeset
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());

            // First goodbye
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());

            // Second changeset
            CompletableFuture<FDv2SourceResult> result3Future = synchronizer.next();
            FDv2SourceResult result3 = result3Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result3.getResultType());

            // Second goodbye
            CompletableFuture<FDv2SourceResult> result4Future = synchronizer.next();
            FDv2SourceResult result4 = result4Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result4.getResultType());

            // Third changeset
            CompletableFuture<FDv2SourceResult> result5Future = synchronizer.next();
            FDv2SourceResult result5 = result5Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result5.getResultType());

            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(3, streamInits.size());
            // All three inits should be successful
            assertFalse(streamInits.get(0).get("failed").booleanValue());
            assertFalse(streamInits.get(1).get("failed").booleanValue());
            assertFalse(streamInits.get(2).get("failed").booleanValue());

            synchronizer.close();
        }
    }

    @Test
    public void streamRestartAfterInvalidDataRecordsMultipleDiagnostics() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String invalidPayload = makeEvent("payload-transferred", "{malformed json}");
        String validPayload = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // First connection: invalid data, second connection: valid changeset
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(invalidPayload),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(validPayload),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First result should be interrupted due to invalid data
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result1.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result1.getStatus().getState());

            // Second result should be the valid changeset
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result2.getResultType());

            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(2, streamInits.size());
            // First init should be failed (invalid data), second should be successful
            assertTrue(streamInits.get(0).get("failed").booleanValue());
            assertFalse(streamInits.get(1).get("failed").booleanValue());

            synchronizer.close();
        }
    }

    @Test
    public void multipleErrorsRecordMultipleDiagnostics() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();
        long startTime = System.currentTimeMillis();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // Three connections: 503, 503, successful changeset
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.status(503),
                Handlers.status(503),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First error
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result1.getResultType());

            // Second error
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());

            // Successful changeset
            CompletableFuture<FDv2SourceResult> result3Future = synchronizer.next();
            FDv2SourceResult result3 = result3Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result3.getResultType());

            long timeAfterOpen = System.currentTimeMillis();
            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(3, streamInits.size());

            // First two inits should be failed, last should be successful
            LDValue init0 = streamInits.get(0);
            assertTrue(init0.get("failed").booleanValue());
            assertThat(init0.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(startTime), lessThanOrEqualTo(timeAfterOpen)));

            LDValue init1 = streamInits.get(1);
            assertTrue(init1.get("failed").booleanValue());
            assertThat(init1.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(init0.get("timestamp").longValue()), lessThanOrEqualTo(timeAfterOpen)));

            LDValue init2 = streamInits.get(2);
            assertFalse(init2.get("failed").booleanValue());
            assertThat(init2.get("timestamp").longValue(),
                allOf(greaterThanOrEqualTo(init1.get("timestamp").longValue()), lessThanOrEqualTo(timeAfterOpen)));

            synchronizer.close();
        }
    }

    @Test
    public void errorAfterSuccessfulChangesetRecordsNewDiagnostic() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred1 = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String goodbyeEvent = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");

        // First connection: successful changeset + goodbye, second connection: 503 error, third connection: successful
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred1),
                        Handlers.SSE.event(goodbyeEvent),
                        Handlers.SSE.leaveOpen()),
                Handlers.status(503),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred1),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            // First successful changeset
            CompletableFuture<FDv2SourceResult> result1Future = synchronizer.next();
            FDv2SourceResult result1 = result1Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());

            // Goodbye
            CompletableFuture<FDv2SourceResult> result2Future = synchronizer.next();
            FDv2SourceResult result2 = result2Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());

            // Error
            CompletableFuture<FDv2SourceResult> result3Future = synchronizer.next();
            FDv2SourceResult result3 = result3Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result3.getResultType());

            // Second successful changeset
            CompletableFuture<FDv2SourceResult> result4Future = synchronizer.next();
            FDv2SourceResult result4 = result4Future.get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result4.getResultType());

            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(3, streamInits.size());
            // First init: successful, second init: failed (503), third init: successful
            assertFalse(streamInits.get(0).get("failed").booleanValue());
            assertTrue(streamInits.get(1).get("failed").booleanValue());
            assertFalse(streamInits.get(2).get("failed").booleanValue());

            synchronizer.close();
        }
    }


    @Test
    public void goodbyeAfterEarlierDisconnectRestartsStream() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String goodbyeEvent = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");

        // First connection: changeset, then the server ends the response.
        // Second connection: changeset + goodbye.
        // Third connection: changeset.
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.event(goodbyeEvent),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            FDv2SourceResult result1 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());

            // The server ended the first response
            FDv2SourceResult result2 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result2.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.NETWORK_ERROR, result2.getStatus().getErrorInfo().getKind());

            FDv2SourceResult result3 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result3.getResultType());

            FDv2SourceResult result4 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result4.getResultType());
            assertEquals(SourceSignal.GOODBYE, result4.getStatus().getState());

            // The synchronizer restarts the stream and gets the next changeset
            FDv2SourceResult result5 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result5.getResultType());
            assertEquals(3, server.getRecorder().count());

            // One successful init for each connection that delivered a changeset
            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(3, streamInits.size());
            assertFalse(streamInits.get(0).get("failed").booleanValue());
            assertFalse(streamInits.get(1).get("failed").booleanValue());
            assertFalse(streamInits.get(2).get("failed").booleanValue());

            synchronizer.close();
        }
    }

    @Test
    public void invalidDataAfterEarlierDisconnectRestartsStream() throws Exception {
        DiagnosticStore diagnosticStore = basicDiagnosticStore();

        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String invalidPayload = makeEvent("payload-transferred", "{malformed json}");

        // First connection: changeset, then the server ends the response.
        // Second connection: invalid data.
        // Third connection: changeset.
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(invalidPayload),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    diagnosticStore
            );

            FDv2SourceResult result1 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result1.getResultType());

            // The server ended the first response
            FDv2SourceResult result2 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result2.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result2.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.NETWORK_ERROR, result2.getStatus().getErrorInfo().getKind());

            FDv2SourceResult result3 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result3.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, result3.getStatus().getState());
            assertEquals(DataSourceStatusProvider.ErrorKind.INVALID_DATA, result3.getStatus().getErrorInfo().getKind());

            // The synchronizer restarts the stream and gets the next changeset
            FDv2SourceResult result4 = synchronizer.next().get(5, TimeUnit.SECONDS);
            assertEquals(SourceResultType.CHANGE_SET, result4.getResultType());
            assertEquals(3, server.getRecorder().count());

            // The restart records the failed init. The reconnect does not record a second one.
            LDValue event = diagnosticStore.createEventAndReset(0, 0).getJsonValue();
            LDValue streamInits = event.get("streamInits");
            assertEquals(3, streamInits.size());
            assertFalse(streamInits.get(0).get("failed").booleanValue());
            assertTrue(streamInits.get(1).get("failed").booleanValue());
            assertFalse(streamInits.get(2).get("failed").booleanValue());

            synchronizer.close();
        }
    }

    @Test
    public void closeDuringRestartAfterEarlierDisconnectDoesNotReconnect() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String goodbyeEvent = makeEvent("goodbye", "{\"reason\":\"service-unavailable\"}");

        // First connection: changeset, then the server ends the response.
        // Second connection: changeset + goodbye.
        // Third connection: the synchronizer must not make this request.
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.event(goodbyeEvent),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            // With this initial delay, the reconnect after the goodbye waits at least 200 milliseconds.
            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(200),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            assertEquals(SourceResultType.CHANGE_SET, synchronizer.next().get(5, TimeUnit.SECONDS).getResultType());
            assertEquals(SourceSignal.INTERRUPTED, synchronizer.next().get(5, TimeUnit.SECONDS).getStatus().getState());
            assertEquals(SourceResultType.CHANGE_SET, synchronizer.next().get(5, TimeUnit.SECONDS).getResultType());
            assertEquals(SourceSignal.GOODBYE, synchronizer.next().get(5, TimeUnit.SECONDS).getStatus().getState());

            // Close the synchronizer while the restarted stream waits to reconnect
            Thread.sleep(100);
            synchronizer.close();

            FDv2SourceResult result = synchronizer.next().get(1, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.SHUTDOWN, result.getStatus().getState());

            // Wait longer than the longest possible reconnect delay
            Thread.sleep(1200);
            assertEquals(2, server.getRecorder().count());
        }
    }

    @Test
    public void closeAfterEarlierDisconnectDoesNotReconnect() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        // First connection: changeset, then the server ends the response.
        // Second connection: changeset.
        // Third connection: the synchronizer must not make this request.
        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen()),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            SelectorSource selectorSource = mockSelectorSource();

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            assertEquals(SourceResultType.CHANGE_SET, synchronizer.next().get(5, TimeUnit.SECONDS).getResultType());
            assertEquals(SourceSignal.INTERRUPTED, synchronizer.next().get(5, TimeUnit.SECONDS).getStatus().getState());
            assertEquals(SourceResultType.CHANGE_SET, synchronizer.next().get(5, TimeUnit.SECONDS).getResultType());

            synchronizer.close();

            FDv2SourceResult result = synchronizer.next().get(1, TimeUnit.SECONDS);
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.SHUTDOWN, result.getStatus().getState());

            // Wait longer than the longest possible reconnect delay
            Thread.sleep(1000);
            assertEquals(2, server.getRecorder().count());
        }
    }

    @Test
    public void resetThresholdMetIsReportedAfterStreamStaysHealthy() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    mockSelectorSource(),
                    executor,
                    null,
                    Duration.ofMillis(100),
                    Duration.ofMillis(100),
                    Thread.NORM_PRIORITY,
                    null
            );

            // Read the first valid result, then the result that follows while the stream stays open.
            FDv2SourceResult changeSet = synchronizer.next().get(5, TimeUnit.SECONDS);
            FDv2SourceResult reset = synchronizer.next().get(5, TimeUnit.SECONDS);

            // After the stream stays healthy for the threshold, it reports that the reset threshold was met, with no changes.
            assertFalse(changeSet.isResetThresholdMet());
            assertEquals(SourceResultType.CHANGE_SET, reset.getResultType());
            assertEquals(ChangeSetType.None, reset.getChangeSet().getType());
            assertTrue(reset.isResetThresholdMet());

            synchronizer.close();
        }
    }

    @Test
    public void streamFailureCancelsPendingResetThresholdReport() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");

        try (HttpServer server = HttpServer.start(Handlers.sequential(
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred)),
                Handlers.all(
                        Handlers.SSE.start(),
                        Handlers.SSE.event(serverIntent),
                        Handlers.SSE.event(payloadTransferred),
                        Handlers.SSE.leaveOpen())))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            // The reconnect delay is longer than the reset threshold, so a reset from the first stream
            // would arrive before the second stream connects.
            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    mockSelectorSource(),
                    executor,
                    null,
                    Duration.ofSeconds(2),
                    Duration.ofMillis(500),
                    Thread.NORM_PRIORITY,
                    null
            );

            // Read the results of a stream that ends after one change set, then of a second stream that stays open.
            FDv2SourceResult firstStreamChangeSet = synchronizer.next().get(5, TimeUnit.SECONDS);
            FDv2SourceResult failure = synchronizer.next().get(5, TimeUnit.SECONDS);
            FDv2SourceResult secondStreamChangeSet = synchronizer.next().get(5, TimeUnit.SECONDS);
            FDv2SourceResult reset = synchronizer.next().get(5, TimeUnit.SECONDS);

            // The failure cancels the first stream's timer, so the only report follows the second stream's change set.
            assertEquals(SourceResultType.CHANGE_SET, firstStreamChangeSet.getResultType());
            assertFalse(firstStreamChangeSet.isResetThresholdMet());
            assertEquals(SourceSignal.INTERRUPTED, failure.getStatus().getState());
            assertEquals(SourceResultType.CHANGE_SET, secondStreamChangeSet.getResultType());
            assertFalse(secondStreamChangeSet.isResetThresholdMet());
            assertTrue(reset.isResetThresholdMet());

            synchronizer.close();
        }
    }

    @Test
    public void failureThatKeepsStreamOpenCancelsPendingResetThresholdReport() throws Exception {
        String serverIntent = makeEvent("server-intent", "{\"payloads\":[{\"id\":\"payload-1\",\"target\":100,\"intentCode\":\"xfer-full\",\"reason\":\"payload-missing\"}]}");
        String payloadTransferred = makeEvent("payload-transferred", "{\"state\":\"(p:payload-1:100)\",\"version\":100}");
        String unknownEvent = makeEvent("unknown-event-type", "{}");

        // The stream sends a change set and then an event that it reports as a failure, and stays open.
        try (HttpServer server = HttpServer.start(Handlers.all(
                Handlers.SSE.start(),
                Handlers.SSE.event(serverIntent),
                Handlers.SSE.event(payloadTransferred),
                Handlers.SSE.event(unknownEvent),
                Handlers.SSE.leaveOpen()))) {

            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    mockSelectorSource(),
                    executor,
                    null,
                    Duration.ofMillis(100),
                    Duration.ofSeconds(1),
                    Thread.NORM_PRIORITY,
                    null
            );

            // Read the change set and the failure, then wait well past the reset threshold for another result.
            FDv2SourceResult changeSet = synchronizer.next().get(5, TimeUnit.SECONDS);
            FDv2SourceResult failure = synchronizer.next().get(5, TimeUnit.SECONDS);
            CompletableFuture<FDv2SourceResult> afterFailure = synchronizer.next();
            FDv2SourceResult unexpected = null;
            try {
                unexpected = afterFailure.get(2, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                // No result arrived, which is what the test expects.
            }

            // The failure cancels the timer, so the stream does not report that the reset threshold was met.
            assertEquals(SourceResultType.CHANGE_SET, changeSet.getResultType());
            assertEquals(SourceSignal.INTERRUPTED, failure.getStatus().getState());
            assertNull(unexpected);

            synchronizer.close();
        }
    }

    @Test
    public void certificateFailureIsTerminal() throws Exception {
        ServerTLSConfiguration untrustedCertificate = ServerTLSConfiguration.makeSelfSignedCertificate();

        try (HttpServer server = HttpServer.startSecure(untrustedCertificate, Handlers.SSE.start())) {
            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    mockSelectorSource(),
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // Connect to a server whose certificate the client does not trust.
            FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);

            // A certificate failure is terminal for this synchronizer.
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());

            synchronizer.close();
        }
    }

    @Test
    public void unexpectedExceptionOnStreamThreadIsTerminal() throws Exception {
        try (HttpServer server = HttpServer.start(Handlers.SSE.start())) {
            HttpProperties httpProperties = toHttpProperties(clientContext("sdk-key", baseConfig().build()).getHttp());
            // The selector source throws when the stream connects, which ends the stream thread.
            SelectorSource selectorSource = mock(SelectorSource.class);
            when(selectorSource.getSelector()).thenThrow(new IllegalStateException("unexpected"));

            StreamingSynchronizerImpl synchronizer = new StreamingSynchronizerImpl(
                    httpProperties,
                    server.getUri(),
                    "/stream",
                    testLogger,
                    selectorSource,
                    executor,
                    null,
                    Duration.ofMillis(100),
                    StreamingSynchronizerImpl.RESET_THRESHOLD,
                    Thread.NORM_PRIORITY,
                    null
            );

            // Start the stream.
            FDv2SourceResult result = synchronizer.next().get(5, TimeUnit.SECONDS);

            // The stream thread cannot recover, so the failure is terminal for this synchronizer.
            assertEquals(SourceResultType.STATUS, result.getResultType());
            assertEquals(SourceSignal.TERMINAL_ERROR, result.getStatus().getState());

            synchronizer.close();
        }
    }
}
