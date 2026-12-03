package com.launchdarkly.sdk.server.integrations;

import java.time.Duration;

/**
 * Integration between the LaunchDarkly SDK and file-based flag overrides.
 * <p>
 * Flag overrides are currently experimental and subject to change.
 * <p>
 * Overrides are flag and segment definitions that take precedence over data received from
 * LaunchDarkly at evaluation time, on a per-key basis. They exist for resilience during an
 * incident. An operator can force one or more flags to a known state on a running application,
 * whether or not the application can reach LaunchDarkly. The override stays in effect until the
 * operator removes it. Flags not present in the override data are completely unaffected.
 * <p>
 * This class provides one override source: {@link #source()}, which reads overrides from local
 * files and reloads them as the files change. Configure it with the data system builder:
 * <pre><code>
 *     LDConfig config = new LDConfig.Builder()
 *         .dataSystem(Components.dataSystem().defaultMode()
 *             .overrides(FileOverrides.source().filePaths("/etc/launchdarkly/overrides.json")))
 *         .build();
 * </code></pre>
 * <p>
 * An evaluation that an override affects is marked. The marking is direct or transitive: it
 * applies when the evaluated flag, a prerequisite at any depth, or a segment read during the
 * evaluation came from the override layer. {@link com.launchdarkly.sdk.EvaluationReason#isOverrideAffected()}
 * reports the marking. Marked evaluations appear in analytics summary events only, under separate
 * counters, so LaunchDarkly can distinguish them. They produce no individual evaluation events.
 *
 * @see FileOverrideSourceBuilder
 * @see DataSystemBuilder#overrides(com.launchdarkly.sdk.server.subsystems.ComponentConfigurer)
 * @since 7.20.0
 */
public abstract class FileOverrides {
  /**
   * Selects how the file-based override source learns that a file changed. The two modes are
   * alternatives. Flag overrides are currently experimental and subject to change.
   *
   * @see FileOverrideSourceBuilder#changeDetection(ChangeDetection)
   */
  public enum ChangeDetection {
    /**
     * The source examines the files on a fixed interval and reloads when the modification time or
     * the size of a file changes. Polling works on every file system, including network mounts and
     * directories whose contents are swapped through symbolic links, as Kubernetes does for mounted
     * ConfigMaps. It is the default.
     * Flag overrides are currently experimental and subject to change.
     */
    POLLING,

    /**
     * The source reloads in response to file system change notifications. It reacts faster than
     * polling. It depends on notifications, which some file systems do not deliver reliably.
     * Watching follows changes to the configured files and to the files that configured symbolic
     * links lead to, including the update of a mounted Kubernetes ConfigMap. It does not follow
     * these deployments; use {@link #POLLING} for them:
     * <ul>
     * <li>replacing a configured directory, for example by renaming another directory to its
     * name;</li>
     * <li>a configured symbolic link whose target does not exist, such as a file on a volume that is
     * not mounted yet;</li>
     * <li>pointing a configured directory, or a link further along the path, at another location,
     * such as a {@code current} link to a release directory.</li>
     * </ul>
     * Flag overrides are currently experimental and subject to change.
     */
    WATCHING
  }

  /**
   * The interval at which the file source examines the files for changes in
   * {@link ChangeDetection#POLLING} mode when no interval was specified. Because the source reads
   * local files rather than contacting a service, a short interval keeps an override responsive
   * during an incident at negligible cost.
   * Flag overrides are currently experimental and subject to change.
   */
  public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(1);

  /**
   * The shortest allowed polling interval. A configured interval below this is raised to it. The
   * minimum exists only to prevent a pathological tight loop over the file system.
   * Flag overrides are currently experimental and subject to change.
   */
  public static final Duration MINIMUM_POLL_INTERVAL = Duration.ofSeconds(1);

  private FileOverrides() {}

  /**
   * Creates a {@link FileOverrideSourceBuilder} for a file-based override source. The source reads
   * flag and segment overrides from one or more local files and reloads them as the files change.
   * <p>
   * The files use the same document format as the file data source (see {@link FileData}): each
   * file is a JSON or YAML document with optional {@code "flags"}, {@code "flagValues"}, and
   * {@code "segments"} members. A file whose name ends in {@code .yaml} or {@code .yml}, in any case,
   * is YAML, and any other file is JSON; the YAML parser does not accept every JSON document, so give
   * a JSON file a name that does not end in {@code .yaml} or {@code .yml}. A file is read as UTF-8,
   * or as UTF-16 when it starts with a UTF-16 byte order mark. A {@code "flagValues"} entry is
   * expanded into a full flag definition that is on and serves the given value as its single
   * variation by fallthrough for every context. Such a flag is not available to client-side SDKs, so
   * {@link com.launchdarkly.sdk.server.LDClient#allFlagsState} with
   * {@link com.launchdarkly.sdk.server.FlagsStateOption#CLIENT_SIDE_ONLY} leaves it out, even when
   * the flag it overrides is available to them. To override such a flag, define it in
   * {@code "flags"} with {@code "clientSide": true}. A flag or segment is listed under its key: a
   * {@code "key"} property inside the definition is optional, and the key it is listed under is the
   * one that is used.
   * When multiple files are configured, their entries are combined in the configured order, and
   * the duplicate keys handling decides which file wins for a key that appears more than once.
   * <p>
   * A reload replaces the entire override set, so removing an entry from the files removes the
   * override. A configured file that does not exist contributes no overrides, so deleting every file
   * removes them all. A file that exists but cannot be read or parsed makes the reload fail: the
   * overrides in effect stay, the source logs the failure, and it recovers on its own once the file
   * can be read again. A file that contains an entry marked as deleted fails to load in the same way;
   * to remove an override, remove its entry or delete the file.
   * <p>
   * Files can be rewritten in place: if the source finds a file empty while it is being rewritten, it
   * keeps the overrides in effect until the new content is written. To remove a file's overrides,
   * delete the file or write a document with no entries, such as <code>{}</code>. An empty JSON file
   * is not a valid document. For a YAML file, replacing its contents in one operation, such as by
   * renaming a fully written temporary file over it, avoids briefly applying a partly written file.
   * <p>
   * Whenever the set of overrides in effect changes, including at startup, the source logs the
   * overrides in effect and what each configured file supplied, at Info level.
   * <p>
   * By default the source polls the files for changes once per second. See
   * {@link FileOverrideSourceBuilder#changeDetection(ChangeDetection)} and
   * {@link FileOverrideSourceBuilder#pollInterval(Duration)}.
   * <p>
   * Flag overrides are currently experimental and subject to change.
   *
   * @return a builder for the file-based override source
   */
  public static FileOverrideSourceBuilder source() {
    return new FileOverrideSourceBuilder();
  }
}
