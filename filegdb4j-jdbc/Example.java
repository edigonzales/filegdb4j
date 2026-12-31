import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Properties;

/** Run with java -cp '*' Example.java /tmp/new.gdb in the extracted driver distribution. */
class Example {
  public static void main(String[] args) throws Exception {
    String url = "jdbc:filegdb:" + Path.of(args[0]).toAbsolutePath();
    var options = new Properties();
    options.setProperty("create", "true");
    try (var db = DriverManager.getConnection(url, options);
        var sql = db.createStatement()) {
      db.setAutoCommit(false);
      sql.execute("CREATE TABLE parcels(code BIGINT NOT NULL, label VARCHAR(40))");
      sql.execute("CREATE INDEX ix_code ON parcels(code)");
      try (var insert = db.prepareStatement("INSERT INTO parcels(code,label) VALUES (?,?)")) {
        insert.setLong(1, 9007199254740993L);
        insert.setString(2, "Brücke");
        insert.executeUpdate();
      }
      db.commit();
    }
    try (var db = DriverManager.getConnection(url);
        var sql = db.createStatement();
        var rows = sql.executeQuery("SELECT code,label FROM parcels WHERE code=9007199254740993")) {
      if (!rows.next()
          || rows.getLong(1) != 9007199254740993L
          || !"Brücke".equals(rows.getString(2)))
        throw new IllegalStateException("FileGDB round trip failed");
      System.out.println(rows.getLong(1) + " " + rows.getString(2));
    }
  }
}
