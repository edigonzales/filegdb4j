package ch.so.agi.filegdb;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Exclusive writer ownership shared by edit sessions and native low-level writers. The latter fail
 * immediately on contention and cannot perform journal recovery.
 */
public final class WriterLock implements Closeable {
  // On some systems closing a second channel releases the process's first lock.
  private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();
  private final Path directory;
  private final FileChannel channel;
  private volatile boolean closed;

  private WriterLock(Path directory, FileChannel channel) {
    this.directory = directory;
    this.channel = channel;
  }

  static Path canonical(Path path) throws IOException {
    Path absolute = path.toAbsolutePath().normalize();
    if (Files.exists(absolute)) return absolute.toRealPath();
    return absolute.getParent().toRealPath().resolve(absolute.getFileName());
  }

  static WriterLock acquire(Path target, Runnable cancellation, int timeoutMillis)
      throws IOException {
    Path file = target.resolveSibling("." + target.getFileName() + ".filegdb4j-lock");
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (true) {
      cancellation.run();
      if (HELD.add(target)) {
        FileChannel channel = null;
        boolean acquired = false;
        try {
          channel =
              FileChannel.open(
                  file,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.WRITE,
                  LinkOption.NOFOLLOW_LINKS);
          acquired = channel.tryLock() != null;
          if (acquired) return new WriterLock(target, channel);
        } catch (OverlappingFileLockException busy) {
          // Another class loader may already own this lock.
        } finally {
          if (!acquired) {
            try {
              if (channel != null) channel.close();
            } finally {
              HELD.remove(target);
            }
          }
        }
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) throw new IOException("FileGDB is already being written: " + target);
      try {
        Thread.sleep(Math.min(25L, (remaining + 999999L) / 1000000L));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted waiting for FileGDB lock", e);
      }
    }
  }

  /** Native creation may need parent directories. An edit view is rooted in an existing parent. */
  public static WriterLock forCreation(Path directory) throws IOException {
    if (!(directory instanceof EditPath))
      Files.createDirectories(directory.toAbsolutePath().getParent());
    return direct(directory, () -> {});
  }

  /** Acquire before opening an in-place writer. A session path already has a locked owner. */
  public static WriterLock direct(Path directory, Runnable cancellation) throws IOException {
    if (directory instanceof EditPath)
      return new WriterLock(directory.toAbsolutePath().normalize(), null);
    Path target = canonical(directory);
    WriterLock lock = acquire(target, cancellation, 0);
    try {
      String prefix = "." + target.getFileName() + ".filegdb4j-";
      if (!Files.notExists(target.resolveSibling(prefix + "journal"))
          || !Files.notExists(target.resolveSibling(prefix + "backup.gdb")))
        throw new IOException("FileGDB recovery required before direct writing: " + target);
      return lock;
    } catch (IOException | RuntimeException e) {
      lock.close();
      throw e;
    }
  }

  /** Standalone table files outside a geodatabase do not participate in directory transactions. */
  public static WriterLock component(Path table, Runnable cancellation) throws IOException {
    Path parent = table.toAbsolutePath().normalize().getParent();
    if (!(parent instanceof EditPath)) parent = parent.toRealPath();
    if (parent.getFileName() != null
        && parent.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gdb"))
      return direct(parent, cancellation);
    return new WriterLock(parent, null);
  }

  /** Check ownership before delegating index maintenance to a nested writer. */
  public void requireComponent(Path table) throws IOException {
    Path parent = table.toAbsolutePath().normalize().getParent();
    if (!(parent instanceof EditPath)) parent = parent.toRealPath();
    if (closed || !directory.equals(parent) || Files.isSymbolicLink(table))
      throw new IOException("Invalid FileGDB writer ownership: " + table);
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) return;
    closed = true;
    if (channel != null) {
      try {
        channel.close();
      } finally {
        HELD.remove(directory);
      }
    }
  }
}
