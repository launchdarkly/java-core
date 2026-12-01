package com.launchdarkly.sdk.server.integrations;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogCapture;
import com.launchdarkly.logging.Logs;
import com.launchdarkly.testhelpers.TempDir;

import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@SuppressWarnings("javadoc")
public class FileDataPollerTest {
  private static final LDLogger testLogger = LDLogger.none();
  private static final Duration INTERVAL = Duration.ofMillis(20);
  private static final long WAIT_MILLIS = 5000;
  private static final long QUIET_MILLIS = 250;
  // Long enough for a rewrite that the poller observed in several steps to be fully reported.
  private static final long SETTLE_MILLIS = 100;

  private final ScheduledThreadPoolExecutor executor = FileDataReloader.newExecutor(Thread.NORM_PRIORITY);

  @After
  public void shutDownExecutor() {
    executor.shutdownNow();
  }

  private static void awaitCount(AtomicInteger counter, int expected) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_MILLIS;
    while (counter.get() < expected) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("timed out waiting for " + expected + " change signals, got " + counter.get());
      }
      Thread.sleep(5);
    }
  }

  private static Path createFile(TempDir dir, String name, String contents, long modifiedMillis) throws Exception {
    Path path = dir.getPath().resolve(name);
    Files.write(path, contents.getBytes());
    Files.setLastModifiedTime(path, FileTime.fromMillis(modifiedMillis));
    return path;
  }

  private static void rewrite(Path path, String contents, long modifiedMillis) throws Exception {
    Files.write(path, contents.getBytes());
    Files.setLastModifiedTime(path, FileTime.fromMillis(modifiedMillis));
  }

  @Test
  public void detectsModifiedTimeChange() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        Thread.sleep(QUIET_MILLIS);
        assertEquals(0, changes.get());

        rewrite(file, "{}", 2000_000); // same size, new modified time
        awaitCount(changes, 1);
      }
    }
  }

  @Test
  public void detectsSizeChangeWithSameModifiedTime() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        rewrite(file, "{\"flagValues\":{}}", 1000_000);
        awaitCount(changes, 1);
      }
    }
  }

  // The poller updates its baseline after a change, so it goes quiet once the file is stable. It
  // does not promise one callback per logical change: a rewrite is not atomic, and a poll that
  // lands between its steps legitimately reports an extra change, which the reloader absorbs.
  @Test
  public void stopsFiringWhenFileIsStable() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        rewrite(file, "{}", 2000_000);
        awaitCount(changes, 1);
        Thread.sleep(SETTLE_MILLIS);
        int settled = changes.get();
        Thread.sleep(QUIET_MILLIS);
        assertEquals(settled, changes.get());
      }
    }
  }

  @Test
  public void detectsFileAppearing() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("later.json");
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        Thread.sleep(QUIET_MILLIS);
        assertEquals(0, changes.get());

        Files.write(file, "{}".getBytes());
        awaitCount(changes, 1);
      }
    }
  }

  @Test
  public void detectsFileDisappearing() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        Files.delete(file);
        awaitCount(changes, 1);
      }
    }
  }

  @Test
  public void watchesEveryConfiguredFile() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path first = createFile(dir, "a.json", "{}", 1000_000);
      Path second = createFile(dir, "b.json", "{}", 1000_000);
      List<Path> paths = Arrays.asList(first, second);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataPoller poller = new FileDataPoller(paths, INTERVAL, changes::incrementAndGet, testLogger,
          executor)) {
        rewrite(second, "{}", 2000_000);
        awaitCount(changes, 1);
        rewrite(first, "{}", 2000_000);
        awaitCount(changes, 2);
      }
    }
  }

  @Test
  public void stopsOnClose() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet, testLogger,
          executor);
      poller.close();
      poller.close(); // idempotent

      rewrite(file, "{}", 2000_000);
      Thread.sleep(QUIET_MILLIS);
      assertEquals(0, changes.get());
    }
  }

  @Test
  public void closeLeavesTheExecutorRunningForOtherTasks() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, changes::incrementAndGet,
          testLogger, executor);
      poller.close();

      CountDownLatch ran = new CountDownLatch(1);
      executor.execute(ran::countDown);
      assertTrue(ran.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));
      rewrite(file, "{}", 2000_000);
      Thread.sleep(QUIET_MILLIS);
      assertEquals(0, changes.get());
    }
  }

  @Test
  public void closeReturnsWhileCallbackBlocks() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, () -> {
        entered.countDown();
        try {
          release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }, testLogger, executor);
      rewrite(file, "{}", 2000_000);
      assertTrue(entered.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));

      long start = System.currentTimeMillis();
      poller.close();
      assertThat(System.currentTimeMillis() - start, lessThan(1000L));
      release.countDown();
    }
  }

  @Test
  public void pollingContinuesAfterTheCallbackThrows() throws Exception {
    LogCapture logCapture = Logs.capture();
    LDLogger logger = LDLogger.withAdapter(logCapture, "");
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      Runnable onChange = () -> {
        if (changes.incrementAndGet() == 1) {
          throw new IllegalStateException("consumer failed");
        }
      };
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, onChange, logger, executor)) {
        // The first change makes the callback throw.
        rewrite(file, "{}", 2000_000);
        awaitCount(changes, 1);

        // The next change must still be detected and delivered, and the failure logged as an error.
        rewrite(file, "{}", 3000_000);
        awaitCount(changes, 2);
        assertTrue(logCapture.getMessages().stream().anyMatch(m -> m.getLevel() == LDLogLevel.ERROR));
      }
    }
  }

  @Test
  public void examinationsContinueAfterTheCallbackThrowsAnError() throws Exception {
    LogCapture logCapture = Logs.capture();
    LDLogger logger = LDLogger.withAdapter(logCapture, "");
    try (TempDir dir = TempDir.create()) {
      Path file = createFile(dir, "a.json", "{}", 1000_000);
      AtomicInteger changes = new AtomicInteger();
      Runnable onChange = () -> {
        if (changes.incrementAndGet() == 1) {
          throw new Error("simulated");
        }
      };
      try (FileDataPoller poller = new FileDataPoller(Collections.singletonList(file), INTERVAL, onChange, logger, executor)) {
        rewrite(file, "{}", 2000_000);
        awaitCount(changes, 1);

        rewrite(file, "{}", 3000_000);
        awaitCount(changes, 2);
        assertTrue(logCapture.getMessages().stream().anyMatch(m -> m.getLevel() == LDLogLevel.ERROR));
      }
    }
  }

  @Test
  public void unreadableAttributesCountAsAbsent() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path missing = dir.getPath().resolve("nope").resolve("missing.json");
      List<FileDataPoller.FileState> states = FileDataPoller.observeAll(Collections.singletonList(missing));
      assertEquals(FileDataPoller.FileState.ABSENT, states.get(0));
    }
  }
}
