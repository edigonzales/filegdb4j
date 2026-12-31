package ch.so.agi.filegdb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import ch.so.agi.filegdb.catalog.*;
import ch.so.agi.filegdb.table.FileGdbFieldType;
import ch.so.agi.filegdb.write.RelationshipDefinition;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DriverTest {
  @TempDir Path tmp;

  static Path fixture(String name) {
    return Path.of(System.getProperty("filegdb.test.data"), "gdal", name + ".gdb");
  }

  static Connection connect(Path dir, boolean create) throws SQLException {
    Properties props = new Properties();
    props.setProperty("create", Boolean.toString(create));
    return DriverManager.getConnection("jdbc:filegdb:" + dir, props);
  }

  static List<String> select(Statement s, String sql) throws SQLException {
    List<String> rows = new ArrayList<>();
    try (var r = s.executeQuery(sql)) {
      while (r.next()) {
        StringJoiner row = new StringJoiner(",");
        for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) row.add(r.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }

  Path copy(String name) throws Exception {
    var dir = Files.createDirectory(tmp.resolve(name + ".gdb"));
    try (var entries = Files.list(fixture(name))) {
      for (var f : entries.toList()) Files.copy(f, dir.resolve(f.getFileName()));
    }
    return dir;
  }

  @Test
  void readsNativeIndex() throws Exception {
    try (var c = connect(copy("testdatetimeutc"), false);
        var s = c.createStatement()) {
      try (var keys = c.getMetaData().getPrimaryKeys(null, "PUBLIC", "surveyPoint")) {
        assertTrue(keys.next());
        assertEquals("objectid", keys.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
        assertFalse(keys.next());
      }
      try (var indexes =
          c.getMetaData().getIndexInfo(null, "PUBLIC", "surveyPoint", false, false)) {
        boolean found = false;
        while (indexes.next())
          if ("CreatorIndex".equals(indexes.getString("INDEX_NAME")))
            found =
                indexes.getBoolean("NON_UNIQUE")
                    && indexes.getString("COLUMN_NAME").equals("Creator");
        assertTrue(found);
      }
      var sql = "select objectid from surveyPoint where Creator=";
      assertTrue(select(s, "explain " + sql + "'tahrNZ'").getFirst().contains("CreatorIndex"));
      assertEquals(
          List.of("359", "360", "361", "362"), select(s, sql + "'tahrNZ' order by objectid"));
      assertEquals(List.of(), select(s, sql + "'no-such-editor'"));
      assertEquals(new FileGdbDriver.Statistics(2, 4), c.unwrap(FileGdbDriver.Statistics.class));
      assertThrows(SQLException.class, () -> s.executeUpdate("update surveyPoint set Creator='x'"));
    }
  }

  @Test
  void updatesAndRollsBackUtf16() throws Exception {
    var dir = copy("test_utf16");
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      String update = "update foo set str='Brücke?' where OBJECTID=1",
          read = "select OBJECTID,str from foo";
      assertEquals(1, s.executeUpdate(update));
      assertEquals(List.of("1,Brücke?"), select(s, read));
      try (var other = connect(dir, false);
          var st = other.createStatement()) {
        assertEquals(List.of("1,évenéven"), select(st, read));
      }
      c.rollback();
      assertFalse(c.getAutoCommit());
      assertEquals(List.of("1,évenéven"), select(s, read));
      assertEquals(1, s.executeUpdate(update));
      assertEquals(0, s.executeUpdate(update.replace("=1", "=2")));
      c.commit();
      assertFalse(c.getAutoCommit());
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(List.of("1,Brücke?"), select(s, "select OBJECTID,str from foo"));
    }
    verifyGdal(dir, "foo", "Brücke?");
  }

  static void verifyGdal(Path dir, String table, String expected) throws Exception {
    if (!Boolean.getBoolean("filegdb.gdal")) return;
    String tool = "ogrinfo";
    var p =
        new ProcessBuilder(tool, "-al", dir.toString(), table).redirectErrorStream(true).start();
    String output =
        new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(0, p.waitFor(), output);
    assertTrue(output.contains(expected), output);
  }

  @Test
  void joinsAndRollbackDdl() throws Exception {
    var dir = tmp.resolve("joined.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("CREATE TABLE parcels(pid bigint, tid varchar(20))");
      s.execute("CREATE TABLE parts(parcelid bigint,partno integer)");
      s.executeUpdate("insert into parcels(pid,tid) values (1,'0010'),(2,'10')");
      s.executeUpdate("insert into parts(parcelid,partno) values (1,101),(1,102)");
      var sql =
          "select pid,partno from parcels p join parts k on p.pid=k.parcelid order by pid,partno";
      assertEquals(List.of("1,101", "1,102"), select(s, sql));
      assertEquals(
          List.of("1,101", "1,102", "2,null"), select(s, sql.replace(" join", " left join")));
      assertFalse(Files.exists(dir));
      c.commit();
      s.executeUpdate("insert into parcels(pid,tid) values (3,'lost')");
      s.execute("create table codes(code varchar(8))");
      try (var batch =
          c.prepareStatement(
              "insert into codes(code) select ? where not exists (select 1 from codes where"
                  + " code=?)")) {
        for (String v : List.of("A", "A", "B")) {
          batch.setString(1, v);
          batch.setString(2, v);
          batch.addBatch();
        }
        assertArrayEquals(new int[] {1, 0, 1}, batch.executeBatch());
      }
      assertEquals(List.of("A", "B"), select(s, "select code from codes order by code"));
      assertEquals(
          1, s.executeUpdate("delete from parcels where pid in (select parcelid from parts)"));
      assertThrows(
          SQLException.class, () -> s.execute("insert into parts(parcelid) values ('broken')"));
      assertThrows(SQLException.class, c::commit);
      c.rollback();
      try (var again = c.createStatement()) {
        assertEquals(List.of("0010", "10"), select(again, "select tid from parcels order by pid"));
        assertFalse(c.getMetaData().getTables(null, null, "codes", null).next());
        assertEquals(1, again.executeUpdate("update parcels set tid='x' where pid=2"));
        c.commit();
      }
    }
  }

  @Test
  void resolvesExternalReferences() throws Exception {
    var dir = tmp.resolve("references.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("create table Requested(placeholder integer)");
      s.execute("create table basket(id bigint, bid varchar)");
      s.execute("create table targets(id bigint, tid varchar, owner bigint)");
      s.executeUpdate("insert into basket(id,bid) values(1,'first'),(2,'second')");
      s.executeUpdate(
          "insert into targets(id,tid,owner) values"
              + " (9007199254740993,'0010',1),(9007199254740994,'10',2)");
      c.commit();
      try (var open = s.executeQuery("select tid from targets order by id")) {
        assertTrue(open.next());
        assertEquals("0010", open.getString(1));
        var values = new StringJoiner(",");
        for (int i = 0; i < 256; i++)
          values.add("(" + i + ",cast(? as varchar),cast(? as varchar))");
        String sql =
            "select ref.id,basket.bid,req.slot from targets ref join basket on basket.id=ref.owner "
                + "join (values "
                + values
                + ") req(slot,tid,bid) on ref.tid=req.tid "
                + "where (req.bid is null or basket.bid=req.bid) order by req.slot";
        try (var query = c.prepareStatement(sql)) {
          for (int i = 0; i < 256; i++) {
            query.setString(i * 2 + 1, i % 2 == 0 ? "0010" : "10");
            query.setString(i * 2 + 2, i % 3 == 0 ? null : i % 2 == 0 ? "first" : "second");
          }
          try (var r = query.executeQuery()) {
            for (int i = 0; i < 256; i++) {
              assertTrue(r.next());
              assertEquals(9007199254740993L + i % 2, r.getLong(1));
              assertEquals(i % 2 == 0 ? "first" : "second", r.getString(2));
              assertEquals(i, r.getInt(3));
            }
            assertFalse(r.next());
          }
        }
        assertTrue(open.next());
        assertEquals("10", open.getString(1));
      }
    }
  }

  static void gdal(String... args) throws Exception {
    var command = new ArrayList<>(List.of("python3", "src/test/gdal/index.py"));
    command.addAll(List.of(args));
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output =
        new String(
            process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
  }

  @Test
  void readsMultiPageIndex() throws Exception {
    if (!Boolean.getBoolean("filegdb.gdal")) return;
    var dir = tmp.resolve("native.gdb");
    gdal(dir.toString());
    try (var c = connect(dir, false);
        var stmt = c.createStatement()) {
      String select = "select OBJECTID from numbers where num=9007199254742993";
      assertTrue(select(stmt, "explain " + select).getFirst().contains("num_idx"));
      assertEquals(List.of("2001"), select(stmt, select));
      assertEquals(new FileGdbDriver.Statistics(1, 1), c.unwrap(FileGdbDriver.Statistics.class));
      assertEquals(List.of("2001"), select(stmt, select.replace("num=", "num+0=")));
      assertEquals(2201, c.unwrap(FileGdbDriver.Statistics.class).rowsRead());
    }
  }

  @Test
  void rebuildsIndexesAfterUpdatesAndDeletes() throws Exception {
    var dir = tmp.resolve("indexed.gdb");
    String common = "ü".repeat(85);
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("create table parcels(num bigint, label varchar(200))");
      try (var batch = c.prepareStatement("insert into parcels(num,label) values(?,?)")) {
        for (int i = 0; i < 1200; i++) {
          batch.setLong(1, 9007199254740993L + i);
          batch.setString(2, common + i);
          batch.addBatch();
        }
        batch.executeBatch();
      }
      s.executeUpdate("insert into parcels(num,label) values(null,null),(-3,'ä'),(-3,'ä')");
      s.execute("create index ix_num on parcels(num)");
      s.execute("create index ix_label on parcels(label)");
      c.commit();
      assertEquals(
          List.of("1202", "1203"),
          select(s, "select OBJECTID from parcels where num=-3 order by OBJECTID"));
      assertEquals(
          List.of("17"), select(s, "select OBJECTID from parcels where label='" + common + "16'"));
      assertEquals(1, s.executeUpdate("update parcels set num=44 where OBJECTID=17"));
      assertEquals(1, s.executeUpdate("delete from parcels where OBJECTID=18"));
      c.rollback();
      assertEquals(
          List.of("17"), select(s, "select OBJECTID from parcels where num=9007199254741009"));
      assertEquals(1, s.executeUpdate("update parcels set num=44 where OBJECTID=17"));
      assertEquals(1, s.executeUpdate("delete from parcels where OBJECTID=18"));
      c.commit();
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(List.of("17"), select(s, "select OBJECTID from parcels where num=44"));
      assertEquals(
          List.of("19", "20"),
          select(
              s,
              "select OBJECTID from parcels where num between 9007199254741010 and 9007199254741012"
                  + " order by OBJECTID"));
      assertEquals(2, c.unwrap(FileGdbDriver.Statistics.class).indexLookups());
    }
    if (Boolean.getBoolean("filegdb.gdal")) {
      gdal(dir.toString(), "parcels", "num=44", "17");
      gdal(dir.toString(), "parcels", "num=-3", "1202", "1203");
      gdal(dir.toString(), "parcels", "label='ä'", "1202", "1203");
    }
  }

  private byte[] rectangle(double width) {
    var b = java.nio.ByteBuffer.allocate(93).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.put((byte) 1).putInt(3).putInt(1).putInt(5);
    for (double x : new double[] {0, 0, 0, 10, width, 10, width, 0, 0, 0}) b.putDouble(x);
    return b.array();
  }

  @Test
  void measuredPolygon() throws Exception {
    var dir = tmp.resolve("survey.gdb");
    String read = "select Shape_Area_,Shape_Length,Shape_Area from parcels";
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute(
          "create table parcels(Shape_Area int, shape varbinary comment"
              + " 'FILEGDB:POLYGON:2056:2:true:true')");
      try (var q = c.prepareStatement("insert into parcels(shape,Shape_Area) values(?,197)")) {
        q.setBytes(1, rectangle(20));
        assertEquals(1, q.executeUpdate());
      }
      c.commit();
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      assertEquals(List.of("200.0,60.0,197"), select(s, read));
      try (var change = c.prepareStatement("update parcels set shape=? where OBJECTID=1")) {
        change.setBytes(1, rectangle(25));
        assertEquals(1, change.executeUpdate());
        assertEquals(List.of("250.0,70.0,197"), select(s, read));
        c.rollback();
        assertEquals(List.of("200.0,60.0,197"), select(s, read));
        change.setBytes(1, rectangle(15));
        assertEquals(1, change.executeUpdate());
        c.commit();
      }
    }
    try (var db = ch.so.agi.filegdb.FileGeodatabase.open(dir);
        var table = db.table("parcels")) {
      assertEquals(15, table.geomField().geometry().extent().xMax(), 1e-6);
      assertEquals(150, (Double) table.read(1).get("Shape_Area_"), 1e-6);
    }
    verifyGdal(dir, "parcels", "Shape_Area_ (Real) = 150");
    if (Boolean.getBoolean("filegdb.gdal")) {
      var process =
          new ProcessBuilder("python3", "src/test/gdal/feature.py", "change", dir.toString())
              .redirectErrorStream(true)
              .start();
      String output =
          new String(
              process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      assertEquals(0, process.waitFor(), output);
      try (var c = connect(dir, false);
          var s = c.createStatement()) {
        assertEquals(List.of("150.0,50.0,198"), select(s, read));
      }
    }
  }

  @Test
  void rollsBackAndCommitsCatalogRemoval() throws Exception {
    var dir = tmp.resolve("catalog.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      s.execute("BEGIN");
      s.execute("create table preserved(txt varchar(20))");
      s.execute("create table obsolete(txt varchar(20))");
      s.execute("COMMIT");
      s.execute("drop table obsolete");
      c.rollback();
      try (var next = c.createStatement()) {
        assertEquals(List.of("0"), select(next, "select count(*) from obsolete"));
        next.execute("drop table obsolete");
        c.commit();
      }
    }
    try (var db = ch.so.agi.filegdb.FileGeodatabase.open(dir)) {
      assertTrue(db.dataset("preserved").isPresent());
      assertTrue(db.dataset("obsolete").isEmpty());
    }
  }

  @Test
  void circleIsMeasuredAnalytically() throws Exception {
    try (var db = ch.so.agi.filegdb.FileGeodatabase.open(fixture("curves"));
        var t = db.table("polygon")) {
      var r = t.read(1);
      var m = ch.so.agi.filegdb.geometry.GeometryMeasures.of(r.geometry());
      assertEquals(1.80492585969112, Math.abs(m.signedArea()), 1e-7);
      assertEquals(4.76249590911315, m.length(), 1e-7);
    }
  }

  @Test
  void preservesDomainsAndRelationships() throws Exception {
    Path dir = tmp.resolve("domains.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      var catalog = c.unwrap(FileGdbCatalog.class);
      catalog.createDomain(
          new CodedValueDomain(
              "LandUse",
              FileGdbFieldType.STRING,
              "Land use",
              List.of(new CodedValue("Park", "P"), new CodedValue("Forest", "F"))));
      s.execute("create table land(pid bigint, usecode varchar(10) comment 'DOMAIN:LandUse')");
      s.execute("create table owners(oid bigint, parcel bigint)");
      s.execute("insert into land(pid,usecode) values(1,'P')");
      s.execute("insert into owners(oid,parcel) values(2,1)");
      catalog.createRelationship(
          RelationshipDefinition.builder("land_owners")
              .originClass("land")
              .destinationClass("owners")
              .cardinality(RelationshipCardinality.ONE_TO_MANY)
              .originPrimaryKey("pid")
              .originForeignKey("parcel")
              .labels("owners", "land")
              .build());
      c.commit();
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(1, c.unwrap(FileGdbCatalog.class).relationships().size());
      assertEquals(1, c.unwrap(FileGdbCatalog.class).domains().size());
      assertThrows(SQLException.class, () -> s.executeUpdate("update land set usecode='X'"));
      assertEquals(1, s.executeUpdate("update land set usecode='F'"));
      assertEquals(
          List.of("2,F"), select(s, "select oid,usecode from land join owners on pid=parcel"));
    }
    verifyGdal(dir, "land", "LandUse");
  }

  @Test
  void editsGdalFeatureClass() throws Exception {
    if (!Boolean.getBoolean("filegdb.gdal")) return;
    var dir = tmp.resolve("existing.gdb");
    for (String mode : List.of("create", "inspect")) {
      var process =
          new ProcessBuilder("python3", "src/test/gdal/feature.py", mode, dir.toString())
              .redirectErrorStream(true)
              .start();
      String output =
          new String(
              process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      assertEquals(0, process.waitFor(), output);
      if (mode.equals("inspect")) break;
      try (var c = connect(dir, false);
          var q =
              c.prepareStatement(
                  "update properties set shape=?, identifier=? where identifier=?")) {
        q.setBytes(1, rectangle(25));
        q.setLong(2, 9007199254740995L);
        q.setLong(3, 9007199254740993L);
        assertEquals(1, q.executeUpdate());
      }
    }
  }

  @Test
  void editsAttributedMappingTable() throws Exception {
    Path dir = tmp.resolve("mapping.gdb");
    try (var c = connect(dir, true);
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("create table land(pid bigint)");
      s.execute("create table owners(owner_id bigint, contact_id bigint)");
      s.execute("create table contacts(cid bigint)");
      s.execute("create table shares(parcel bigint, person bigint, amount integer)");
      s.execute("insert into land(pid) values(11),(12)");
      s.execute("insert into contacts(cid) values(31),(32)");
      s.execute("insert into owners(owner_id,contact_id) values(21,31),(22,32)");
      s.execute("insert into shares(parcel,person,amount) values(11,21,40),(11,22,60),(12,21,100)");
      var catalog = c.unwrap(FileGdbCatalog.class);
      catalog.createRelationship(
          RelationshipDefinition.builder("details")
              .originClass("contacts")
              .destinationClass("owners")
              .originPrimaryKey("cid")
              .originForeignKey("contact_id")
              .cardinality(RelationshipCardinality.ONE_TO_ONE)
              .build());
      catalog.createRelationship(
          RelationshipDefinition.builder("shares")
              .originClass("land")
              .destinationClass("owners")
              .originPrimaryKey("pid")
              .originForeignKey("parcel")
              .destinationPrimaryKey("owner_id")
              .destinationForeignKey("person")
              .cardinality(RelationshipCardinality.MANY_TO_MANY)
              .mappingTable("shares")
              .attributed(true)
              .build());
      c.commit();
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      var relations = c.unwrap(FileGdbCatalog.class).relationships();
      assertTrue(
          relations.stream().anyMatch(r -> r.cardinality() == RelationshipCardinality.ONE_TO_ONE));
      var shares =
          relations.stream()
              .filter(r -> r.cardinality() == RelationshipCardinality.MANY_TO_MANY)
              .findFirst()
              .orElseThrow();
      assertTrue(shares.attributed());
      assertEquals(
          Set.of("pid", "owner_id", "parcel", "person"),
          java.util.stream.Stream.concat(
                  shares.originKeys().stream(), shares.destinationKeys().stream())
              .map(RelationshipKey::objectKeyName)
              .collect(java.util.stream.Collectors.toSet()));
      assertEquals(1, s.executeUpdate("update shares set amount=45 where parcel=11 and person=21"));
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(
          List.of("11,31,45", "11,32,60", "12,31,100"),
          select(
              s,
              "select pid,cid,amount from land join shares on parcel=pid join owners on"
                  + " person=owner_id join contacts on contact_id=cid order by pid,cid"));
    }
  }

  @Test
  void rejectsManagedFeatureClass() throws Exception {
    Path dir = copy("testdatetimeutc");
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertThrows(
          SQLException.class,
          () -> s.executeUpdate("update surveyPoint set Creator='changed' where OBJECTID=359"));
    }
    try (var c = connect(dir, false);
        var s = c.createStatement()) {
      assertEquals(
          List.of("tahrNZ"), select(s, "select Creator from surveyPoint where OBJECTID=359"));
    }
  }
}
