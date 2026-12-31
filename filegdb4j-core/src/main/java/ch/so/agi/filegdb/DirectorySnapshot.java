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

  static DirectorySnapshot copy(Path source, Path work, Runnable cancellation) throws IOException {
    var snapshot = new DirectorySnapshot(cancellation);
    try (var paths = Files.walk(source)) {
      for (var file : paths.toList()) {
        snapshot.check(file);
        Path relative = source.relativize(file);
        Path dest = work.resolve(relative);
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
          Files.createDirectory(dest);
          snapshot.entries.put(relative, DIRECTORY);
        } else {
          try (var out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW)) {
            snapshot.entries.put(relative, snapshot.digest(file, out));
          }
        }
      }
    }
    if (!snapshot.matches(source))
      throw new IOException("FileGDB changed while copying: " + source);
    return snapshot;
  }

  boolean matches(Path root) throws IOException {
    return compare(root, null);
  }

  /** Compare the sealed workspace and identify reusable files. Deleted paths count as changes. */
  boolean compare(Path work, Set<Path> unchanged) throws IOException {
    boolean identical = true;
    try (var paths = Files.walk(work)) {
      var files = paths.toList();
      if (files.size() != entries.size()) identical = false;
      for (Path file : files) {
        check(file);
        if (!identical && unchanged == null) return false;
        var expected = entries.get(work.relativize(file));
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
          if (expected != DIRECTORY) identical = false;
        } else if (expected != null
            && expected != DIRECTORY
            && Arrays.equals(expected, digest(file, OutputStream.nullOutputStream()))) {
          if (unchanged != null) unchanged.add(file);
        } else identical = false;
      }
    }
    return identical;
  }

  // Only after closing all writers may an unchanged component reuse the durable
  // original inode. On filesystems without hard links keep and sync the copy.
  static boolean reuse(Path source, Path copy) throws IOException {
    Path link = copy.resolveSibling(".filegdb4j-" + UUID.randomUUID());
    try {
      Files.createLink(link, source);
    } catch (UnsupportedOperationException | IOException unavailable) {
      return false;
    }
    try {
      Files.move(link, copy, StandardCopyOption.REPLACE_EXISTING);
      return true;
    } finally {
      Files.deleteIfExists(link);
    }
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
