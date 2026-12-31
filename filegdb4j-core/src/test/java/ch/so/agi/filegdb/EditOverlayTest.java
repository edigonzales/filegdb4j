package ch.so.agi.filegdb;

import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;

import ch.so.agi.filegdb.table.FileGdbField;
import ch.so.agi.filegdb.write.TableDefinition;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EditOverlayTest {
  @TempDir Path tmp;
  private Path target, work;

  @BeforeEach
  void prepare() throws Exception {
    target = tmp.resolve("test.gdb");
    work = tmp.resolve(".test.gdb.filegdb4j-work.gdb");
    try (var db = FileGeodatabase.create(target)) {
      for (String name : List.of("first", "second")) {
        try (var table =
            db.createTable(
                TableDefinition.builder(name).field(FileGdbField.integer("value")).build())) {
          table.write(new Object[] {1L});
        }
      }
    }
  }

  private Set<String> names(Path path) throws IOException {
    try (var stream = Files.list(path)) {
      return stream
          .map(p -> p.getFileName().toString())
          .collect(java.util.stream.Collectors.toSet());
    }
  }

  @Test
  void onlyWritableTableIsStagedAndReadsSeeOwnChanges() throws Exception {
    Path nested = Files.createDirectory(target.resolve("unknown"));
    Files.writeString(nested.resolve("payload"), "preserve");
    Path view;
    try (var edit = FileGeodatabase.edit(target)) {
      view = edit.view();
      assertEquals(names(target), names(view));
      try (var table = edit.database().table("second")) {
        assertEquals(1, table.rowCount());
      }
      assertEquals("preserve", Files.readString(view.resolve("unknown/payload")));
      assertEquals(Set.of("unknown"), names(work));
      try (var table = edit.database().appendRows("first")) {
        table.write(new Object[] {2L});
      }
      edit.database().close();
      assertEquals(Set.of("unknown", "a00000009.gdbtable", "a00000009.gdbtablx"), names(work));
      for (String f : List.of("a00000009.gdbtable", "a00000009.gdbtablx"))
        assertFalse(Files.isSameFile(target.resolve(f), work.resolve(f)));
      try (var local = FileGeodatabase.open(view);
          var before = FileGeodatabase.open(target);
          var a = local.table("first");
          var b = before.table("first")) {
        assertEquals(2, a.rowCount());
        assertEquals(1, b.rowCount());
      }
      edit.commit();
    }
    assertThrows(
        ClosedFileSystemException.class, () -> Files.writeString(view.resolve("gdb"), "stale"));
    assertFalse(Files.exists(work));
    assertEquals("preserve", Files.readString(nested.resolve("payload")));
  }

  @Test
  void tombstonesHideOriginalUntilRollbackOrPublication() throws Exception {
    Path component = target.resolve("a00000009.gdbtable");
    for (boolean commit : List.of(false, true)) {
      try (var edit = FileGeodatabase.edit(target)) {
        edit.database().dropStandalone("first");
        assertFalse(Files.exists(edit.view().resolve("a00000009.gdbtable")));
        assertFalse(names(edit.view()).contains("a00000009.gdbtablx"));
        assertFalse(names(work).contains("a00000009.gdbtable"));
        assertTrue(Files.exists(component));
        if (commit) edit.commit();
      }
      assertEquals(!commit, Files.exists(component));
      try (var db = FileGeodatabase.open(target)) {
        assertEquals(!commit, db.dataset("first").isPresent());
        assertTrue(db.dataset("second").isPresent());
      }
    }
  }

  @Test
  void privateChannelsAndNativePathsNeverWriteThrough() throws Exception {
    Path file = Files.writeString(target.resolve("payload"), "original");
    try (var edit = FileGeodatabase.edit(target)) {
      Path view = edit.view();
      Path p = view.resolve("payload");
      assertThrows(FileAlreadyExistsException.class, () -> Files.writeString(p, "x", CREATE_NEW));
      assertThrows(
          AccessDeniedException.class, () -> Files.writeString(view.resolve("../outside"), "x"));
      Files.writeString(p, "1", APPEND);
      Files.writeString(p, "2", APPEND);
      assertEquals("original12", Files.readString(p));
      Files.delete(p);
      Files.writeString(p, "replacement", CREATE_NEW);
      assertEquals("original", Files.readString(file));
      Path nativeDir = edit.database().path();
      assertEquals(names(target), names(nativeDir));
      for (String f : names(target))
        assertFalse(Files.isSameFile(nativeDir.resolve(f), target.resolve(f)));
      Files.delete(nativeDir.resolve("payload"));
      assertFalse(Files.exists(p));
    }
    assertEquals("original", Files.readString(file));
  }

  @Test
  void detectsChangesToUntouchedAndPrivatizedFilesEvenWithOriginalTimestamp() throws Exception {
    for (boolean stage : List.of(false, true)) {
      Path file = Files.writeString(target.resolve("payload"), "old");
      var timestamp = Files.getLastModifiedTime(file);
      try (var edit = FileGeodatabase.edit(target, IntegrityMode.STRICT)) {
        Files.writeString(edit.view().resolve("new"), "new");
        if (stage) Files.writeString(edit.view().resolve("payload"), "local", APPEND);
        Files.writeString(file, "bad");
        Files.setLastModifiedTime(file, timestamp);
        assertThrows(IOException.class, edit::commit);
      }
      assertEquals("bad", Files.readString(file));
      assertFalse(Files.exists(target.resolve("new")));
      assertFalse(Files.exists(work));
    }
  }

  @Test
  void linksOnlyUntouchedFilesAfterSeal() throws Exception {
    Path original = target.resolve("timestamps");
    Path probe = tmp.resolve("probe");
    try {
      Files.createLink(probe, original);
    } catch (IOException | UnsupportedOperationException e) {
      Assumptions.abort("Hard links unavailable on test volume");
    }
    Files.delete(probe);
    var overlay = new EditOverlay(target, work, () -> {});
    Path view = overlay.root();
    Files.writeString(view.resolve("gdb"), "new");
    assertFalse(Files.exists(work.resolve("timestamps")));
    assertTrue(overlay.seal());
    overlay.complete();
    assertTrue(Files.isSameFile(original, work.resolve("timestamps")));
    assertFalse(Files.isSameFile(target.resolve("gdb"), work.resolve("gdb")));
    assertThrows(
        ClosedFileSystemException.class,
        () -> Files.writeString(view.resolve("timestamps"), "late"));
  }

  @Test
  void refusesToPrivatizeAChangedSourceAndDiscardsThePartialCopy() throws Exception {
    Path file = Files.writeString(target.resolve("payload"), "before");
    try (var edit = FileGeodatabase.edit(target, IntegrityMode.STRICT)) {
      Files.writeString(file, "edited");
      assertThrows(
          IOException.class,
          () -> Files.writeString(edit.view().resolve("payload"), "local", APPEND));
      assertFalse(Files.exists(work.resolve("payload")));
    }
    assertEquals("edited", Files.readString(file));
  }

  @Test
  void noLinksBeforeSealAndVerifiedFallbackOnUnsupportedFilesystem() throws Exception {
    var overlay = new EditOverlay(target, work, () -> {});
    Path view = overlay.root();
    Files.writeString(view.resolve("new"), "add");
    assertThrows(IllegalStateException.class, overlay::complete);
    assertTrue(overlay.seal());
    overlay.complete(
        (link, existing) -> {
          throw new UnsupportedOperationException();
        });
    for (String name : names(target)) {
      assertEquals(-1, Files.mismatch(target.resolve(name), work.resolve(name)));
      assertFalse(Files.isSameFile(target.resolve(name), work.resolve(name)));
    }
    assertEquals("add", Files.readString(work.resolve("new")));
  }

  @Test
  void failedCopyDuringAssemblyCannotPublish() throws Exception {
    Path extra = Files.writeString(target.resolve("payload"), "original");
    var overlay = new EditOverlay(target, work, () -> {});
    Files.writeString(overlay.root().resolve("new"), "add");
    assertTrue(overlay.seal());
    assertThrows(
        IOException.class,
        () ->
            overlay.complete(
                (link, existing) -> {
                  Files.createDirectory(link); // prevent both link and fallback creation
                  throw new FileSystemException(link.toString(), null, "No space left on device");
                }));
    assertEquals("original", Files.readString(extra));
    assertFalse(Files.exists(target.resolve("new")));
    try (var retry = FileGeodatabase.edit(target)) {
      retry.commit();
    }
    assertFalse(Files.exists(work));
  }

  @Test
  void cancellationDuringAssemblyReleasesLockAndPreservesOriginal() throws Exception {
    var assembling = new java.util.concurrent.atomic.AtomicBoolean();
    try (var edit =
        FileGdbEditSession.open(
            target,
            false,
            () -> {
              if (assembling.get() && Files.exists(work.resolve("gdb")))
                throw new CancellationException();
            })) {
      Files.writeString(edit.view().resolve("new"), "private");
      assembling.set(true);
      assertThrows(CancellationException.class, edit::commit);
    }
    assertFalse(Files.exists(target.resolve("new")));
    assertFalse(Files.exists(work));
    try (var edit = FileGeodatabase.edit(target)) {
      edit.commit();
    }
  }
}
