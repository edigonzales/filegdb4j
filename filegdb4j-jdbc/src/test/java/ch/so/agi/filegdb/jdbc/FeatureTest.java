package ch.so.agi.filegdb.jdbc;

import static ch.so.agi.filegdb.jdbc.DriverTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.sql.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeatureTest {
  @TempDir Path tmp;

  @Test
  void holeAndNull() throws Exception {
    Path target = tmp.resolve("rings.gdb");
    var shape = ByteBuffer.allocate(177).order(ByteOrder.LITTLE_ENDIAN);
    shape.put((byte) 1).putInt(3).putInt(2);
    for (int i : new int[] {0, 2}) {
      shape.putInt(5);
      for (double v : new double[] {i, i, i, 10 - i, 10 - i, 10 - i, 10 - i, i, i, i})
        shape.putDouble(v);
    }
    try (var c = connect(target, true);
        var sql = c.createStatement()) {
      c.setAutoCommit(false);
      sql.execute("create table plots(shape varbinary comment 'FILEGDB:POLYGON:2056:2:true:true')");
      try (var insert = c.prepareStatement("insert into plots(shape) values(?)")) {
        insert.setBytes(1, shape.array());
        insert.executeUpdate();
        insert.setNull(1, Types.VARBINARY);
        insert.executeUpdate();
      }
      c.commit();
    }
    try (var c = connect(target, false);
        var sql = c.createStatement()) {
      assertEquals(
          List.of("64.0,64.0", "null,null"),
          select(sql, "select Shape_Area,Shape_Length from plots order by OBJECTID"));
      assertEquals(1, sql.executeUpdate("delete from plots where OBJECTID=1"));
      assertEquals(List.of("1"), select(sql, "select count(*) from plots where shape is null"));
    }
  }

  @Test
  void pointInGeographicCoordinates() throws Exception {
    Path target = tmp.resolve("geographic.gdb");
    var shape =
        ByteBuffer.allocate(21)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put((byte) 1)
            .putInt(1)
            .putDouble(7.5372)
            .putDouble(47.2085)
            .array();
    try (var c = connect(target, true);
        var sql = c.createStatement()) {
      c.setAutoCommit(false);
      sql.execute("create table sites(shape varbinary comment 'FILEGDB:POINT:4326:2:true:true')");
      try (var insert = c.prepareStatement("insert into sites(shape) values(?)")) {
        insert.setBytes(1, shape);
        assertEquals(1, insert.executeUpdate());
      }
      c.commit();
    }
    try (var c = connect(target, false);
        var sql = c.createStatement();
        var r = sql.executeQuery("select * from sites")) {
      assertEquals(2, r.getMetaData().getColumnCount());
      assertTrue(r.next());
      var bytes = ByteBuffer.wrap(r.getBytes("shape")).order(ByteOrder.LITTLE_ENDIAN);
      assertEquals(7.5372, bytes.getDouble(5), 1e-9);
      assertEquals(47.2085, bytes.getDouble(13), 1e-9);
    }
    verifyGdal(target, "sites", "POINT (7.5372 47.2085)");
  }

  @Test
  void missingIndexBlocksUpdate() throws Exception {
    Path target = tmp.resolve("broken.gdb");
    try (var c = connect(target, true);
        var sql = c.createStatement()) {
      c.setAutoCommit(false);
      sql.execute("create table parcels(code integer)");
      sql.executeUpdate("insert into parcels(code) values(40)");
      sql.execute("create index ix_code on parcels(code)");
      c.commit();
    }
    try (var files = Files.list(target)) {
      Files.delete(
          files.filter(f -> f.toString().endsWith(".ix_code.atx")).findFirst().orElseThrow());
    }
    try (var c = connect(target, false);
        var sql = c.createStatement()) {
      assertThrows(SQLException.class, () -> sql.executeUpdate("update parcels set code=41"));
    }
    try (var c = connect(target, false);
        var sql = c.createStatement()) {
      assertEquals(List.of("40"), select(sql, "select code from parcels"));
    }
  }

  @Test
  void restoresSourceWindingAfterReopenAndExternalEdit() throws Exception {
    Path target = tmp.resolve("directions.gdb");
    var shape = ByteBuffer.allocate(177).order(ByteOrder.LITTLE_ENDIAN);
    shape.put((byte) 1).putInt(3).putInt(2);
    for (int i : new int[] {0, 2}) {
      shape.putInt(5);
      for (double v : new double[] {i, i, i, 10 - i, 10 - i, 10 - i, 10 - i, i, i, i})
        shape.putDouble(v + 480000.111);
    }
    try (var c = connect(target, true);
        var sql = c.createStatement()) {
      c.setAutoCommit(false);
      sql.execute(
          "create table plots(T_RingOrder int, shape varbinary comment "
              + "'FILEGDB:POLYGON:2056:2:true:true:rings')");
      try (var insert = c.prepareStatement("insert into plots(T_RingOrder,shape) values(23,?)")) {
        insert.setBytes(1, shape.array());
        assertEquals(1, insert.executeUpdate());
      }
      c.commit();
    }
    boolean external = Boolean.getBoolean("filegdb.gdal");
    if (external) {
      var proc =
          new ProcessBuilder("python3", "src/test/gdal/feature.py", "rings", target.toString())
              .inheritIO()
              .start();
      assertEquals(0, proc.waitFor());
    }
    try (var c = connect(target, false);
        var s = c.createStatement()) {
      assertEquals(1, s.executeUpdate("update plots set T_RingOrder=T_RingOrder+1"));
      try (var rs = s.executeQuery("select T_RingOrder, shape from plots")) {
        assertTrue(rs.next());
        assertEquals(external ? 26 : 24, rs.getInt(1));
        assertArrayEquals(shape.array(), rs.getBytes(2));
      }
    }
  }

  @Test
  void additionalCrs() throws Exception {
    Path target = tmp.resolve("crs.gdb");
    try (var c = connect(target, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      for (int epsg : new int[] {32632, 2154}) {
        s.execute(
            "create table site"
                + epsg
                + "(shape varbinary comment 'FILEGDB:POINT:"
                + epsg
                + ":2:false:false')");
      }
      c.commit();
    }
    try (var c = connect(target, false);
        var s = c.createStatement()) {
      assertThrows(
          SQLException.class,
          () ->
              s.execute(
                  "create table bad(shape varbinary comment"
                      + " 'FILEGDB:POINT:999999:2:false:false')"));
    }
    if (Boolean.getBoolean("filegdb.gdal")) {
      var proc =
          new ProcessBuilder("python3", "src/test/gdal/feature.py", "crs", target.toString())
              .inheritIO()
              .start();
      assertEquals(0, proc.waitFor());
    }
  }
}
