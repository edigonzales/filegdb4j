package ch.so.agi.filegdb.jdbc;

import static ch.so.agi.filegdb.jdbc.DriverTest.*;
import static org.junit.jupiter.api.Assertions.*;

import ch.so.agi.filegdb.FileGeodatabase;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditContractTest {
  @TempDir Path tmp;

  private Path create() throws Exception {
    Path dir = tmp.resolve("counter.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("CREATE TABLE sample (x BIGINT, label VARCHAR)");
      s.execute("INSERT INTO sample(x,label) VALUES(1,'old')");
      s.execute("CREATE INDEX ix_sample ON sample(x)");
      s.execute("CREATE INDEX ix_label ON sample(label)");
      c.commit();
    }
    return dir;
  }

  @Test
  void deltaQueriesAndQuotedText() throws Exception {
    var dir = create();
    String update = "/* allocator */ SELECT x FROM FINAL/*x*/TABLE ( \n UpDaTe sample SET x=x+1 )";
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(List.of("2"), select(s, update));
      c.setAutoCommit(false);
      try (var q = c.prepareStatement("select x from final table ( UPDATE sample set x=? )")) {
        q.setLong(1, 77);
        try (var r = q.executeQuery()) {
          assertTrue(r.next());
          assertEquals(77, r.getLong(1));
        }
        c.rollback();
      }
      assertEquals(List.of("2"), select(s, "SELECT x FROM sample"));
      c.setAutoCommit(true);
      c.setReadOnly(true);
      assertTrue(c.getMetaData().isReadOnly());
      assertEquals(List.of("FINAL TABLE (UPDATE "), select(s, "SELECT 'FINAL TABLE (UPDATE '"));
      assertEquals(List.of("a';b"), select(s, "SELECT 'a'';b' -- FINAL TABLE (UPDATE x"));
      assertEquals(List.of("1"), select(s, "select 1 as \"FINAL TABLE (UPDATE \"; /* ; */"));
      assertThrows(SQLException.class, () -> select(s, update));
      assertThrows(SQLException.class, () -> s.execute("select 1; delete from sample"));
      try (var q = c.prepareStatement(update)) {
        assertThrows(SQLException.class, q::executeQuery);
      }
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(List.of("2"), select(s, "select x from sample where x=2"));
    }
  }

  @Test
  void capabilitiesMatchDdlAndRollback() throws Exception {
    try (var c = connect(create(), false);
        var s = c.createStatement()) {
      var m = c.getMetaData();
      assertFalse(m.supportsAlterTableWithAddColumn());
      assertFalse(m.supportsAlterTableWithDropColumn());
      assertFalse(m.dataDefinitionCausesTransactionCommit());
      assertFalse(m.dataDefinitionIgnoredInTransactions());
      assertTrue(m.supportsDataDefinitionAndDataManipulationTransactions());
      assertFalse(m.supportsSavepoints());
      assertFalse(m.supportsStoredProcedures());
      assertTrue(m.getDatabaseProductVersion().startsWith("FileGDB"));
      assertThrows(
          SQLFeatureNotSupportedException.class, () -> s.execute("alter table sample add z int"));
      c.setAutoCommit(false);
      s.execute("create table discarded (id integer)");
      c.rollback();
      try (var r = c.getMetaData().getTables(null, null, "discarded", null)) {
        assertFalse(r.next());
      }
    }
  }

  @Test
  void appendThroughCoreMaintainsBothIndexesAndRollback() throws Exception {
    Path dir = create();
    for (boolean commit : new boolean[] {false, true}) {
      try (var edit = FileGeodatabase.edit(dir)) {
        edit.database().validateAppend("sample");
        try (var w = edit.database().appendRows("sample")) {
          w.write(new Object[] {2L, "new"});
        }
        if (commit) edit.commit();
      }
      try (var c = connect(dir, false);
          var s = c.createStatement()) {
        var expected = commit ? List.of("1", "2") : List.of("1");
        assertEquals(expected, select(s, "select x from sample order by x"));
        assertEquals(List.of("old"), select(s, "select label from sample where x=1"));
        assertEquals(
            commit ? List.of("new") : List.of(), select(s, "select label from sample where x=2"));
        assertEquals(
            commit ? List.of("2") : List.of(), select(s, "select x from sample where label='new'"));
        assertTrue(c.unwrap(FileGdbDriver.Statistics.class).indexLookups() >= 3);
      }
    }
    Path index;
    try (var files = Files.list(dir)) {
      index = files.filter(f -> f.toString().endsWith(".ix_sample.atx")).findFirst().orElseThrow();
    }
    Files.write(index, new byte[4]);
    try (var edit = FileGeodatabase.edit(dir)) {
      assertThrows(java.io.IOException.class, () -> edit.database().appendRows("sample"));
    }
    assertEquals(4, Files.size(index));
  }

  @Test
  void cancelWhileWaitingForWriterLock() throws Exception {
    var path = create();
    try (var c = connect(path, false);
        var s = c.createStatement()) {
      try (var lock = FileGeodatabase.edit(path)) {
        var result =
            new java.util.concurrent.FutureTask<SQLException>(
                () ->
                    assertThrows(
                        SQLException.class, () -> s.executeUpdate("UPDATE sample SET x=2")));
        var worker = Thread.ofPlatform().start(result);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (worker.getState() != Thread.State.TIMED_WAITING
            && !result.isDone()
            && System.nanoTime() < deadline) Thread.sleep(1);
        s.cancel();
        assertEquals("57014", result.get(3, java.util.concurrent.TimeUnit.SECONDS).getSQLState());
      }
      assertEquals(List.of("1"), select(s, "SELECT x FROM sample"));
      assertEquals(1, s.executeUpdate("UPDATE sample SET x=3"));
    }
  }

  @Test
  void multiLevelTextIndexWithDuplicatesAcrossSortedRuns() throws Exception {
    Path path = create();
    try (var edit = FileGeodatabase.edit(path)) {
      try (var writer = edit.database().appendRows("sample")) {
        for (long i = 2; i < 9700; i++) {
          writer.write(new Object[] {i, i % 100 == 0 ? "target" : "k" + (10000 - i)});
        }
      }
      edit.commit();
    }
    try (var c = connect(path, false);
        var s = c.createStatement()) {
      assertEquals(List.of("96"), select(s, "SELECT count(*) FROM sample WHERE label='target'"));
      assertEquals(List.of("9699"), select(s, "SELECT x FROM sample WHERE label='k301'"));
      assertEquals(List.of("old"), select(s, "SELECT label FROM sample WHERE x=1"));
      assertEquals(98, c.unwrap(FileGdbDriver.Statistics.class).rowsRead());
    }
    try (var files = Files.list(path)) {
      assertFalse(files.anyMatch(f -> f.getFileName().toString().startsWith(".atx-sort-")));
    }
  }
}
