package ch.so.agi.filegdb;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;

/** Immutable opening inventory plus digests captured before a component is first modified. */
final class DirectorySnapshot {
  private record Component(boolean directory, long size, FileTime modified, Object fileKey) {
    static Component read(Path path) throws IOException {
      var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink())
        throw new IOException("Symbolic links inside FileGDB are unsupported: " + path);
      if (!attrs.isDirectory() && !attrs.isRegularFile())
        throw new IOException("Unsupported FileGDB component: " + path);
      return new Component(
          attrs.isDirectory(), attrs.size(), attrs.lastModifiedTime(), attrs.fileKey());
    }
  }

  private final Path source;
  private final Map<Path, Component> entries = new HashMap<>();
  private final Map<Path, byte[]> hashes = new HashMap<>();
  private final Runnable cancellation;
  private final byte[] buffer = new byte[128 * 1024];

  /** An empty inventory represents a target that must stay absent until publication. */
  DirectorySnapshot(Path source, Runnable cancellation) {
    this.source = source;
    this.cancellation = cancellation;
  }

  static DirectorySnapshot capture(
      Path source, Path work, Runnable cancellation, IntegrityMode mode) throws IOException {
    var snapshot = new DirectorySnapshot(source, cancellation);
    try (var paths = Files.walk(source)) {
      for (var file : paths.toList()) {
        cancellation.run();
        Path relative = source.relativize(file);
        Component component = Component.read(file);
        snapshot.entries.put(relative, component);
        if (component.directory()) Files.createDirectory(work.resolve(relative));
        else if (mode == IntegrityMode.STRICT) snapshot.remember(relative);
      }
    }
    return snapshot;
  }

  Set<Path> files() {
    var files = new HashSet<Path>();
    entries.forEach(
        (path, info) -> {
          if (!info.directory()) files.add(path);
        });
    return files;
  }

  private void check(Path relative) throws IOException {
    cancellation.run();
    Path path = source.resolve(relative);
    if (!Component.read(path).equals(entries.get(relative))) throw changed(path);
  }

  private static IOException changed(Path file) {
    return new IOException("Original FileGDB changed during editing: " + file);
  }

  /** Capture the baseline for deletion, truncation or replacement without making a private copy. */
  void remember(Path relative) throws IOException {
    if (!hashes.containsKey(relative)) readOriginal(relative, OutputStream.nullOutputStream());
    else check(relative);
  }

  /** Hash as we copy. A cancelled copy must never become visible as a private component. */
  void copyVerified(Path relative, Path dest) throws IOException {
    var out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW);
    try (out) {
      readOriginal(relative, out);
    } catch (IOException | RuntimeException e) {
      try {
        Files.delete(dest);
      } catch (IOException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  private void readOriginal(Path relative, OutputStream out) throws IOException {
    check(relative);
    Path file = source.resolve(relative);
    byte[] actual = digest(file, out);
    check(relative);
    byte[] expected = hashes.putIfAbsent(relative, actual);
    if (expected != null && !Arrays.equals(expected, actual)) throw changed(file);
  }

  /** Validate names and metadata everywhere. Recheck only the digests recorded for this mode. */
  void verifyOriginal() throws IOException {
    // An existing inventory always includes the directory itself.
    if (entries.isEmpty()) {
      if (!Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) throw changed(source);
      return;
    }
    try (var paths = Files.walk(source)) {
      var files = paths.toList();
      if (files.size() != entries.size()) throw changed(source);
      for (Path file : files) {
        var relative = source.relativize(file);
        if (hashes.containsKey(relative)) readOriginal(relative, OutputStream.nullOutputStream());
        else check(relative);
      }
    }
  }

  /** Compare private files by content, ignoring workspace timestamps and inode changes. */
  boolean matchesWork(Path work, Set<Path> inherited) throws IOException {
    try (var paths = Files.walk(work)) {
      var files = paths.toList();
      boolean identical = files.size() + inherited.size() == entries.size();
      for (Path file : files) {
        cancellation.run();
        var component = Component.read(file);
        Path relative = work.relativize(file);
        if (inherited.contains(relative))
          throw new IOException("Unexpected file in private workspace: " + file);
        if (!identical) continue;
        var expected = entries.get(relative);
        if (expected == null || component.directory() != expected.directory()) identical = false;
        else if (!component.directory()) {
          identical =
              component.size() == expected.size()
                  && Arrays.equals(
                      hashes.get(relative), digest(file, OutputStream.nullOutputStream()));
        }
      }
      return identical;
    }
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
