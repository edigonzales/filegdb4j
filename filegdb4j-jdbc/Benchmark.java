import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Properties;

/** Manual local benchmark. Requires an unused .gdb path and deliberately retains the result. */
class Benchmark {
  static long start = System.nanoTime();

  static void elapsed(String phase) {
    long now = System.nanoTime();
    System.out.printf("%s %.3fs%n", phase, (now - start) / 1e9);
    start = now;
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath();
    String url = "jdbc:filegdb:" + file;
    var options = new Properties();
    options.setProperty("create", "true");
    final int count = 50000;
    try (var db = DriverManager.getConnection(url, options);
        var sql = db.createStatement()) {
      db.setAutoCommit(false);
      sql.execute("CREATE TABLE parcels(code BIGINT, label VARCHAR(40))");
      elapsed("create");
      try (var q = db.prepareStatement("INSERT INTO parcels(code,label) VALUES(?,?)")) {
        for (int i = 0; i < count; i++) {
          int key = i * 7919 % count;
          q.setLong(1, key);
          q.setString(2, "Brücke " + key);
          q.addBatch();
          if (i % 500 == 499) q.executeBatch();
        }
      }
      elapsed("insert");
      sql.execute("CREATE INDEX ix_code ON parcels(code)");
      elapsed("index");
      db.commit();
      elapsed("publish");
    }
    try (var db = DriverManager.getConnection(url);
        var sql = db.createStatement()) {
      db.setAutoCommit(false);
      long sum = 0;
      try (var rows = sql.executeQuery("SELECT code,label FROM parcels");
          var out = Files.newBufferedWriter(Path.of(file + ".tsv"))) {
        while (rows.next()) {
          long id = rows.getLong(1);
          String label = rows.getString(2);
          if (!label.equals("Brücke " + id)) throw new AssertionError(id);
          sum += id;
          out.write(id + "\t" + label + "\n");
        }
      }
      if (sum != (long) count * (count - 1) / 2) throw new AssertionError(sum);
      elapsed("reopen and export");
      if (sql.executeUpdate("UPDATE parcels SET code=-42 WHERE code=42") != 1)
        throw new AssertionError();
      elapsed("stage and update");
      try (var paths =
          Files.walk(file.resolveSibling("." + file.getFileName() + ".filegdb4j-work.gdb"))) {
        long bytes = 0;
        for (Path path : paths.filter(Files::isRegularFile).toList()) bytes += Files.size(path);
        System.out.println("staged bytes " + bytes);
      }
      db.commit();
      elapsed("rebuild and publish");
    }
    try (var db = DriverManager.getConnection(url);
        var sql = db.createStatement();
        var rows = sql.executeQuery("SELECT label FROM parcels WHERE code=-42")) {
      if (!rows.next() || !"Brücke 42".equals(rows.getString(1)) || rows.next())
        throw new AssertionError();
      elapsed("reopen and find");
    }
  }
}
