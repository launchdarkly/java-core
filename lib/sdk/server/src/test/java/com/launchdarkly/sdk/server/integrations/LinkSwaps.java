package com.launchdarkly.sdk.server.integrations;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Points a symbolic link at a new target the way the kubelet updates the {@code ..data} link of a
 * mounted ConfigMap. On Linux the kubelet renames a new link over the old one, so the link is never
 * absent. Windows does not replace a directory link by rename. There the kubelet removes the link
 * and creates it again, so the link is absent for a moment. The tests swap links through this class
 * so that each platform gets the sequence of its kubelet.
 */
@SuppressWarnings("javadoc")
final class LinkSwaps {
  private LinkSwaps() {}

  /**
   * Points the link at the new target.
   */
  static void swap(Path link, Path newTarget) throws IOException {
    Path temporary = link.resolveSibling(link.getFileName() + "_tmp");
    Files.createSymbolicLink(temporary, newTarget);
    try {
      Files.move(temporary, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AccessDeniedException e) {
      // Windows refuses to replace a directory link by rename. Do what the kubelet does there.
      Files.delete(link);
      Files.createSymbolicLink(link, newTarget);
      Files.delete(temporary);
    }
  }
}
