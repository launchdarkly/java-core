package com.launchdarkly.sdk.server.integrations;

import com.launchdarkly.logging.LDLogLevel;
import com.launchdarkly.logging.LogCapture;
import com.launchdarkly.logging.Logs;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.server.Components;
import com.launchdarkly.sdk.server.LDConfig;
import com.launchdarkly.sdk.server.TestComponents;
import com.launchdarkly.sdk.server.integrations.FileOverrides.ChangeDetection;
import com.launchdarkly.sdk.server.subsystems.ClientContext;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.DataKind;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.ItemDescriptor;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.KeyedItems;
import com.launchdarkly.sdk.server.subsystems.OverrideSink;
import com.launchdarkly.sdk.server.subsystems.OverrideSource;
import com.launchdarkly.testhelpers.TempDir;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.launchdarkly.sdk.server.DataModel.FEATURES;
import static com.launchdarkly.sdk.server.DataModel.SEGMENTS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

@SuppressWarnings("javadoc")
public class FileOverrideSourceTest {
  private static final long WAIT_MILLIS = 10000;

  private final LogCapture logCapture = Logs.capture();
  private final ClientContext context = TestComponents.clientContext("sdk-key",
      new LDConfig.Builder().logging(Components.logging(logCapture).level(LDLogLevel.DEBUG)).build());
  private final List<OverrideSource> sources = new ArrayList<>();

  @After
  public void closeSources() throws Exception {
    for (OverrideSource s : sources) {
      s.close();
    }
  }

  /**
   * Records every snapshot the source supplies, as a map of kind name to key to item.
   */
  static final class RecordingSink implements OverrideSink {
    final BlockingQueue<Map<String, Map<String, ItemDescriptor>>> snapshots = new LinkedBlockingQueue<>();

    @Override
    public void setOverrides(Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>> data) {
      Map<String, Map<String, ItemDescriptor>> snapshot = new HashMap<>();
      snapshot.put(FEATURES.getName(), new HashMap<>());
      snapshot.put(SEGMENTS.getName(), new HashMap<>());
      for (Map.Entry<DataKind, KeyedItems<ItemDescriptor>> kind : data) {
        Map<String, ItemDescriptor> items = snapshot.computeIfAbsent(kind.getKey().getName(), k -> new HashMap<>());
        for (Map.Entry<String, ItemDescriptor> item : kind.getValue().getItems()) {
          items.put(item.getKey(), item.getValue());
        }
      }
      snapshots.add(snapshot);
    }

    Map<String, Map<String, ItemDescriptor>> await() throws InterruptedException {
      Map<String, Map<String, ItemDescriptor>> s = snapshots.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
      if (s == null) {
        throw new AssertionError("timed out waiting for an override snapshot");
      }
      return s;
    }

    void assertNoSnapshot(long millis) throws InterruptedException {
      assertNull(snapshots.poll(millis, TimeUnit.MILLISECONDS));
    }
  }

  private OverrideSource start(FileOverrideSourceBuilder builder, RecordingSink sink) {
    OverrideSource source = builder.build(context);
    sources.add(source);
    source.start(sink);
    return source;
  }

  private static String flagValue(Map<String, Map<String, ItemDescriptor>> snapshot, String key) {
    ItemDescriptor item = snapshot.get(FEATURES.getName()).get(key);
    if (item == null) {
      return null;
    }
    LDValue json = LDValue.parse(FEATURES.serialize(item));
    return json.get("variations").get(0).stringValue();
  }

  private static Path write(TempDir dir, String name, String contents) throws Exception {
    Path p = dir.getPath().resolve(name);
    Files.write(p, contents.getBytes());
    return p;
  }

  private static String docWith(String key, String value) {
    return "{\"flagValues\":{\"" + key + "\":\"" + value + "\"}}";
  }

  @Test
  public void buildRequiresFilePaths() {
    try {
      FileOverrides.source().build(context);
      fail("expected exception");
    } catch (IllegalArgumentException e) {
      assertThat(e.getMessage(), containsString("no file paths"));
    }
  }

  @Test
  public void buildRequiresChangeDetectionMode() {
    try {
      FileOverrides.source().filePaths("x.json").changeDetection(null).build(context);
      fail("expected exception");
    } catch (IllegalArgumentException e) {
      assertThat(e.getMessage(), containsString("change detection"));
    }
  }

  @Test
  public void buildRequiresPollInterval() {
    try {
      FileOverrides.source().filePaths("x.json").pollInterval(null).build(context);
      fail("expected exception");
    } catch (IllegalArgumentException e) {
      assertThat(e.getMessage(), containsString("poll interval"));
    }
  }

  @Test
  public void buildRejectsWatchingAPathOnAnotherFileSystem() throws Exception {
    // The default watch service cannot watch such a path. Rejecting it here reports the
    // configuration error when the client is created, instead of a failure when the source starts.
    try (TempDir dir = TempDir.create(); FileSystem zip = newZipFileSystem(dir)) {
      Path file = zip.getPath("/overrides.json");
      try {
        FileOverrides.source().filePaths(file).changeDetection(ChangeDetection.WATCHING).build(context);
        fail("expected exception");
      } catch (IllegalArgumentException e) {
        assertThat(e.getMessage(), containsString("can watch only files on the default file system"));
      }
    }
  }

  @Test
  public void pollingLoadsAPathOnAnotherFileSystem() throws Exception {
    try (TempDir dir = TempDir.create(); FileSystem zip = newZipFileSystem(dir)) {
      Path file = zip.getPath("/overrides.json");
      Files.write(file, docWith("flag", "value").getBytes(StandardCharsets.UTF_8));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file).changeDetection(ChangeDetection.POLLING), sink);

      assertEquals("value", flagValue(sink.await(), "flag"));
    }
  }

  private static FileSystem newZipFileSystem(TempDir dir) throws Exception {
    URI uri = URI.create("jar:" + dir.getPath().resolve("overrides.zip").toUri());
    return FileSystems.newFileSystem(uri, Collections.singletonMap("create", "true"));
  }

  @Test
  public void nullDuplicateKeysHandlingSelectsFail() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path a = write(dir, "a.json", docWith("flag", "a"));
      Path b = write(dir, "b.json", docWith("flag", "b"));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(a, b).duplicateKeysHandling(null), sink);
      sink.assertNoSnapshot(200);
      assertThat(logCapture.getMessageStrings(), hasItem(allOf(startsWith("ERROR:Unable to load flags: "),
          containsString("in features, key \"flag\" was already defined"), containsString(b.toString()))));
    }
  }

  @Test
  public void repeatedPathIsDroppedWithAWarning() throws Exception {
    // Under the default fail handling the same file listed twice would make every one of its
    // keys a duplicate of itself. The repeat is ignored and the file loads once.
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "a.json", docWith("flag", "value"));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file, file), sink);

      assertEquals("value", flagValue(sink.await(), "flag"));
      assertThat(logCapture.getMessageStrings(),
          hasItem("WARN:File paths list the same file more than once; the repeats are ignored"));
    }
  }

  @Test
  public void initialLoadCompletesBeforeStartReturns() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json",
          "{\"flags\":{\"full\":{\"key\":\"full\",\"version\":7,\"on\":true,\"variations\":[\"x\"],\"fallthrough\":{\"variation\":0}}},"
          + "\"flagValues\":{\"simple\":\"value\"},"
          + "\"segments\":{\"seg\":{\"key\":\"seg\",\"version\":3,\"included\":[\"u\"]}}}");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);

      Map<String, Map<String, ItemDescriptor>> snapshot = sink.snapshots.poll();
      assertNotNull("the initial snapshot must be supplied before start returns", snapshot);
      assertEquals(7, snapshot.get(FEATURES.getName()).get("full").getVersion());
      assertEquals("value", flagValue(snapshot, "simple"));
      // A value-only entry is a flag served by fallthrough with version 0.
      ItemDescriptor simple = snapshot.get(FEATURES.getName()).get("simple");
      assertEquals(0, simple.getVersion());
      LDValue simpleJson = LDValue.parse(FEATURES.serialize(simple));
      assertEquals(LDValue.of(true), simpleJson.get("on"));
      assertEquals(LDValue.of(0), simpleJson.get("fallthrough").get("variation"));
      assertEquals(LDValue.ofNull(), simpleJson.get("offVariation"));
      assertEquals(3, snapshot.get(SEGMENTS.getName()).get("seg").getVersion());
      assertThat(logCapture.getMessageStrings(), hasItem(
          "INFO:Flag overrides in effect: 2 flags, 1 segment (" + file + ": 2 flags, 1 segment)"));
    }
  }

  @Test
  public void loadsYamlDocument() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.yaml", "flagValues:\n  yaml-flag: \"override-value\"\n");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);
      assertEquals("override-value", flagValue(sink.await(), "yaml-flag"));
    }
  }

  @Test
  public void mergesFilesInConfiguredOrderWithIgnoreHandling() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path first = write(dir, "first.json", docWith("shared", "first"));
      Path second = write(dir, "second.json", "{\"flagValues\":{\"shared\":\"second\",\"only-second\":\"x\"}}");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(first, second)
          .duplicateKeysHandling(FileData.DuplicateKeysHandling.IGNORE), sink);

      Map<String, Map<String, ItemDescriptor>> snapshot = sink.await();
      assertEquals("first", flagValue(snapshot, "shared"));
      assertEquals("x", flagValue(snapshot, "only-second"));
      assertThat(logCapture.getMessageStrings(), hasItem(
          "INFO:Flag overrides in effect: 2 flags (" + first + ": 1 flag; " + second + ": 1 flag)"));
    }
  }

  @Test
  public void duplicateKeysFailTheLoadByDefault() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path a = write(dir, "a.json", docWith("flag", "a"));
      Path b = write(dir, "b.json", docWith("flag", "b"));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(a, b), sink);
      sink.assertNoSnapshot(200);
    }
  }

  @Test
  public void missingFileContributesNoEntriesAndIsNotAnError() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path present = write(dir, "present.json", docWith("flag", "value"));
      Path missing = dir.getPath().resolve("missing.json");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(present, missing), sink);

      Map<String, Map<String, ItemDescriptor>> snapshot = sink.await();
      assertEquals("value", flagValue(snapshot, "flag"));
      assertEquals(1, snapshot.get(FEATURES.getName()).size());
      for (String message : logCapture.getMessageStrings()) {
        assertTrue("unexpected error log: " + message, !message.startsWith("ERROR:"));
      }
      assertThat(logCapture.getMessageStrings(), hasItem(
          "INFO:Flag overrides in effect: 1 flag (" + present + ": 1 flag; " + missing + ": absent)"));
    }
  }

  @Test
  public void startsWithNoFilesAndLogsNoneInEffect() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path missing = dir.getPath().resolve("missing.json");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(missing), sink);

      Map<String, Map<String, ItemDescriptor>> snapshot = sink.await();
      assertTrue(snapshot.get(FEATURES.getName()).isEmpty());
      assertThat(logCapture.getMessageStrings(), hasItem("INFO:Flag overrides: none in effect (" + missing + ": absent)"));
    }
  }

  @Test
  public void emptyDocumentLogsNoEntries() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "empty.json", "{}");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);
      sink.await();
      assertThat(logCapture.getMessageStrings(), hasItem("INFO:Flag overrides: none in effect (" + file + ": no entries)"));
    }
  }

  @Test
  public void emptyYamlFileAtStartupHasNoEntries() throws Exception {
    for (String contents : new String[] { "", "  \n\n" }) {
      try (TempDir dir = TempDir.create()) {
        Path file = write(dir, "overrides.yaml", contents);
        RecordingSink sink = new RecordingSink();
        start(FileOverrides.source().filePaths(file), sink);
        assertTrue(sink.await().get(FEATURES.getName()).isEmpty());
        assertThat(logCapture.getMessageStrings(), hasItem("INFO:Flag overrides: none in effect (" + file + ": no entries)"));
      }
    }
  }

  @Test
  public void emptyJsonFileAtStartupFailsToLoad() throws Exception {
    for (String name : new String[] { "overrides.json", "overrides" }) {
      for (String contents : new String[] { "", " \n\t\n" }) {
        try (TempDir dir = TempDir.create()) {
          Path file = write(dir, name, contents);
          RecordingSink sink = new RecordingSink();
          start(FileOverrides.source().filePaths(file), sink);
          sink.assertNoSnapshot(200);
          assertThat(logCapture.getMessageStrings(), hasItem("ERROR:Unable to load flags: file " + file
              + ": the file has no content, which is not a JSON document; to remove its overrides, delete the file"
              + " or write {}"));
        }
      }
    }
  }

  @Test
  public void malformedFileAtStartupSuppliesNothingAndLogsError() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "bad.json", "{\"flagValues\"");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);
      sink.assertNoSnapshot(200);
      assertThat(logCapture.getMessageStrings(), hasItem(startsWith("ERROR:Unable to load flags:")));
    }
  }

  private void awaitLogMessage(String message) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_MILLIS;
    while (!logCapture.getMessageStrings().contains(message)) {
      if (System.currentTimeMillis() > deadline) {
        fail("expected log message " + message + " but got " + logCapture.getMessageStrings());
      }
      Thread.sleep(20);
    }
  }

  // An edit that adds an entry marked as deleted fails the reload like a malformed edit: the
  // overrides in effect stay, nothing is supplied, and the failure names the file and the key. Other
  // changes in the same edit are not applied either.
  private void entryMarkedAsDeletedFailsTheReload(String document, String kind, String key) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);
      assertEquals("first", flagValue(sink.await(), "flag"));

      Files.write(file, document.getBytes());
      awaitLogMessage("ERROR:Unable to load flags: file " + file + ": " + kind + " \"" + key
          + "\" is marked as deleted; remove the entry to remove its override");
      sink.assertNoSnapshot(200);

      // Removing the entry corrects the file.
      Files.write(file, docWith("flag", "second").getBytes());
      assertEquals("second", flagValue(sink.await(), "flag"));
    }
  }

  @Test
  public void flagMarkedAsDeletedFailsTheReloadAndKeepsTheOverrides() throws Exception {
    entryMarkedAsDeletedFailsTheReload("{\"flagValues\":{\"flag\":\"changed\"},"
        + "\"flags\":{\"gone\":{\"key\":\"gone\",\"version\":1,\"deleted\":true}}}", "flag", "gone");
  }

  @Test
  public void segmentMarkedAsDeletedFailsTheReloadAndKeepsTheOverrides() throws Exception {
    entryMarkedAsDeletedFailsTheReload("{\"flagValues\":{\"flag\":\"changed\"},"
        + "\"segments\":{\"gone\":{\"key\":\"gone\",\"version\":1,\"deleted\":true}}}", "segment", "gone");
  }

  @Test
  public void entriesWithDeletedFalseLoad() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json",
          "{\"flags\":{\"flag\":{\"key\":\"flag\",\"version\":1,\"on\":true,\"variations\":[\"value\"],"
          + "\"fallthrough\":{\"variation\":0},\"deleted\":false}},"
          + "\"segments\":{\"seg\":{\"key\":\"seg\",\"version\":1,\"deleted\":false}}}");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file), sink);

      Map<String, Map<String, ItemDescriptor>> snapshot = sink.await();
      assertEquals("value", flagValue(snapshot, "flag"));
      assertNotNull(snapshot.get(SEGMENTS.getName()).get("seg").getItem());
    }
  }

  private void reloadsOnChange(ChangeDetection mode) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file).changeDetection(mode).pollInterval(Duration.ofSeconds(1)), sink);
      assertEquals("first", flagValue(sink.await(), "flag"));

      // A changed file is reloaded.
      Files.write(file, docWith("flag", "second").getBytes());
      assertEquals("second", flagValue(sink.await(), "flag"));

      // A malformed edit keeps the last good overrides and supplies nothing.
      Files.write(file, "{\"flagValues\"".getBytes());
      sink.assertNoSnapshot(1500);
      assertThat(logCapture.getMessageStrings(), hasItem(startsWith("ERROR:Unable to load flags:")));

      // A later good edit is applied.
      Files.write(file, docWith("flag", "third").getBytes());
      assertEquals("third", flagValue(sink.await(), "flag"));

      // Deleting the file removes its overrides.
      Files.delete(file);
      assertTrue(sink.await().get(FEATURES.getName()).isEmpty());

      // Recreating the file brings them back.
      Files.write(file, docWith("flag", "fourth").getBytes());
      assertEquals("fourth", flagValue(sink.await(), "flag"));
    }
  }

  @Test
  public void pollingModeReloadsOnChange() throws Exception {
    reloadsOnChange(ChangeDetection.POLLING);
  }

  @Test
  public void watchingModeReloadsOnChange() throws Exception {
    reloadsOnChange(ChangeDetection.WATCHING);
  }

  // Lays out a mounted Kubernetes ConfigMap, whose file is a link through ..data to a versioned
  // directory, and updates it the way the kubelet does: a new directory, a swap of ..data to it in
  // one operation, and the removal of the old directory.
  private void picksUpAConfigMapUpdate(ChangeDetection mode) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path mount = dir.getPath();
      Path v1 = Files.createDirectory(mount.resolve("..v1"));
      Files.write(v1.resolve("overrides.json"), docWith("flag", "first").getBytes());
      Path file = mount.resolve("overrides.json");
      try {
        Files.createSymbolicLink(mount.resolve("..data"), v1.getFileName());
        Files.createSymbolicLink(file, mount.resolve("..data").getFileName().resolve("overrides.json"));
      } catch (IOException | UnsupportedOperationException | SecurityException e) {
        assumeTrue("symbolic links are not available: " + e, false);
      }
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file).changeDetection(mode).pollInterval(Duration.ofSeconds(1)), sink);
      assertEquals("first", flagValue(sink.await(), "flag"));
      // Let the reload that the start of watching asks for finish, so that only the update can
      // supply the next snapshot.
      sink.assertNoSnapshot(500);

      Path v2 = Files.createDirectory(mount.resolve("..v2"));
      Files.write(v2.resolve("overrides.json"), docWith("flag", "second").getBytes());
      Path swap = Files.createSymbolicLink(mount.resolve("..data_tmp"), v2.getFileName());
      Files.move(swap, mount.resolve("..data"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      Files.delete(v1.resolve("overrides.json"));
      Files.delete(v1);
      assertEquals("second", flagValue(sink.await(), "flag"));
    }
  }

  @Test
  public void pollingModePicksUpAConfigMapUpdate() throws Exception {
    picksUpAConfigMapUpdate(ChangeDetection.POLLING);
  }

  @Test
  public void watchingModePicksUpAConfigMapUpdate() throws Exception {
    picksUpAConfigMapUpdate(ChangeDetection.WATCHING);
  }

  @Test
  public void watchingFallsBackToPollingWhenTheWatcherCannotBeCreated() throws Exception {
    fallsBackToPolling(new IOException("watch service unavailable"));
  }

  @Test
  public void watchingFallsBackToPollingWhenSettingUpTheWatcherThrows() throws Exception {
    fallsBackToPolling(new SecurityException("watch service unavailable"));
  }

  // Without change detection a later edit would never take effect. The source polls instead, at no
  // less than the minimum poll interval, which watching mode otherwise ignores. The initial load
  // runs either way.
  private void fallsBackToPolling(Exception failure) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      FileOverrideSourceImpl source = sourceImpl(file, ChangeDetection.WATCHING, Duration.ofMillis(10),
          failingWatcherFactory(failure));
      RecordingSink sink = new RecordingSink();
      source.start(sink);
      assertEquals("first", flagValue(sink.await(), "flag"));

      Files.write(file, docWith("flag", "second").getBytes());
      assertEquals("second", flagValue(sink.await(), "flag"));
      assertThat(logCapture.getMessageStrings(), hasItem(allOf(
          startsWith("ERROR:Unable to watch override files; polling them instead every PT1S"),
          containsString("watch service unavailable"))));
    }
  }

  private FileOverrideSourceImpl sourceImpl(Path file, ChangeDetection mode, Duration pollInterval,
      FileOverrideSourceImpl.WatcherFactory watcherFactory) {
    FileOverrideSourceImpl source = new FileOverrideSourceImpl(
        Collections.singletonList(file.toAbsolutePath()), FileData.DuplicateKeysHandling.FAIL,
        mode, pollInterval, FileDataReloader.DEFAULT_RETRY_DELAY,
        Thread.NORM_PRIORITY, context.getBaseLogger().subLogger("FileOverrideSource"), watcherFactory);
    sources.add(source);
    return source;
  }

  private static FileOverrideSourceImpl.WatcherFactory failingWatcherFactory(Exception failure) {
    return (paths, threadPriority, logger) -> {
      if (failure instanceof IOException) {
        throw (IOException) failure;
      }
      throw (RuntimeException) failure;
    };
  }

  /**
   * Records snapshots. While the source applies the first one, inside the initial load and after the
   * files were read, it writes the file again and then holds the initial load for a time. At the end
   * of the hold it notes what happened during it.
   */
  private final class WriteDuringInitialLoadSink implements OverrideSink {
    final RecordingSink recorded = new RecordingSink();
    private final Path file;
    private final String content;
    private final long holdMillis;
    private final AtomicBoolean first = new AtomicBoolean(true);
    volatile int snapshotsAtEndOfHold = -1;
    volatile boolean reloadBegunDuringHold;

    WriteDuringInitialLoadSink(Path file, String content, long holdMillis) {
      this.file = file;
      this.content = content;
      this.holdMillis = holdMillis;
    }

    @Override
    public void setOverrides(Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>> data) {
      recorded.setOverrides(data);
      if (!first.getAndSet(false)) {
        return;
      }
      try {
        Files.write(file, content.getBytes());
        Thread.sleep(holdMillis);
        snapshotsAtEndOfHold = recorded.snapshots.size();
        reloadBegunDuringHold = logCapture.getMessageStrings().contains(
            "INFO:Reloading flag data after detecting a change");
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  // Change detection starts before the initial load, so a change made right after the load read the
  // files is applied. With a hold, the reload that the change starts begins during the initial load,
  // and supplies nothing until the initial load is done.
  private void appliesAChangeMadeDuringTheInitialLoad(FileOverrideSourceImpl source, Path file, long holdMillis)
      throws Exception {
    WriteDuringInitialLoadSink sink = new WriteDuringInitialLoadSink(file, docWith("flag", "second"), holdMillis);
    source.start(sink);

    assertNotNull("the initial snapshot must be supplied before start returns", sink.recorded.snapshots.peek());
    if (holdMillis > 0) {
      assertTrue("a reload must begin during the initial load", sink.reloadBegunDuringHold);
      assertEquals(1, sink.snapshotsAtEndOfHold);
    }
    assertEquals("first", flagValue(sink.recorded.await(), "flag"));
    assertEquals("second", flagValue(sink.recorded.await(), "flag"));
  }

  @Test
  public void pollingAppliesAChangeMadeDuringTheInitialLoad() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      appliesAChangeMadeDuringTheInitialLoad(
          sourceImpl(file, ChangeDetection.POLLING, Duration.ofMillis(50), FileDataWatcher::create), file, 0);
    }
  }

  @Test
  public void pollingRunsAReloadThatStartsDuringTheInitialLoadAfterIt() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      appliesAChangeMadeDuringTheInitialLoad(
          sourceImpl(file, ChangeDetection.POLLING, Duration.ofMillis(50), FileDataWatcher::create), file, 500);
    }
  }

  @Test
  public void watchingAppliesAChangeMadeDuringTheInitialLoad() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      appliesAChangeMadeDuringTheInitialLoad(
          sourceImpl(file, ChangeDetection.WATCHING, Duration.ofSeconds(1), FileDataWatcher::create), file, 0);
    }
  }

  @Test
  public void watchingRunsAReloadThatStartsDuringTheInitialLoadAfterIt() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      appliesAChangeMadeDuringTheInitialLoad(
          sourceImpl(file, ChangeDetection.WATCHING, Duration.ofSeconds(1), FileDataWatcher::create), file, 500);
    }
  }

  @Test
  public void fallbackPollingAppliesAChangeMadeDuringTheInitialLoad() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      appliesAChangeMadeDuringTheInitialLoad(sourceImpl(file, ChangeDetection.WATCHING, Duration.ofMillis(50),
          failingWatcherFactory(new IOException("watch service unavailable"))), file, 0);
    }
  }

  /**
   * A failure that the reloader cannot report: describing it throws an Error. It escapes the initial
   * load.
   */
  private static final class UndescribableFailureSink implements OverrideSink {
    @Override
    public void setOverrides(Iterable<Map.Entry<DataKind, KeyedItems<ItemDescriptor>>> data) {
      throw new IllegalStateException("sink failed") {
        @Override
        public String toString() {
          throw new OutOfMemoryError("simulated");
        }
      };
    }
  }

  private void startThatThrowsStopsChangeDetection(ChangeDetection mode, String threadPrefix) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      Set<Thread> before = liveThreadsNamed(threadPrefix);
      FileOverrideSourceImpl source = sourceImpl(file, mode, Duration.ofMillis(50), FileDataWatcher::create);
      try {
        source.start(new UndescribableFailureSink());
        fail("expected an error");
      } catch (OutOfMemoryError e) {
        assertEquals("simulated", e.getMessage());
      }
      // The client does not close a source whose start throws an Error.
      awaitNewLiveThreadsNamed(threadPrefix, before, 0);
    }
  }

  @Test
  public void pollingStartThatThrowsStopsThePoller() throws Exception {
    startThatThrowsStopsChangeDetection(ChangeDetection.POLLING, "LaunchDarkly-FileDataReloader");
  }

  @Test
  public void watchingStartThatThrowsStopsTheWatcher() throws Exception {
    startThatThrowsStopsChangeDetection(ChangeDetection.WATCHING, "LaunchDarkly-FileDataWatcher");
  }

  @Test
  public void fileThatDoesNotExistYetTakesEffectWhenItAppears() throws Exception {
    for (ChangeDetection mode : ChangeDetection.values()) {
      try (TempDir dir = TempDir.create()) {
        Path file = dir.getPath().resolve("later.json");
        RecordingSink sink = new RecordingSink();
        start(FileOverrides.source().filePaths(file).changeDetection(mode), sink);
        assertTrue(sink.await().get(FEATURES.getName()).isEmpty());

        Files.write(file, docWith("flag", "appeared").getBytes());
        assertEquals(mode.toString(), "appeared", flagValue(sink.await(), "flag"));
      }
    }
  }

  @Test
  public void pollIntervalBelowMinimumIsRaisedWithWarning() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", "{}");
      RecordingSink sink = new RecordingSink();
      OverrideSource source = start(FileOverrides.source().filePaths(file).pollInterval(Duration.ofMillis(10)), sink);
      assertEquals(FileOverrides.MINIMUM_POLL_INTERVAL, ((FileOverrideSourceImpl) source).getPollInterval());
      assertThat(logCapture.getMessageStrings(), hasItem(
          "WARN:Poll interval PT0.01S is below the minimum; using PT1S"));
    }
  }

  @Test
  public void pollIntervalAtOrAboveMinimumIsKept() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", "{}");
      OverrideSource source = start(FileOverrides.source().filePaths(file).pollInterval(Duration.ofSeconds(3)),
          new RecordingSink());
      assertEquals(Duration.ofSeconds(3), ((FileOverrideSourceImpl) source).getPollInterval());
      OverrideSource defaulted = start(FileOverrides.source().filePaths(file), new RecordingSink());
      assertEquals(FileOverrides.DEFAULT_POLL_INTERVAL, ((FileOverrideSourceImpl) defaulted).getPollInterval());
    }
  }

  @Test
  public void failedLoadIsRetriedWithoutAFileChange() throws Exception {
    // Watching mode delivers no notification while the file is untouched, so only the source's own
    // retry can attempt the load again.
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "bad.json", "{\"flagValues\"");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file).changeDetection(ChangeDetection.WATCHING), sink);
      assertThat(logCapture.getMessageStrings(), hasItem(startsWith("ERROR:Unable to load flags:")));

      long deadline = System.currentTimeMillis() + WAIT_MILLIS;
      while (!logCapture.getMessageStrings().contains("DEBUG:Retrying flag data load after earlier failure")) {
        if (System.currentTimeMillis() > deadline) {
          fail("the failed load was not retried");
        }
        Thread.sleep(50);
      }
      sink.assertNoSnapshot(100);
    }
  }

  @Test
  public void watchingModeIgnoresPollIntervalMinimum() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", "{}");
      RecordingSink sink = new RecordingSink();
      start(FileOverrides.source().filePaths(file).changeDetection(ChangeDetection.WATCHING)
          .pollInterval(Duration.ofMillis(10)), sink);
      for (String message : logCapture.getMessageStrings()) {
        assertTrue(message, !message.startsWith("WARN:Poll interval"));
      }
    }
  }

  private static Set<Thread> liveThreadsNamed(String prefix) {
    Set<Thread> threads = new HashSet<>();
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.isAlive() && t.getName().startsWith(prefix)) {
        threads.add(t);
      }
    }
    return threads;
  }

  private static int newLiveThreadsNamed(String prefix, Set<Thread> before) {
    Set<Thread> threads = liveThreadsNamed(prefix);
    threads.removeAll(before);
    return threads.size();
  }

  // Counts only the threads that were not alive before, so that a thread of an earlier test that ends
  // in the meantime does not change the count.
  private static void awaitNewLiveThreadsNamed(String prefix, Set<Thread> before, int expected)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_MILLIS;
    while (newLiveThreadsNamed(prefix, before) != expected) {
      if (System.currentTimeMillis() > deadline) {
        fail("expected " + expected + " new live threads named " + prefix + " but found "
            + newLiveThreadsNamed(prefix, before));
      }
      Thread.sleep(20);
    }
  }

  private void closeReleasesThreads(ChangeDetection mode, String threadPrefix) throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      Set<Thread> before = liveThreadsNamed(threadPrefix);
      RecordingSink sink = new RecordingSink();
      OverrideSource source = start(FileOverrides.source().filePaths(file).changeDetection(mode)
          .pollInterval(Duration.ofSeconds(1)), sink);
      sink.await();
      awaitNewLiveThreadsNamed(threadPrefix, before, 1);

      source.close();
      source.close();

      awaitNewLiveThreadsNamed(threadPrefix, before, 0);
      Files.write(file, docWith("flag", "second").getBytes());
      sink.assertNoSnapshot(1500);
    }
  }

  @Test
  public void closeIsIdempotentAndStopsThePoller() throws Exception {
    closeReleasesThreads(ChangeDetection.POLLING, "LaunchDarkly-FileDataReloader");
  }

  @Test
  public void closeIsIdempotentAndStopsTheWatcher() throws Exception {
    closeReleasesThreads(ChangeDetection.WATCHING, "LaunchDarkly-FileDataWatcher");
  }

  private static boolean liveThreadHasPriority(String name, int priority) {
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.isAlive() && t.getName().equals(name) && t.getPriority() == priority) {
        return true;
      }
    }
    return false;
  }

  // The SDK's threads use the configured priority, which is the lowest by default. The test sets the
  // highest, which no other thread of these tests has.
  private void threadsUseTheConfiguredPriority(ChangeDetection mode, String... threadNames) throws Exception {
    ClientContext highPriority = TestComponents.clientContext("sdk-key", new LDConfig.Builder()
        .logging(Components.logging(logCapture).level(LDLogLevel.DEBUG)).threadPriority(Thread.MAX_PRIORITY).build());
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", docWith("flag", "first"));
      RecordingSink sink = new RecordingSink();
      OverrideSource source = FileOverrides.source().filePaths(file).changeDetection(mode).build(highPriority);
      sources.add(source);
      source.start(sink);
      sink.await();
      for (String name : threadNames) {
        long deadline = System.currentTimeMillis() + WAIT_MILLIS;
        while (!liveThreadHasPriority(name, Thread.MAX_PRIORITY)) {
          if (System.currentTimeMillis() > deadline) {
            fail("no live thread named " + name + " has the configured priority");
          }
          Thread.sleep(20);
        }
      }
    }
  }

  @Test
  public void pollingUsesTheConfiguredThreadPriority() throws Exception {
    threadsUseTheConfiguredPriority(ChangeDetection.POLLING, "LaunchDarkly-FileDataReloader");
  }

  @Test
  public void watchingUsesTheConfiguredThreadPriority() throws Exception {
    threadsUseTheConfiguredPriority(ChangeDetection.WATCHING, "LaunchDarkly-FileDataWatcher",
        "LaunchDarkly-FileDataReloader");
  }

  @Test
  public void countsTextFormatsCounts() {
    assertEquals("1 flag", FileOverrideSourceImpl.countsText(1, 0));
    assertEquals("2 flags, 1 segment", FileOverrideSourceImpl.countsText(2, 1));
    assertEquals("3 segments", FileOverrideSourceImpl.countsText(0, 3));
    assertEquals("", FileOverrideSourceImpl.countsText(0, 0));
  }

  @Test
  public void relativePathIsResolvedAgainstWorkingDirectory() throws Exception {
    Path relative = java.nio.file.Paths.get("no-such-dir-for-override-test", "overrides.json");
    RecordingSink sink = new RecordingSink();
    start(FileOverrides.source().filePaths(relative.toString()), sink);
    assertTrue(sink.await().get(FEATURES.getName()).isEmpty());
    assertThat(logCapture.getMessageStrings(), hasItem(containsString(relative.toAbsolutePath().normalize().toString())));
  }

  @Test
  public void loggerUsesSubLoggerName() throws Exception {
    try (TempDir dir = TempDir.create()) {
      Path file = write(dir, "overrides.json", "{}");
      start(FileOverrides.source().filePaths(file), new RecordingSink());
      boolean found = false;
      for (LogCapture.Message m : logCapture.getMessages()) {
        if (m.getLevel() == LDLogLevel.INFO && m.getLoggerName().endsWith("FileOverrideSource")) {
          found = true;
        }
      }
      assertTrue(found);
    }
  }
}
