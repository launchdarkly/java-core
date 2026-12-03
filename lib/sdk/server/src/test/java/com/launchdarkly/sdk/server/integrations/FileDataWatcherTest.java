package com.launchdarkly.sdk.server.integrations;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogCapture;
import com.launchdarkly.logging.Logs;
import com.launchdarkly.testhelpers.TempDir;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Watchable;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

@SuppressWarnings("javadoc")
public class FileDataWatcherTest {
  private static final LDLogger testLogger = LDLogger.none();
  private static final long WAIT_MILLIS = 10000;
  private static final long QUIET_MILLIS = 300;
  private static final Duration DIRECTORY_RETRY = Duration.ofMillis(50);

  private static void awaitAtLeast(AtomicInteger counter, int expected) throws InterruptedException {
    awaitAtLeast(counter, expected, "change signals");
  }

  private static void awaitAtLeast(AtomicInteger counter, int expected, String what) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_MILLIS;
    while (counter.get() < expected) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("timed out waiting for " + expected + " " + what + ", got " + counter.get());
      }
      Thread.sleep(10);
    }
  }

  private static WatchKey register(Path directory, WatchService watchService) throws IOException {
    return directory.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
  }

  // Creates a symbolic link, or skips the test where the platform or the account cannot create one,
  // as on Windows without the privilege.
  private static void link(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      assumeTrue("symbolic links are not available: " + e, false);
    }
  }

  // Points a link at a new target in one operation, as a ConfigMap update swaps its ..data link.
  private static void swapLink(Path link, Path newTarget) throws IOException {
    Path temporary = link.resolveSibling(link.getFileName() + "_tmp");
    Files.createSymbolicLink(temporary, newTarget);
    Files.move(temporary, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  private static void deleteTree(Path directory) throws IOException {
    try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
      for (Path p : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) {
        Files.delete(p);
      }
    }
  }

  @Test
  public void startSignalsOnceSoThatAChangeBeforeWatchingIsNotMissed() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);
        assertEquals(1, changes.get());
      }
    }
  }

  @Test
  public void workerThreadHasTheConfiguredPriority() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      AtomicReference<Thread> signalled = new AtomicReference<>();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.MIN_PRIORITY,
          testLogger)) {
        watcher.start(() -> {
          signalled.set(Thread.currentThread());
          changes.incrementAndGet();
        });
        // Start signals once on the calling thread; a change is signalled on the worker thread.
        awaitAtLeast(changes, 1);
        Files.write(file, "{\"flags\":{}}".getBytes());
        awaitAtLeast(changes, 2);
        assertEquals(Thread.MIN_PRIORITY, signalled.get().getPriority());
      }
    }
  }

  @Test
  public void modifiedFileSignalsChange() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.write(file, "{\"flagValues\":{}}".getBytes());
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void fileThatDoesNotExistYetSignalsChangeWhenItAppears() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("later.json");
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.write(file, "{}".getBytes());
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void deletedFileSignalsChange() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.delete(file);
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void unrelatedFileInSameDirectoryDoesNotSignal() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.write(dir.getPath().resolve("other.json"), "{}".getBytes());
        Thread.sleep(QUIET_MILLIS);
        assertEquals(1, changes.get());
      }
    }
  }

  @Test
  public void configMapUpdateThatSwapsTheDataLinkSignalsChange() throws Exception {
    // The layout of a mounted ConfigMap: the file is a link through ..data, which links to a
    // versioned directory. An update writes a new directory, swaps ..data to it, and deletes the
    // old one, so no event names the configured file.
    LogCapture logCapture = Logs.capture();
    LDLogger logger = LDLogger.withAdapter(logCapture, "");
    try (TempDir dir = TempDir.create()) {
      Path mount = dir.getPath();
      Path v1 = Files.createDirectory(mount.resolve("..v1"));
      Files.write(v1.resolve("a.json"), "{}".getBytes());
      link(mount.resolve("..data"), mount.resolve("..v1").getFileName());
      Path file = mount.resolve("a.json");
      link(file, mount.resolve("..data").getFileName().resolve("a.json"));
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY, logger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Path v2 = Files.createDirectory(mount.resolve("..v2"));
        Files.write(v2.resolve("a.json"), "{\"flagValues\":{}}".getBytes());
        swapLink(mount.resolve("..data"), v2.getFileName());
        deleteTree(v1);
        awaitAtLeast(changes, 2);
        Thread.sleep(QUIET_MILLIS);

        // The deleted version directory is not reported as a lost directory.
        long warnings = logCapture.getMessages().stream().filter(m -> m.getLevel() == LDLogLevel.WARN).count();
        assertEquals(0, warnings);
      }
    }
  }

  @Test
  public void changeToALinkTargetInAnotherDirectorySignalsChange() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path configured = Files.createDirectory(dir.getPath().resolve("configured"));
      Path other = Files.createDirectory(dir.getPath().resolve("other"));
      Path target = other.resolve("a.json");
      Files.write(target, "{}".getBytes());
      Path file = configured.resolve("a.json");
      link(file, target);
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.write(target, "{\"flagValues\":{}}".getBytes());
        awaitAtLeast(changes, 2);
        Thread.sleep(QUIET_MILLIS);
        int afterEdit = changes.get();

        // An unrelated file next to the target costs no reload.
        Files.write(other.resolve("unrelated.json"), "{}".getBytes());
        Thread.sleep(QUIET_MILLIS);
        assertEquals(afterEdit, changes.get());
      }
    }
  }

  @Test
  public void linkPointedAtAFileInAnotherDirectoryIsFollowedThere() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path configured = Files.createDirectory(dir.getPath().resolve("configured"));
      Path first = Files.createDirectory(dir.getPath().resolve("first"));
      Path second = Files.createDirectory(dir.getPath().resolve("second"));
      Files.write(first.resolve("a.json"), "{}".getBytes());
      Files.write(second.resolve("a.json"), "{\"flagValues\":{}}".getBytes());
      Path file = configured.resolve("a.json");
      link(file, first.resolve("a.json"));
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        swapLink(file, second.resolve("a.json"));
        awaitAtLeast(changes, 2);
        Thread.sleep(QUIET_MILLIS);
        int afterSwap = changes.get();

        // The new target's directory is watched now.
        Files.write(second.resolve("a.json"), "{\"flagValues\":{\"f\":true}}".getBytes());
        awaitAtLeast(changes, afterSwap + 1);
      }
    }
  }

  @Test
  public void directoryThatALinkWasPointedAwayFromIsNoLongerWatched() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path configured = Files.createDirectory(dir.getPath().resolve("configured"));
      Path first = Files.createDirectory(dir.getPath().resolve("first"));
      Path second = Files.createDirectory(dir.getPath().resolve("second"));
      Files.write(first.resolve("a.json"), "{}".getBytes());
      Files.write(second.resolve("a.json"), "{}".getBytes());
      Path file = configured.resolve("a.json");
      link(file, first.resolve("a.json"));
      Map<Path, WatchKey> keys = new ConcurrentHashMap<>();
      FileDataWatcher.Registrar registrar = (directory, watchService) -> {
        WatchKey key = register(directory, watchService);
        keys.put(directory, key);
        return key;
      };
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY,
          FileSystems.getDefault().newWatchService(), registrar, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);
        WatchKey firstKey = keys.get(first.toRealPath());
        assertTrue(firstKey.isValid());

        swapLink(file, second.resolve("a.json"));
        awaitAtLeast(changes, 2);

        // The first directory holds no target now, so its watch is cancelled. The second one is watched.
        assertFalse(firstKey.isValid());
        assertTrue(keys.get(second.toRealPath()).isValid());
      }
    }
  }

  @Test
  public void configuredDirectoryThatALinkLeadsIntoThroughAnotherPathStaysWatched() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path real = Files.createDirectory(dir.getPath().resolve("real"));
      Path other = Files.createDirectory(dir.getPath().resolve("other"));
      Files.write(real.resolve("b.json"), "{}".getBytes());
      Files.write(other.resolve("c.json"), "{}".getBytes());
      Files.write(other.resolve("d.json"), "{}".getBytes());
      Path configured = dir.getPath().resolve("configured");
      link(configured, real);
      // The configured directory is reached through a link, and the configured file leads to a file
      // next to it. The watch service returns the configured directory's key for the target's directory.
      Path file = configured.resolve("a.json");
      link(file, real.resolve("b.json"));
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY,
          testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        // Pointing the link away from that directory must not cancel the watch on the configured directory.
        swapLink(file, other.resolve("c.json"));
        awaitAtLeast(changes, 2);
        Thread.sleep(QUIET_MILLIS);
        int afterSwap = changes.get();

        swapLink(file, other.resolve("d.json"));
        awaitAtLeast(changes, afterSwap + 1);
      }
    }
  }

  @Test
  public void relativePathIsWatchedByItsAbsoluteLocation() throws Exception {
    // The watcher must compare the directory-relative event name against the same absolute form
    // it registered, whatever form the caller used.
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("sub").resolve("..").resolve("a.json");
      Files.createDirectories(dir.getPath().resolve("sub"));
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        Files.write(file, "{\"flagValues\":{}}".getBytes());
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void deletedAndRecreatedDirectoryIsWatchedAgain() throws Exception {
    LogCapture logCapture = Logs.capture();
    LDLogger logger = LDLogger.withAdapter(logCapture, "");
    try (TempDir dir = TempDir.create()) {
      Path sub = dir.getPath().resolve("sub");
      Files.createDirectory(sub);
      Path file = sub.resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY, logger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        // Delete the file and then its directory, and let the deletion notifications settle.
        Files.delete(file);
        Files.delete(sub);
        awaitAtLeast(changes, 2);
        Thread.sleep(QUIET_MILLIS);
        int afterDeletion = changes.get();

        // A file written into the recreated directory must be reported.
        Files.createDirectory(sub);
        Files.write(file, "{\"flagValues\":{}}".getBytes());
        awaitAtLeast(changes, afterDeletion + 1);

        // The lost directory is reported once, not on every registration attempt.
        long warnings = logCapture.getMessages().stream().filter(m -> m.getLevel() == LDLogLevel.WARN).count();
        assertEquals(1, warnings);
      }
    }
  }

  // On macOS the JDK's watch service examines each directory on an interval. When a directory is
  // gone, it cancels the key and signals it with no events, also for the files that were in it. The
  // scripted watch service delivers such a key, so these tests run the same way on every platform.

  @Test
  public void configuredDirectoryGoneWithItsFileSignalsChangeWhenItsKeyHasNoEvents() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path sub = Files.createDirectory(dir.getPath().resolve("sub"));
      Path file = sub.resolve("a.json");
      Files.write(file, "{}".getBytes());
      ScriptedWatchService watchService = new ScriptedWatchService();
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY,
          watchService, watchService.registrar(), testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);

        Files.delete(file);
        Files.delete(sub);
        watchService.signalGone(sub);
        // The file is gone, so a reload must remove its overrides.
        awaitAtLeast(changes, 2);

        // The directory is registered again once it exists.
        Files.createDirectory(sub);
        Files.write(file, "{}".getBytes());
        awaitAtLeast(changes, 3);
      }
    }
  }

  @Test
  public void configuredDirectoryGoneWithoutTheFileDoesNotSignal() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path sub = Files.createDirectory(dir.getPath().resolve("sub"));
      Path file = sub.resolve("a.json");
      ScriptedWatchService watchService = new ScriptedWatchService();
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY,
          watchService, watchService.registrar(), testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);

        Files.delete(sub);
        watchService.signalGone(sub);
        // The worker handled the key once it tries to register the directory again.
        int attemptsBefore = watchService.registrationAttempts.get();
        awaitAtLeast(watchService.registrationAttempts, attemptsBefore + 1, "registration attempts");
        // The file did not exist before, so nothing changed that needs a reload.
        assertEquals(1, changes.get());
      }
    }
  }

  // A watch service that signals a key only when the test says that its directory is gone.
  private static final class ScriptedWatchService implements WatchService {
    final AtomicInteger registrationAttempts = new AtomicInteger();
    private final Map<Path, ScriptedKey> keys = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<WatchKey> signalled = new LinkedBlockingQueue<>();
    private volatile boolean closed;

    // Registers like the real watch service: a directory that does not exist cannot be registered.
    FileDataWatcher.Registrar registrar() {
      return (directory, watchService) -> {
        registrationAttempts.incrementAndGet();
        if (!Files.isDirectory(directory)) {
          throw new NoSuchFileException(directory.toString());
        }
        ScriptedKey key = new ScriptedKey(directory);
        keys.put(directory, key);
        return key;
      };
    }

    void signalGone(Path directory) {
      ScriptedKey key = keys.get(directory.toAbsolutePath().normalize());
      assertNotNull("directory is not registered: " + directory, key);
      key.cancel();
      signalled.add(key);
    }

    @Override
    public void close() {
      closed = true;
    }

    @Override
    public WatchKey poll() {
      checkOpen();
      return signalled.poll();
    }

    @Override
    public WatchKey poll(long timeout, TimeUnit unit) throws InterruptedException {
      checkOpen();
      return signalled.poll(timeout, unit);
    }

    @Override
    public WatchKey take() throws InterruptedException {
      checkOpen();
      return signalled.take();
    }

    private void checkOpen() {
      if (closed) {
        throw new ClosedWatchServiceException();
      }
    }
  }

  private static final class ScriptedKey implements WatchKey {
    private final Path directory;
    private volatile boolean valid = true;

    ScriptedKey(Path directory) {
      this.directory = directory;
    }

    @Override
    public boolean isValid() {
      return valid;
    }

    @Override
    public List<WatchEvent<?>> pollEvents() {
      return Collections.emptyList();
    }

    @Override
    public boolean reset() {
      return valid;
    }

    @Override
    public void cancel() {
      valid = false;
    }

    @Override
    public Watchable watchable() {
      return directory;
    }
  }

  @Test
  public void directoryMissingAtStartIsWatchedOnceItExists() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path sub = dir.getPath().resolve("later");
      Path file = sub.resolve("a.json");
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        // Create the directory and write the file into it.
        Files.createDirectory(sub);
        Files.write(file, "{}".getBytes());
        // The file is reported even though its directory did not exist when watching began.
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void exceptionFromARegistrationAttemptIsRetriedOnTheSchedule() throws Exception {
    // A directory that cannot be registered is not watched yet, as when it does not exist. That is
    // not an unexpected error, and each attempt is not logged again.
    LogCapture logCapture = Logs.capture();
    retryOfAMissingDirectorySurvives(() -> new SecurityException("access denied"), LDLogger.withAdapter(logCapture, ""));
    assertFalse(logCapture.getMessages().stream().anyMatch(m -> m.getLevel() == LDLogLevel.ERROR));
  }

  @Test
  public void errorFromARegistrationAttemptIsLoggedAndRetriedOnTheSchedule() throws Exception {
    // An Error passes every handler for a failed registration and reaches the worker's last guard.
    LogCapture logCapture = Logs.capture();
    retryOfAMissingDirectorySurvives(() -> new Error("simulated"), LDLogger.withAdapter(logCapture, ""));
    assertTrue(logCapture.getMessages().stream().anyMatch(m -> m.getLevel() == LDLogLevel.ERROR
        && m.getText().contains("Unexpected error while watching files for changes")));
  }

  // A missing directory is created, but registering it fails until the test allows it. The worker
  // must keep trying on its schedule, not stop and not try again at once, and then watch it.
  private static void retryOfAMissingDirectorySurvives(Supplier<Throwable> failure, LDLogger logger)
      throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path sub = dir.getPath().resolve("later");
      Path file = sub.resolve("a.json");
      AtomicBoolean denied = new AtomicBoolean(true);
      AtomicInteger deniedAttempts = new AtomicInteger();
      FileDataWatcher.Registrar registrar = (directory, watchService) -> {
        if (Files.isDirectory(directory) && denied.get()) {
          deniedAttempts.incrementAndGet();
          Throwable t = failure.get();
          if (t instanceof Error) {
            throw (Error) t;
          }
          throw (RuntimeException) t;
        }
        return register(directory, watchService);
      };
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY,
          FileSystems.getDefault().newWatchService(), registrar, logger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);

        Files.createDirectory(sub);
        awaitAtLeast(deniedAttempts, 3, "registration attempts");
        Thread.sleep(QUIET_MILLIS);
        // About one attempt for each retry delay. An attempt repeated at once would make thousands.
        int attempts = deniedAttempts.get();
        assertTrue("attempts: " + attempts, attempts < 50);

        denied.set(false);
        Files.write(file, "{}".getBytes());
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void linkTargetDirectoryThatCannotBeWatchedDoesNotStopWatching() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path conf = Files.createDirectory(dir.getPath().resolve("conf"));
      Path data = Files.createDirectory(dir.getPath().resolve("data"));
      Files.write(data.resolve("a.json"), "{}".getBytes());
      Files.write(data.resolve("b.json"), "{}".getBytes());
      Path file = conf.resolve("a.json");
      link(file, data.resolve("a.json"));
      Path deniedDirectory = data.toRealPath();
      FileDataWatcher.Registrar registrar = (directory, watchService) -> {
        if (directory.equals(deniedDirectory)) {
          throw new SecurityException("access denied");
        }
        return register(directory, watchService);
      };
      AtomicInteger changes = new AtomicInteger();
      try (FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY,
          FileSystems.getDefault().newWatchService(), registrar, testLogger)) {
        watcher.start(changes::incrementAndGet);
        awaitAtLeast(changes, 1);
        Thread.sleep(QUIET_MILLIS);

        // The configured directory is still watched, so pointing the link at another file is reported.
        swapLink(file, data.resolve("b.json"));
        awaitAtLeast(changes, 2);
      }
    }
  }

  @Test
  public void closeEndsTheWorkerWhileADirectoryIsMissing() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("later").resolve("a.json");
      AtomicInteger changes = new AtomicInteger();
      FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), DIRECTORY_RETRY, testLogger);
      watcher.start(changes::incrementAndGet);
      awaitAtLeast(changes, 1);

      // Close while the worker is waiting for its next registration attempt.
      watcher.close();
      // The worker must end instead of continuing to retry.
      assertTrue(watcher.awaitStop(WAIT_MILLIS));
    }
  }

  @Test
  public void closeStopsSignalsAndIsIdempotent() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = dir.getPath().resolve("a.json");
      Files.write(file, "{}".getBytes());
      AtomicInteger changes = new AtomicInteger();
      FileDataWatcher watcher = FileDataWatcher.create(Collections.singletonList(file), Thread.NORM_PRIORITY, testLogger);
      watcher.start(changes::incrementAndGet);
      awaitAtLeast(changes, 1);
      watcher.close();
      watcher.close();

      Files.write(file, "{\"flagValues\":{}}".getBytes());
      Thread.sleep(QUIET_MILLIS);
      assertEquals(1, changes.get());
    }
  }
}
