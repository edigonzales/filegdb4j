package ch.so.agi.filegdb;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** Exclusive, recoverable directory transaction. Foreign applications must close the GDB first. */
public final class FileGdbEditSession implements AutoCloseable {
  private final Path target, work, backup, journal;
  private final Runnable cancellation;
  private FileChannel lockChannel;
  private FileLock lock;
  private FileGeodatabase database;
  private EditOverlay overlay;
  private boolean committed, closed;

  public static FileGdbEditSession open(Path target, boolean create, Runnable cancellation)
      throws IOException {
    return open(target, create, cancellation, 5000);
  }

  /** Wait at most timeoutMillis for the writer lock. Zero attempts the lock once. */
  public static FileGdbEditSession open(
      Path target, boolean create, Runnable cancellation, int timeoutMillis) throws IOException {
    return new FileGdbEditSession(target, create, cancellation, false, timeoutMillis);
  }

  /** Resolve an interrupted directory swap before opening a catalog, under the writer lock. */
  public static void recoverIfNeeded(Path requested, boolean readOnly) throws IOException {
    recoverIfNeeded(requested, readOnly, 5000);
  }

  /** Apply the same lock timeout to journal recovery and ordinary edits. */
  public static void recoverIfNeeded(Path requested, boolean readOnly, int timeoutMillis)
      throws IOException {
    Path target = requested.toAbsolutePath().normalize();
    if (Files.exists(target)) target = target.toRealPath();
    String prefix = "." + target.getFileName() + ".filegdb4j-";
    if (!Files.exists(target.resolveSibling(prefix + "journal"))
        && !Files.exists(target.resolveSibling(prefix + "backup.gdb"))) return;
    if (readOnly) throw new IOException("FileGDB recovery requires a writable connection: " + target);
    try (FileGdbEditSession ignored = new FileGdbEditSession(target, false, () -> {}, true, timeoutMillis)) {
      // Recovery runs in the constructor before checking the target or creating a workspace.
    }
  }

  private FileGdbEditSession(Path requested, boolean create, Runnable cancellation, boolean recoveryOnly, int timeoutMillis)
      throws IOException {
    if (timeoutMillis < 0) throw new IllegalArgumentException("Negative lock timeout");
    this.cancellation = Objects.requireNonNull(cancellation);
    Path normalized = requested.toAbsolutePath().normalize();
    if (Files.exists(normalized)) normalized = normalized.toRealPath();
    else normalized = normalized.getParent().toRealPath().resolve(normalized.getFileName());
    target = normalized;
    if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gdb"))
      throw new IOException("Target must end in .gdb: " + target);
    String prefix = "." + target.getFileName() + ".filegdb4j-";
    work = target.resolveSibling(prefix + "work.gdb");
    backup = target.resolveSibling(prefix + "backup.gdb");
    journal = target.resolveSibling(prefix + "journal");
    try {
      lockChannel =
          FileChannel.open(
              target.resolveSibling(prefix + "lock"),
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE);
      long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
      while (lock == null) {
        cancellation.run();
        try {
          lock = lockChannel.tryLock();
        } catch (OverlappingFileLockException ignored) {
        }
        if (lock != null) break;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0)
          throw new IOException("FileGDB is already being written: " + target);
        try {
          Thread.sleep(Math.min(25L, (remaining + 999_999L) / 1_000_000L));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Interrupted waiting for FileGDB lock", e);
        }
      }
      recover();
      if (recoveryOnly) return;
      if (Files.exists(target) == create)
        throw new IOException(
            create ? "Target already exists: " + target : "Target does not exist: " + target);
      if (create) {
        database = FileGeodatabase.create(work);
      } else {
        rejectForeignLocks();
        overlay = new EditOverlay(target, work, cancellation);
        database = FileGeodatabase.openWritable(overlay.root(), cancellation);
      }
    } catch (IOException | RuntimeException e) {
      try {
        close();
      } catch (Exception cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  /**
   * Session-local NIO view for reopening catalogs and writers between batches.
   * Keep this Path on its own filesystem, close handles before commit and do not retain
   * it beyond the session. Use database().path() for a complete native directory.
   */
  public Path view() {
    if (closed || database == null) throw new IllegalStateException("Session closed");
    return overlay == null ? work : overlay.root();
  }

  /** Returns the private working database. Close all readers and writers before commit. */
  public FileGeodatabase database() {
    if (closed || database == null) throw new IllegalStateException("Session closed");
    return database;
  }

  /**
   * Closes writers and publishes one complete directory. Discard the session on failure.
   * Closing a session without committing rolls back its private changes.
   */
  public void commit() throws IOException {
    if (closed || committed || database == null) throw new IllegalStateException("Session already completed");
    cancellation.run();
    var closing = database;
    database = null;
    closing.close();
    rejectForeignLocks();
    if (overlay != null && !overlay.seal()) {
      remove(work);
      committed = true;
      return;
    }
    // Sync only private files. No links are created while the view is writable.
    try (Stream<Path> files = Files.walk(work)) {
      for (Path p : files.toList()) {
        cancellation.run();
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
          throw new IOException("Unsupported FileGDB component: " + p);
        force(p);
      }
    }
    if (overlay != null) overlay.complete();
    rejectForeignLocks();
    cancellation.run();
    state(overlay == null ? "PREPARED_NEW" : "PREPARED_EXISTING");
    try {
      if (overlay != null) Files.move(target, backup, StandardCopyOption.ATOMIC_MOVE);
      Files.move(work, target, StandardCopyOption.ATOMIC_MOVE);
      state("COMMITTED");
      committed = true;
    } catch (IOException | RuntimeException e) {
      try {
        recover();
      } catch (Exception recovery) {
        e.addSuppressed(recovery);
      }
      throw e;
    }
    // A cleanup failure does not roll back a durable commit; the next session retries cleanup.
    try {
      remove(backup);
      Files.deleteIfExists(journal);
    } catch (IOException ignored) {
    }
  }

  static void force(Path p) throws IOException {
    try (FileChannel c = FileChannel.open(p, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      c.force(true);
    }
  }

  private void state(String text) throws IOException {
    Path next = journal.resolveSibling(journal.getFileName() + ".next");
    try (FileChannel c =
        FileChannel.open(
            next,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
      while (bytes.hasRemaining()) c.write(bytes);
      c.force(true);
    }
    Files.move(next, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  private void recover() throws IOException {
    if (Files.exists(journal)) {
      String state = new String(Files.readAllBytes(journal), StandardCharsets.US_ASCII);
      if ("COMMITTED".equals(state)) {
        if (!Files.isDirectory(target))
          throw new IOException(
              "Committed FileGDB missing; preserve backup for recovery: " + backup);
        remove(backup);
      } else if ("PREPARED_EXISTING".equals(state)) {
        if (Files.exists(backup)) {
          remove(target);
          Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE);
        } else if (!Files.isDirectory(target))
          throw new IOException("Cannot recover FileGDB: original and backup missing");
      } else if ("PREPARED_NEW".equals(state)) {
        remove(target);
      } else {
        throw new IOException("Unknown FileGDB recovery state: " + journal);
      }
      Files.delete(journal);
    } else if (Files.exists(backup))
      throw new IOException("Unjournaled FileGDB backup requires inspection: " + backup);
    remove(work);
    Files.deleteIfExists(journal.resolveSibling(journal.getFileName() + ".next"));
  }

  private void rejectForeignLocks() throws IOException {
    if (!Files.isDirectory(target)) return;
    try (Stream<Path> paths = Files.walk(target)) {
      for (Path p : paths.toList()) {
        cancellation.run();
        if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".lock"))
          throw new IOException("Close other FileGDB users before editing; lock exists: " + p);
      }
    }
  }

  private static void remove(Path root) throws IOException {
    if (!Files.exists(root)) return;
    try (Stream<Path> paths = Files.walk(root)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
        Files.delete(p);
    }
  }

  @Override
  public void close() throws IOException {
    if (closed) return;
    closed = true;
    IOException error = null;
    try {
      if (database != null) database.discard();
    } catch (IOException | RuntimeException e) {
      error = new IOException("Cannot close edit workspace", e);
    }
    try {
      if (overlay != null) overlay.close();
      // Never touch another owner's staging if acquiring our lock failed.
      if (lock != null && !Files.exists(journal)) remove(work);
    } catch (IOException e) {
      if (error == null) error = e;
      else error.addSuppressed(e);
    } finally {
      try {
        if (lock != null) lock.release();
      } finally {
        if (lockChannel != null) lockChannel.close();
      }
    }
    if (error != null) throw error;
  }
}
