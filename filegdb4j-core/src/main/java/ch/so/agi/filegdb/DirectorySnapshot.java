package ch.so.agi.filegdb;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/**
 * Content snapshot independent of filesystem timestamps. No mutable file is shared with the source.
 */
final class DirectorySnapshot {
  private final Map<Path, byte[]> entries = new HashMap<>();
  private static final byte[] DIRECTORY = new byte[0];
  private final Runnable cancellation;
  private final byte[] buffer = new byte[128 * 1024];

  private DirectorySnapshot(Runnable cancellation) {
    this.cancellation = cancellation;
  }

  /** Only directories are mirrored initially. Files remain read-only in the original. */
  static DirectorySnapshot capture(Path source, Path work, Runnable cancellation)
      throws IOException {
    var snapshot = new DirectorySnapshot(cancellation);
    try (var paths = Files.walk(source)) {
      for (var file : paths.toList()) {
        snapshot.check(file);
        Path relative = source.relativize(file);
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
          Files.createDirectory(work.resolve(relative));
          snapshot.entries.put(relative, DIRECTORY);
        } else {
          snapshot.entries.put(relative, snapshot.digest(file, OutputStream.nullOutputStream()));
        }
      }
    }
    return snapshot;
  }

  Set<Path> files() {
    var files = new HashSet<Path>();
    entries.forEach(
        (path, hash) -> {
          if (hash != DIRECTORY) files.add(path);
        });
    return files;
  }

  /** Never leave a partial copy where a retry could mistake it for a private file. */
  void copyVerified(Path relative, Path source, Path dest) throws IOException {
    var out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW);
    try (out) {
      if (!Arrays.equals(entries.get(relative), digest(source, out)))
        throw new IOException("Original FileGDB changed during editing: " + source);
    } catch (IOException | RuntimeException e) {
      try {
        Files.delete(dest);
      } catch (IOException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  /**
   * Compare just the private files and directory tree. The inherited files are verified separately.
   */
  boolean matches(Path root, Set<Path> inherited) throws IOException {
    boolean identical = true;
    try (var paths = Files.walk(root)) {
      var files = paths.toList();
      if (files.size() + inherited.size() != entries.size()) identical = false;
      for (Path file : files) {
        check(file);
        Path relative = root.relativize(file);
        if (inherited.contains(relative))
          throw new IOException("Unexpected file in private workspace: " + file);
        if (!identical) continue;
        var expected = entries.get(relative);
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
          identical = expected == DIRECTORY;
        } else {
          identical =
              expected != null
                  && expected != DIRECTORY
                  && Arrays.equals(expected, digest(file, OutputStream.nullOutputStream()));
        }
      }
    }
    return identical;
  }

  private void check(Path file) throws IOException {
    cancellation.run();
    if (Files.isSymbolicLink(file))
      throw new IOException("Symbolic links inside FileGDB are unsupported: " + file);
    if (!Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
        && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Unsupported FileGDB component: " + file);
  }

  private byte[] digest(Path file, OutputStream copy) throws IOException {
    try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      MessageDigest hash = MessageDigest.getInstance("SHA-256");
      int n;
      while ((n = in.read(buffer)) != -1) {
        cancellation.run();
        hash.update(buffer, 0, n);
        copy.write(buffer, 0, n);
      }
      return hash.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }
}
