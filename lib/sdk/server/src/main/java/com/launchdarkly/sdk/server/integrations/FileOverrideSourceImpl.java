package com.launchdarkly.sdk.server.integrations;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.logging.LogValues;
import com.launchdarkly.sdk.server.integrations.FileDataSourceParsing.FileDataException;
import com.launchdarkly.sdk.server.integrations.FileOverrides.ChangeDetection;
import com.launchdarkly.sdk.server.integrations.OverrideFileLoader.FileSummary;
import com.launchdarkly.sdk.server.integrations.OverrideFileLoader.LoadResult;
import com.launchdarkly.sdk.server.subsystems.OverrideSink;
import com.launchdarkly.sdk.server.subsystems.OverrideSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The file-based override source. It reads one or more files in the file data source document
 * format, merges them in the configured order, and supplies the result to the override sink as
 * one snapshot. It reloads when the files change, by polling or by watching.
 * <p>
 * A configured file that does not exist contributes no overrides. A file that exists but cannot
 * be read or parsed fails that reload: the sink is not called, so the last good overrides stay in
 * effect, and the reload is retried. A file whose content is in effect and is found empty may be in
 * the middle of an in-place rewrite, so it is held back until it has stayed empty, without being
 * written, for the retry delay, and for at most five retry delays from the first load that held it
 * back.
 */
final class FileOverrideSourceImpl implements OverrideSource {
  /**
   * Creates the watcher for watching mode. Tests substitute one that fails.
   */
  interface WatcherFactory {
    FileDataWatcher create(List<Path> paths, int threadPriority, LDLogger logger) throws IOException;
  }

  private final List<Path> paths;
  private final ChangeDetection changeDetection;
  private final Duration pollInterval;
  private final Duration retryDelay;
  private final int threadPriority;
  private final LDLogger logger;
  private final OverrideFileLoader loader;
  private final WatcherFactory watcherFactory;

  // Runs the reloads and, in polling mode, the examinations of the files. The source owns it.
  private volatile ScheduledThreadPoolExecutor executor;
  private volatile FileDataReloader reloader;
  private volatile FileDataPoller poller;
  private volatile FileDataWatcher watcher;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  FileOverrideSourceImpl(
      List<Path> paths,
      FileData.DuplicateKeysHandling duplicateKeysHandling,
      ChangeDetection changeDetection,
      Duration pollInterval,
      int threadPriority,
      LDLogger logger
  ) {
    this(paths, duplicateKeysHandling, changeDetection, pollInterval, FileDataReloader.DEFAULT_RETRY_DELAY,
        threadPriority, logger, FileDataWatcher::create);
  }

  /**
   * Creates a source with a specific retry delay and watcher factory. Visible for tests.
   */
  FileOverrideSourceImpl(
      List<Path> paths,
      FileData.DuplicateKeysHandling duplicateKeysHandling,
      ChangeDetection changeDetection,
      Duration pollInterval,
      Duration retryDelay,
      int threadPriority,
      LDLogger logger,
      WatcherFactory watcherFactory
  ) {
    this.paths = new ArrayList<>(paths);
    this.changeDetection = changeDetection;
    this.pollInterval = pollInterval;
    this.retryDelay = retryDelay;
    this.threadPriority = threadPriority;
    this.logger = logger;
    this.loader = new OverrideFileLoader(paths, duplicateKeysHandling);
    this.watcherFactory = watcherFactory;
  }

  /**
   * Starts change detection, then performs the initial load synchronously, so overrides present in
   * the files are in effect when the client constructor returns. A file that does not exist yet
   * contributes no overrides. A file that cannot be read or parsed is not fatal: the client runs
   * with the last good overrides, the failure is logged, and the retry, plus the change signal,
   * recovers once the file is readable.
   * <p>
   * Change detection starts first, so a change made while the initial load reads the files is
   * detected and loaded again. The poller takes its starting state when it is created, and would
   * never report a change made between an earlier load and that moment. A reload that a change
   * signal starts can come before or after the initial load: loads run one at a time, and a load
   * that finds the content unchanged applies nothing.
   * <p>
   * If watching cannot be set up, the source polls the files instead, and the initial load still
   * runs. If start throws, the source stops its change detection and its thread first.
   */
  @Override
  public void start(OverrideSink sink) {
    ScheduledThreadPoolExecutor exec = FileDataReloader.newExecutor(threadPriority);
    executor = exec;
    FileDataReloader r = new FileDataReloader(
        loader,
        new FileDataReloader.Handler() {
          @Override
          public void apply(LoadResult result) {
            sink.setOverrides(result.getData());
            logOverridesInEffect(result);
          }

          @Override
          public void onError(FileDataException e) {
            // The reloader has logged the failure. The last good overrides stay in effect.
          }
        },
        exec,
        logger,
        FileDataReloader.DEFAULT_DEBOUNCE_DELAY,
        retryDelay,
        true
    );
    reloader = r;
    try {
      if (!closed.get()) {
        startChangeDetection(r, exec);
      }
      r.reloadNow();
    } catch (RuntimeException | Error e) {
      // The client does not close a source whose start throws an Error, so the threads that change
      // detection started would run on. A second close does nothing.
      close();
      throw e;
    }
  }

  // Starts the watcher, or the poller in polling mode and when watching cannot be set up.
  private void startChangeDetection(FileDataReloader r, ScheduledThreadPoolExecutor exec) {
    if (changeDetection == ChangeDetection.WATCHING) {
      FileDataWatcher w;
      try {
        w = watcherFactory.create(paths, threadPriority, logger);
      } catch (IOException | RuntimeException e) {
        // The watch service itself cannot be created, for example because the limit on inotify
        // instances is reached, or setting up the watches throws an unexpected exception. Without
        // change detection a later edit would never take effect, so the source polls the files
        // instead, no more often than polling mode allows.
        Duration interval = pollInterval.compareTo(FileOverrides.MINIMUM_POLL_INTERVAL) < 0
            ? FileOverrides.MINIMUM_POLL_INTERVAL : pollInterval;
        logger.error("Unable to watch override files; polling them instead every {}: {}", interval,
            LogValues.exceptionSummary(e));
        logger.debug(LogValues.exceptionTrace(e));
        poller = new FileDataPoller(paths, interval, r::trigger, logger, exec);
        return;
      }
      watcher = w;
      w.start(r::trigger);
      return;
    }
    poller = new FileDataPoller(paths, pollInterval, r::trigger, logger, exec);
  }

  /**
   * Returns the interval between file examinations in polling mode. Visible for tests.
   *
   * @return the effective poll interval
   */
  Duration getPollInterval() {
    return pollInterval;
  }

  // Reports the overrides now in effect and the file each came from. The reloader applies a
  // snapshot only when the content changed, so this logs each change once.
  private void logOverridesInEffect(LoadResult result) {
    List<String> details = new ArrayList<>(result.getFiles().size());
    for (FileSummary file : result.getFiles()) {
      if (!file.isPresent()) {
        details.add(file.getPath() + ": absent");
      } else if (file.getFlags() == 0 && file.getSegments() == 0) {
        details.add(file.getPath() + ": no entries");
      } else {
        details.add(file.getPath() + ": " + countsText(file.getFlags(), file.getSegments()));
      }
    }
    String fileDetails = String.join("; ", details);
    if (result.getFlagCount() == 0 && result.getSegmentCount() == 0) {
      logger.info("Flag overrides: none in effect ({})", fileDetails);
      return;
    }
    logger.info("Flag overrides in effect: {} ({})", countsText(result.getFlagCount(), result.getSegmentCount()),
        fileDetails);
  }

  // Formats flag and segment counts, for example "2 flags, 1 segment".
  static String countsText(int flags, int segments) {
    List<String> parts = new ArrayList<>(2);
    if (flags > 0) {
      parts.add(pluralize(flags, "flag"));
    }
    if (segments > 0) {
      parts.add(pluralize(segments, "segment"));
    }
    return String.join(", ", parts);
  }

  private static String pluralize(int count, String noun) {
    return count == 1 ? "1 " + noun : count + " " + noun + "s";
  }

  @Override
  public void close() {
    if (closed.getAndSet(true)) {
      return;
    }
    FileDataWatcher w = watcher;
    if (w != null) {
      w.close();
    }
    FileDataPoller p = poller;
    if (p != null) {
      p.close();
    }
    FileDataReloader r = reloader;
    if (r != null) {
      r.close();
    }
    // The reloader and the poller cancel only their own tasks. Shutting the executor down ends its
    // thread without waiting for a file read in progress.
    ScheduledThreadPoolExecutor exec = executor;
    if (exec != null) {
      exec.shutdownNow();
    }
  }
}
