package ch.so.agi.filegdb;

import static org.junit.jupiter.api.Assertions.*;

import ch.so.agi.filegdb.geometry.GeometryKind;
import ch.so.agi.filegdb.index.*;
import ch.so.agi.filegdb.table.*;
import ch.so.agi.filegdb.write.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class IntegrityModeTest {
  @TempDir Path tmp;
  private Path target, payload;
  private final FileTime timestamp = FileTime.fromMillis(1700000000000L);

  @BeforeEach
  void setup() throws IOException {
    target = tmp.resolve("sample.gdb");
    try (var db = FileGeodatabase.create(target);
        var table =
            db.createTable(
                TableDefinition.builder("names").field(FileGdbField.integer("n")).build())) {
      table.write(new Object[] {1L});
    }
    payload = Files.writeString(target.resolve("payload"), "old");
    Files.setLastModifiedTime(payload, timestamp);
  }

  @ParameterizedTest
  @EnumSource(IntegrityMode.class)
  void creationUsesOnlyTheTargetLockAndNeverReplacesAnUnexpectedTarget(IntegrityMode mode)
      throws Exception {
    Path fresh = tmp.resolve("fresh.gdb");
    Path duplicate = tmp.resolve("..fresh.gdb.filegdb4j-work.gdb.filegdb4j-lock");
    try (var edit = FileGdbEditSession.open(fresh, true, () -> {}, 0, mode)) {
      assertThrows(IOException.class, () -> FileGeodatabase.create(fresh));
      Files.createDirectory(fresh);
      Files.writeString(fresh.resolve("external"), "keep");
      assertThrows(IOException.class, edit::commit);
    }
    assertEquals("keep", Files.readString(fresh.resolve("external")));
    Files.delete(fresh.resolve("external"));
    Files.delete(fresh);
    Path view;
    try (var edit = FileGdbEditSession.open(fresh, true, () -> {}, 0, mode)) {
      view = edit.view();
      edit.database().close();
      try (var writer = FileGeodatabase.openWritable(view)) {
        assertTrue(writer.isWritable());
      }
      edit.commit();
    }
    assertFalse(Files.exists(duplicate));
    assertTrue(Files.isRegularFile(fresh.resolve("gdb")));
    assertThrows(
        ClosedFileSystemException.class, () -> Files.writeString(view.resolve("late"), "x"));
  }

  private void hiddenChange() throws IOException {
    Files.writeString(payload, "bad");
    Files.setLastModifiedTime(payload, timestamp);
  }

  @ParameterizedTest
  @EnumSource(IntegrityMode.class)
  void detectsChangesToNamesSizeAndTimeEvenWithoutLocalWrites(IntegrityMode mode) throws Exception {
    for (String action : List.of("size", "time", "rename", "remove", "add", "foreign lock")) {
      Files.writeString(payload, "old");
      Files.setLastModifiedTime(payload, timestamp);
      Path extra = target.resolve(action.equals("foreign lock") ? "x.lock" : "extra");
      try (var edit = FileGeodatabase.edit(target, mode)) {
        switch (action) {
          case "size" -> {
            Files.writeString(payload, "longer");
            Files.setLastModifiedTime(payload, timestamp);
          }
          case "time" ->
              Files.setLastModifiedTime(payload, FileTime.fromMillis(timestamp.toMillis() + 10000));
          case "rename" -> Files.move(payload, extra);
          case "remove" -> Files.delete(payload);
          default -> Files.createFile(extra);
        }
        assertThrows(IOException.class, edit::commit, action);
      }
      Files.deleteIfExists(extra);
    }
  }

  @Test
  void checksFileKeyWhenAvailable() throws Exception {
    var key = Files.readAttributes(payload, BasicFileAttributes.class).fileKey();
    Assumptions.assumeTrue(key != null);
    var replacement = Files.writeString(tmp.resolve("replacement"), "bad");
    Files.setLastModifiedTime(replacement, timestamp);
    var directoryTime = Files.getLastModifiedTime(target);
    try (var edit = FileGeodatabase.edit(target)) {
      Files.move(replacement, payload, StandardCopyOption.REPLACE_EXISTING);
      Files.setLastModifiedTime(target, directoryTime);
      assertNotEquals(key, Files.readAttributes(payload, BasicFileAttributes.class).fileKey());
      assertThrows(IOException.class, edit::commit);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"copy", "truncate", "delete", "move", "replace", "native", "noop"})
  void managedHashesEveryTouchedOriginal(String action) throws Exception {
    try (var edit = FileGeodatabase.edit(target)) {
      var file = edit.view().resolve("payload");
      switch (action) {
        case "copy" -> Files.writeString(file, "append", StandardOpenOption.APPEND);
        case "truncate" -> Files.writeString(file, "new");
        case "delete" -> Files.delete(file);
        case "move" ->
            Files.move(
                Files.writeString(edit.view().resolve("tmp"), "replacement"),
                file,
                StandardCopyOption.REPLACE_EXISTING);
        case "replace" ->
            Files.copy(
                edit.view().resolve("timestamps"), file, StandardCopyOption.REPLACE_EXISTING);
        case "native" -> edit.database().path();
        case "noop" -> Files.writeString(file, "old");
      }
      hiddenChange();
      assertThrows(IOException.class, edit::commit);
    }
    assertEquals("bad", Files.readString(payload));
    assertFalse(Files.exists(tmp.resolve(".sample.gdb.filegdb4j-work.gdb")));
  }

  @Test
  void managedDoesNotScanUntouchedContentsAndStrictDoes() throws Exception {
    // A large sidecar would trigger cancellation hundreds of times if hashed.
    try (var channel = java.nio.channels.FileChannel.open(payload, StandardOpenOption.WRITE)) {
      channel.position(64L * 1024 * 1024);
      channel.write(java.nio.ByteBuffer.wrap(new byte[] {1}));
    }
    var checks = new java.util.concurrent.atomic.AtomicInteger();
    Runnable budget =
        () -> {
          if (checks.incrementAndGet() > 300)
            throw new java.util.concurrent.CancellationException();
        };
    try (var edit = FileGdbEditSession.open(target, false, budget)) {
      edit.commit();
    }
    checks.set(0);
    assertThrows(
        java.util.concurrent.CancellationException.class,
        () -> {
          try (var ignored =
              FileGdbEditSession.open(target, false, budget, 0, IntegrityMode.STRICT)) {
            fail("missing scan");
          }
        });
    try (var retry = FileGeodatabase.edit(target)) {
      retry.commit();
    }
  }

  @ParameterizedTest
  @EnumSource(IntegrityMode.class)
  void identicalPrivateContentsSkipSwap(IntegrityMode mode) throws Exception {
    Path old = target.resolve("payload");
    Files.setLastModifiedTime(target, timestamp);
    try (var edit = FileGeodatabase.edit(target, mode)) {
      Files.writeString(edit.view().resolve("payload"), "old");
      edit.commit();
    }
    assertEquals(timestamp, Files.getLastModifiedTime(target));
    assertEquals(timestamp, Files.getLastModifiedTime(old));
  }

  @ParameterizedTest
  @EnumSource(IntegrityMode.class)
  void noWriterCanBypassAnEdit(IntegrityMode mode) throws Exception {
    try (var edit = FileGeodatabase.edit(target, mode);
        var db = FileGeodatabase.open(target);
        var table = db.table("names")) {
      assertThrows(IOException.class, () -> FileGeodatabase.openWritable(target));
      assertThrows(IOException.class, () -> GdbCreator.openExisting(target, () -> {}));
      assertThrows(
          IOException.class,
          () -> TableFileWriter.create(table.path(), GeometryKind.NONE, false, false));
      assertThrows(IOException.class, () -> TableFileWriter.append(table.path(), false, Map.of()));
      assertThrows(IOException.class, () -> SpatialIndex.build(table.path()));
      var index = new AttributeIndex("ix", "n", FileGdbFieldType.INT32);
      assertThrows(IOException.class, () -> index.create(table, () -> {}));
      assertThrows(IOException.class, () -> index.rebuild(table, () -> {}));
      // A same-process contender closing a channel must not relinquish the OS lock.
      var child =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-cp",
                  System.getProperty("java.class.path"),
                  getClass().getName(),
                  target.toString())
              .inheritIO()
              .start();
      try {
        assertTrue(child.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, child.exitValue());
      } finally {
        if (child.isAlive()) child.destroyForcibly();
      }
    }
    try (var raw = FileGeodatabase.openWritable(target)) {
      assertThrows(
          IOException.class, () -> FileGdbEditSession.open(target, false, () -> {}, 0, mode));
      try (var rows = raw.appendRows("names")) {
        rows.write(new Object[] {2L});
      }
    }
    try (var retry = FileGeodatabase.edit(target, mode);
        var rows = retry.database().table("names")) {
      assertEquals(2, rows.rowCount());
    }
  }

  public static void main(String[] args) throws Exception {
    try (var db = FileGeodatabase.openWritable(Path.of(args[0]))) {
      throw new AssertionError("Lost lock");
    } catch (IOException e) {
      if (!e.getMessage().contains("already being written")) throw e;
    }
  }

  @Test
  void nativeWritersCannotBypassRecovery() throws Exception {
    Files.writeString(tmp.resolve(".sample.gdb.filegdb4j-journal"), "PREPARED_EXISTING");
    assertThrows(IOException.class, () -> FileGeodatabase.openWritable(target));
    try (var edit = FileGeodatabase.edit(target)) {
      edit.commit();
    }
    try (var raw = FileGeodatabase.openWritable(target)) {
      assertTrue(raw.isWritable());
    }
  }
}
