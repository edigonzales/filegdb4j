package ch.so.agi.filegdb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IntegrityPropertyTest {
  @TempDir Path tmp;

  @Test
  void advertisesManagedAndRejectsInvalidModeBeforeCreatingAnything() throws Exception {
    Path target = tmp.resolve("invalid.gdb");
    var url = "jdbc:filegdb:" + target;
    var driver = new FileGdbDriver();
    var property =
        Arrays.stream(driver.getPropertyInfo(url, new Properties()))
            .filter(x -> x.name.equals("integrityMode"))
            .findFirst()
            .orElseThrow();
    assertEquals("managed", property.value);
    assertArrayEquals(new String[] {"managed", "strict"}, property.choices);
    Properties props = new Properties();
    props.setProperty("create", "true");
    props.setProperty("integrityMode", "stric");
    assertEquals(
        "HY024", assertThrows(SQLException.class, () -> driver.connect(url, props)).getSQLState());
    assertFalse(Files.exists(target));
  }

  @ParameterizedTest
  @ValueSource(strings = {"default", "managed", "STRICT", "strict"})
  void modeSurvivesRollbackAndReopeningTheWriter(String mode) throws Exception {
    Path target = tmp.resolve("existing.gdb");
    TransactionTest.create(target, "old");
    var extra = Files.writeString(target.resolve("sidecar"), "aaa");
    var stamp = FileTime.fromMillis(1700000000000L);
    Files.setLastModifiedTime(extra, stamp);
    Properties props = new Properties();
    if (!mode.equals("default")) props.setProperty("integrityMode", mode);
    props.setProperty("exclusive", "true");
    boolean strict = mode.equalsIgnoreCase("strict");
    try (var c = DriverManager.getConnection("jdbc:filegdb:" + target, props);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.executeUpdate("UPDATE sample_row SET label='discard'");
      c.rollback();
      s.executeUpdate("UPDATE sample_row SET label='new'");
      // Deliberately break the writer contract with an invisible change to an untouched file.
      Files.writeString(extra, "bbb");
      Files.setLastModifiedTime(extra, stamp);
      if (strict) assertThrows(SQLException.class, c::commit);
      else c.commit();
    }
    assertEquals("bbb", Files.readString(extra));
    try (var c = DriverTest.connect(target, false);
        var s = c.createStatement()) {
      assertEquals(
          List.of(strict ? "old" : "new"), DriverTest.select(s, "SELECT label FROM sample_row"));
    }
  }
}
