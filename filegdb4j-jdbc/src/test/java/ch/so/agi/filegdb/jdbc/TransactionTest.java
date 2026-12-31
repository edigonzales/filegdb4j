package ch.so.agi.filegdb.jdbc;

import static ch.so.agi.filegdb.jdbc.DriverTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransactionTest {
  @TempDir Path tmp;

  static void create(Path dir, String label) throws Exception {
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("CREATE TABLE sample_row(label varchar)");
      s.executeUpdate("INSERT INTO sample_row(label) VALUES('" + label + "')");
      c.commit();
    }
  }

  @Test
  void jdbcReopensTheOverlayWithoutMaterializingTheCatalog() throws Exception {
    Path target = tmp.resolve("lazy.gdb");
    Path work = tmp.resolve(".lazy.gdb.filegdb4j-work.gdb");
    create(target, "old");
    Path extra = Files.writeString(target.resolve("sidecar"), "untouched");
    try (var c = connect(target, false); var s = c.createStatement()) {
      c.setAutoCommit(false);
      assertEquals(1, s.executeUpdate("update sample_row set label='next'"));
      assertEquals(List.of("next"), select(s, "select label from sample_row"));
      assertTrue(Files.exists(work.resolve("a00000009.gdbtable")));
      assertFalse(Files.exists(work.resolve("sidecar")));
      assertFalse(Files.exists(work.resolve("a00000001.gdbtable")));
      c.rollback();
      assertEquals(List.of("old"), select(s, "select label from sample_row"));
      assertFalse(Files.exists(work));
    }
    assertEquals("untouched", Files.readString(extra));
  }

  @Test
  void recoveryBeforeCatalogOpen() throws Exception {
    for (String step : List.of("prepared", "between", "installed", "committed", "new")) {
      Path target = tmp.resolve(step + ".gdb");
      String prefix = "." + target.getFileName() + ".filegdb4j-";
      Path backup = tmp.resolve(prefix + "backup.gdb"),
          work = tmp.resolve(prefix + "work.gdb"),
          journal = tmp.resolve(prefix + "journal");
      boolean fresh = step.equals("new"), committed = step.equals("committed");
      if (!fresh) create(target, "old");
      Path other = tmp.resolve(step + "-next.gdb");
      create(other, "next");
      Files.move(other, work);
      Files.writeString(
          journal, committed ? "COMMITTED" : fresh ? "PREPARED_NEW" : "PREPARED_EXISTING");
      if (!fresh && !step.equals("prepared")) Files.move(target, backup);
      if (!step.equals("prepared") && !step.equals("between")) Files.move(work, target);
      Properties readOnly = new Properties();
      readOnly.setProperty("readOnly", "true");
      assertThrows(
          SQLException.class,
          () -> DriverManager.getConnection("jdbc:filegdb:" + target, readOnly));
      assertTrue(Files.exists(journal));
      if (fresh) {
        assertThrows(SQLException.class, () -> connect(target, false));
        assertFalse(Files.exists(target));
      } else
        try (var c = connect(target, false);
            var s = c.createStatement()) {
          assertEquals(
              List.of(committed ? "next" : "old"), select(s, "select label from sample_row"));
        }
      for (Path p : List.of(journal, backup, work)) assertFalse(Files.exists(p), p.toString());
    }
  }

  @Test
  void secondReaderAndBatchFailure() throws Exception {
    Path target = tmp.resolve("sharing.gdb");
    create(target, "old");
    try (var writer = connect(target, false);
        var reader = connect(target, false);
        var r = reader.createStatement();
        var s = writer.createStatement()) {
      writer.setAutoCommit(false);
      s.execute("create table sampleXrow(label varchar)");
      try (var tables = writer.getMetaData().getTables(null, "PUBLIC", "sample\\_row", null)) {
        assertTrue(tables.next());
        assertEquals("sample_row", tables.getString("TABLE_NAME"));
        assertFalse(tables.next());
      }
      s.execute("insert into sample_row(label) values('old')");
      assertEquals(1, s.executeUpdate("update sample_row set label='new' where OBJECTID=2"));
      assertEquals(0, s.executeUpdate("update sample_row set label='new' where OBJECTID=3"));
      assertEquals(
          List.of("old", "new"), select(s, "select label from sample_row order by OBJECTID"));
      assertEquals(List.of("old"), select(r, "select label from sample_row"));
      writer.commit();
      assertFalse(writer.getAutoCommit());
      assertEquals(
          List.of("new"),
          select(r, "select label from sample_row order by OBJECTID limit 1 offset 1"));
      try (var batch =
          writer.prepareStatement("insert into sample_row(OBJECTID,label) values(?,?)")) {
        batch.setNull(1, Types.INTEGER);
        batch.setString(2, "?;Ä");
        batch.addBatch();
        batch.setInt(1, 4);
        batch.addBatch();
        assertThrows(SQLException.class, batch::executeBatch);
        assertThrows(SQLException.class, writer::commit);
        writer.rollback();
        assertFalse(writer.getAutoCommit());
        assertEquals(List.of("2"), select(s, "select count(*) from sample_row"));
      }
    }
  }

  /** Runs in a separate JVM to leave the lock and working directory without cleanup. */
  public static class InterruptedWriter {
    public static void main(String[] args) throws Exception {
      var c = connect(Path.of(args[0]), false);
      c.setAutoCommit(false);
      var s = c.createStatement();
      if (s.executeUpdate("update sample_row set label='discard'") != 1)
        throw new AssertionError("Missing row");
      if (!select(s, "select label from sample_row").equals(List.of("discard")))
        throw new AssertionError("Update not visible");
      Runtime.getRuntime().halt(73);
    }
  }

  @Test
  void abruptWriterExit() throws Exception {
    Path target = tmp.resolve("abort.gdb");
    create(target, "old");
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("filegdb.child.classpath"),
                InterruptedWriter.class.getName(),
                target.toString())
            .inheritIO()
            .start();
    try {
      assertTrue(process.waitFor(45, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(73, process.exitValue());
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
    var work = tmp.resolve(".abort.gdb.filegdb4j-work.gdb");
    assertTrue(Files.isDirectory(work));
    try (var c = connect(target, false);
        var s = c.createStatement()) {
      assertEquals(List.of("old"), select(s, "select label from sample_row"));
      assertEquals(1, s.executeUpdate("update sample_row set label='retry'"));
    }
    assertFalse(Files.exists(work));
    try (var c = connect(target, false);
        var s = c.createStatement()) {
      assertEquals(List.of("retry"), select(s, "select label from sample_row"));
    }
  }

  @Test
  void lockTimeout() throws Exception {
    Path target = tmp.resolve("exclusive.gdb");
    create(target, "old");
    String url = "jdbc:filegdb:" + target;
    var options = new Properties();
    options.setProperty("exclusive", "true");
    options.setProperty("busy_timeout", "0");
    try (var c = DriverManager.getConnection(url, options)) {
      var error = assertThrows(SQLException.class, () -> DriverManager.getConnection(url, options));
      assertTrue(error.getCause().getMessage().contains("already being written"), error::toString);
      assertFalse(c.isClosed());
    }
    try (var c = DriverManager.getConnection(url, options)) {
      assertFalse(c.isClosed());
    }
    for (var invalid : List.of("-1", "2147483648", "bad")) {
      options.setProperty("busy_timeout", invalid);
      var failure =
          assertThrows(SQLException.class, () -> DriverManager.getConnection(url, options));
      assertEquals("HY024", failure.getSQLState());
    }
  }
}
