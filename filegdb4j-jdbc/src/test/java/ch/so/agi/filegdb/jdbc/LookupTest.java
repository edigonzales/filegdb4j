package ch.so.agi.filegdb.jdbc;

import static ch.so.agi.filegdb.jdbc.DriverTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LookupTest {
  @TempDir Path tmp;

  @Test
  void uncommittedIntegerKeys() throws Exception {
    Path dir = tmp.resolve("dirty.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("create table items(k bigint, name varchar)");
      s.execute("insert into items(k,name) values(1,'a'),(2,'b'),(2,'c'),(null,'d')");
      s.execute("create index ix_k on items(k)");
      c.commit();
      assertEquals(1, s.executeUpdate("update items set k=2 where k=1"));
      assertEquals(
          List.of("a", "b", "c"), select(s, "select name from items where k=2 order by name"));
      var before = c.unwrap(FileGdbDriver.Statistics.class);
      assertEquals(3, s.executeUpdate("update items set k=9007199254740993 where k=2"));
      assertEquals(0, s.executeUpdate("delete from items where k=2"));
      assertEquals(3, c.unwrap(FileGdbDriver.Statistics.class).rowsRead() - before.rowsRead());
      s.execute("insert into items(k,name) values(2,'e')");
      assertEquals(List.of("e"), select(s, "select name from items where k=2"));
      assertEquals(3, s.executeUpdate("delete from items where k=9007199254740993"));
      assertEquals(1, s.executeUpdate("update items set k=null where k=2"));
      assertEquals(List.of(), select(s, "select name from items where k=2"));
      c.rollback();
      assertEquals(1, s.executeUpdate("delete from items where k=1"));
      assertEquals(List.of("b", "c"), select(s, "select name from items where k=2 order by name"));
      c.commit();
      assertEquals(List.of("b", "c"), select(s, "select name from items where k=2 order by name"));
    }
  }

  @Test
  void indexedBlocks() throws Exception {
    Path dir = tmp.resolve("blocks.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("create table targets(tid bigint, label varchar)");
      try (var q = c.prepareStatement("insert into targets(tid,label) values(?,?)")) {
        for (int i = 0; i < 10000; i++) {
          int id = i * 7919 % 10000;
          q.setLong(1, id);
          q.setString(2, "obj" + id);
          q.addBatch();
          if (i % 250 == 249) q.executeBatch();
        }
      }
      s.execute("create index ix_tid on targets(tid)");
      c.commit();
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      for (int size : new int[] {1, 10, 100, 256, 257, 500})
        for (boolean shared : new boolean[] {true, false}) {
          var before = c.unwrap(FileGdbDriver.Statistics.class);
          int blocks = 0;
          for (int start = 0; start < size; start += 256) {
            int n = Math.min(256, size - start);
            var values = new StringJoiner(",");
            for (int i = 0; i < n; i++) values.add("(" + i + ",cast(? as bigint))");
            String sql =
                "select req.slot,t.label from (values "
                    + values
                    + ") req(slot,id) join targets t on t.tid=req.id order by req.slot";
            try (var q = c.prepareStatement(sql)) {
              for (int i = 0; i < n; i++) q.setLong(1 + i, shared ? 42 : start + i);
              try (var rows = q.executeQuery()) {
                blocks++;
                for (int i = 0; i < n; i++) {
                  assertTrue(rows.next());
                  assertEquals(i, rows.getInt(1));
                  assertEquals("obj" + (shared ? 42 : start + i), rows.getString(2));
                }
                assertFalse(rows.next());
              }
            }
          }
          var after = c.unwrap(FileGdbDriver.Statistics.class);
          long reads = after.rowsRead() - before.rowsRead(),
              lookups = after.indexLookups() - before.indexLookups();
          System.out.printf(
              "size=%d shared=%s blocks=%d lookups=%d reads=%d%n",
              size, shared, blocks, lookups, reads);
          assertEquals((size + 255) / 256, blocks);
          assertEquals(size, reads);
          assertEquals(size, lookups);
        }
      assertEquals(1, s.executeUpdate("update targets set tid=-1 where tid=42"));
      var beforeDirty = c.unwrap(FileGdbDriver.Statistics.class);
      assertEquals(List.of("obj42"), select(s, "select label from targets where tid=-1"));
      assertEquals(List.of(), select(s, "select label from targets where tid=42"));
      assertEquals(List.of("obj77"), select(s, "select label from targets where tid=77"));
      assertEquals(2, c.unwrap(FileGdbDriver.Statistics.class).rowsRead() - beforeDirty.rowsRead());
      assertEquals(
          List.of("-1", "0", "1"), select(s, "select tid from targets where tid<2 order by tid"));
      c.commit();
      assertEquals(List.of("obj42"), select(s, "select label from targets where tid=-1"));
    }
  }
}
