package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.IntegrityMode;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;

/** JDBC driver for local File Geodatabases. Use jdbc:filegdb:/path/to/data.gdb. */
public final class FileGdbDriver implements Driver {
  static final String PREFIX = "jdbc:filegdb:";

  static {
    try {
      DriverManager.registerDriver(new FileGdbDriver());
    } catch (SQLException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  public boolean acceptsURL(String url) {
    return url != null && url.startsWith(PREFIX);
  }

  public Connection connect(String url, Properties info) throws SQLException {
    if (!acceptsURL(url)) return null;
    try {
      var target = Path.of(url.substring(PREFIX.length())).toAbsolutePath().normalize();
      if (target.getFileName() == null
          || !target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gdb"))
        throw new SQLException("Expected a directory ending in .gdb");
      boolean create = Boolean.parseBoolean(info.getProperty("create", "false"));
      boolean readOnly = Boolean.parseBoolean(info.getProperty("readOnly", "false"));
      String timeout = info.getProperty("busy_timeout", "5000");
      if (!timeout.matches("[0-9]{1,10}") || Long.parseLong(timeout) > Integer.MAX_VALUE)
        throw new SQLException("Invalid busy_timeout", "HY024");
      return new Session(
              target,
              create,
              readOnly,
              Boolean.parseBoolean(info.getProperty("exclusive", "false")),
              Integer.parseInt(timeout), integrityMode(info))
          .connection;
    } catch (IOException | RuntimeException e) {
      throw new SQLException("Cannot open " + url, e);
    }
  }

  private static IntegrityMode integrityMode(Properties info) throws SQLException {
    String value = info.getProperty("integrityMode", "managed");
    try {
      return IntegrityMode.valueOf(value.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new SQLException("Invalid integrityMode, expected managed or strict", "HY024", e);
    }
  }

  public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
    var mode = new DriverPropertyInfo("integrityMode", info == null ? "managed" : info.getProperty("integrityMode", "managed"));
    mode.choices = new String[] {"managed", "strict"};
    mode.description = "Verify metadata and touched files (managed) or all original contents (strict).";
    return new DriverPropertyInfo[] {
      new DriverPropertyInfo("create", "false"),
      new DriverPropertyInfo("readOnly", "false"),
      new DriverPropertyInfo("exclusive", "false"),
      new DriverPropertyInfo("busy_timeout", "5000"), mode
    };
  }

  public int getMajorVersion() {
    return 0;
  }

  public int getMinorVersion() {
    return 1;
  }

  public boolean jdbcCompliant() {
    return false;
  }

  public Logger getParentLogger() {
    return Logger.getLogger("ch.so.agi.filegdb.jdbc");
  }

  /** Physical accesses since the connection was opened. */
  public record Statistics(long indexLookups, long rowsRead) {}
}

final class Session implements InvocationHandler {
  private static final String ENGINE = " ENGINE \"" + FileGdbEngine.class.getName() + "\"";
  private final Store store;
  private final boolean permanentReadOnly;
  private Connection sql;
  final Connection connection = proxy(Connection.class, this);
  private boolean auto = true, failed, schemaChanged, closed, newDatabase;

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(Session.class.getClassLoader(), new Class[] {type}, handler));
  }

  Session(Path target, boolean create, boolean readOnly, boolean exclusive, int timeoutMillis, IntegrityMode integrityMode)
      throws SQLException, IOException {
    store = new Store(target, timeoutMillis, integrityMode);
    permanentReadOnly = store.readOnly = readOnly;
    try {
      if (readOnly && (exclusive || create))
        throw new SQLException("Incompatible readOnly options");
      ch.so.agi.filegdb.FileGdbEditSession.recoverIfNeeded(target, readOnly, timeoutMillis);
      if (create) {
        store.begin(true);
        newDatabase = true;
      } else if (!Files.isDirectory(target)) throw new IOException("Missing FileGDB " + target);
      if (exclusive && !create) store.begin(false);
      load();
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  private static String quote(String name) {
    return "\"" + name.replace("\"", "\"\"") + "\"";
  }

  private void load() throws SQLException, IOException {
    if (sql != null) sql.close();
    sql =
        DriverManager.getConnection(
            "jdbc:h2:mem:;DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;OPTIMIZE_REUSE_RESULTS=FALSE;NON_KEYWORDS=KEY,VALUE,USER,YEAR,DAY,MONTH");
    store.loading = true;
    FileGdbEngine.ACTIVE.set(store);
    try (var s = sql.createStatement()) {
      for (var dataset : store.catalog().datasets()) {
        var t = store.reader(dataset.name());
        var cols = new StringJoiner(",");
        for (var f : t.fields())
          cols.add(
              quote(f.name())
                  + " "
                  + FileGdbEngine.sqlType(f)
                  + (f.nullable() || f.type() == ch.so.agi.filegdb.table.FileGdbFieldType.OBJECTID
                      ? ""
                      : " NOT NULL")
                  + (f.type() == ch.so.agi.filegdb.table.FileGdbFieldType.GEOMETRY
                          && f.alias() != null
                      ? " COMMENT '" + f.alias().replace("'", "''") + "'"
                      : ""));
        s.execute("CREATE TABLE " + quote(dataset.name()) + "(" + cols + ")" + ENGINE);
      }
    } finally {
      FileGdbEngine.ACTIVE.remove();
      store.loading = false;
      store.invalidate();
    }
  }

  private void close() throws IOException, SQLException {
    if (closed) return;
    closed = true;
    try {
      store.finish(false);
    } finally {
      if (sql != null) sql.close();
    }
  }

  private void finish(boolean commit) throws Exception {
    if (commit && failed) throw new SQLException("Rollback required", "25000");
    try {
      store.finish(commit);
      if (!commit && newDatabase) store.begin(true);
      if (commit) newDatabase = false;
      if (!commit && schemaChanged) load();
      failed = schemaChanged = false;
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  private static Object call(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static Object wrapper(Object p, String method, Object[] args) throws SQLException {
    boolean matches = ((Class<?>) args[0]).isInstance(p);
    if (method.equals("isWrapperFor")) return matches;
    if (matches) return p;
    throw new SQLException("Unsupported unwrap");
  }

  public Object invoke(Object p, Method m, Object[] args) throws Throwable {
    try {
      String method = m.getName();
      if (method.equals("close")) {
        close();
        return null;
      }
      if (method.equals("isClosed")) return closed;
      if (method.equals("isValid")) return !closed && sql.isValid((int) args[0]);
      if (closed) throw new SQLException("Closed FileGDB connection");
      switch (method) {
        case "unwrap", "isWrapperFor":
          if (args[0] == FileGdbCatalog.class) {
            if (method.startsWith("is")) return true;
            return proxy(
                FileGdbCatalog.class,
                (obj, op, a) -> {
                  if (closed || failed) throw new SQLException("FileGDB session is unavailable");
                  try {
                    return switch (op.getName()) {
                      case "domains" -> store.catalog().domains();
                      case "relationships" -> store.catalog().relationships();
                      case "createDomain", "createRelationship" -> {
                        store.begin(false);
                        store.register(a[0]);
                        if (auto) finish(true);
                        yield null;
                      }
                      default -> call(this, op, a);
                    };
                  } catch (Exception e) {
                    failed = true;
                    if (auto)
                      try {
                        finish(false);
                      } catch (Exception ex) {
                        e.addSuppressed(ex);
                      }
                    throw new SQLException("FileGDB catalog operation failed", e);
                  }
                });
          }
          if (args[0] == FileGdbDriver.Statistics.class)
            return method.startsWith("is")
                ? true
                : new FileGdbDriver.Statistics(store.indexLookups, store.rowsRead);
          return wrapper(p, method, args);
        case "isReadOnly":
          return store.readOnly;
        case "setReadOnly":
          if (permanentReadOnly && !(boolean) args[0]) throw new SQLException("Read only");
          store.readOnly = (boolean) args[0];
          return null;
        case "getAutoCommit":
          return auto;
        case "setAutoCommit":
          if (!auto && (boolean) args[0]) finish(true);
          auto = (boolean) args[0];
          return null;
        case "commit", "rollback":
          if (args != null) throw new SQLFeatureNotSupportedException("Savepoints");
          if (auto) throw new SQLException("Auto-commit enabled");
          finish(method.equals("commit"));
          return null;
        case "abort":
          close();
          return null;
        case "prepareCall", "setSavepoint", "releaseSavepoint", "setSchema", "setCatalog":
          throw new SQLFeatureNotSupportedException(method);
        case "getMetaData":
          var meta = sql.getMetaData();
          return proxy(
              DatabaseMetaData.class,
              (obj, op, a) ->
                  switch (op.getName()) {
                    case "getConnection" -> connection;
                    case "getDatabaseProductName" -> "File Geodatabase";
                    case "getPrimaryKeys" -> FileGdbMetadata.keys(store, sql.getCatalog(), a, true);
                    case "getIndexInfo" -> FileGdbMetadata.keys(store, sql.getCatalog(), a, false);
                    case "getDriverVersion" -> "0.1";
                    case "getDriverMajorVersion" -> 0;
                    case "getDriverMinorVersion" -> 1;
                    case "getDriverName" -> "filegdb4j";
                    case "getDatabaseProductVersion" -> "FileGDB (format version unspecified)";
                    case "getDatabaseMajorVersion", "getDatabaseMinorVersion" -> 0;
                    case "isReadOnly" -> store.readOnly;
                    case "supportsTransactions",
                        "supportsDataDefinitionAndDataManipulationTransactions" ->
                        true;
                    case "supportsSavepoints",
                        "supportsAlterTableWithAddColumn",
                        "supportsAlterTableWithDropColumn",
                        "supportsStoredProcedures",
                        "supportsStoredFunctionsUsingCallSyntax",
                        "supportsMultipleResultSets",
                        "supportsDataManipulationTransactionsOnly",
                        "dataDefinitionCausesTransactionCommit",
                        "dataDefinitionIgnoredInTransactions",
                        "supportsNamedParameters",
                        "supportsSchemasInTableDefinitions",
                        "supportsCatalogsInTableDefinitions",
                        "supportsIntegrityEnhancementFacility",
                        "supportsANSI92FullSQL" ->
                        false;
                    case "getURL" -> FileGdbDriver.PREFIX + store.target;
                    case "unwrap", "isWrapperFor" -> wrapper(obj, op.getName(), a);
                    default -> call(meta, op, a);
                  });
        case "prepareStatement", "createStatement":
          boolean prepared = method.equals("prepareStatement");
          FileGdbSql text = prepared ? FileGdbSql.parse((String) args[0]) : null;
          if (prepared) args[0] = text.sql();
          var handler = new Execution(call(sql, m, args), text);
          return prepared
              ? proxy(PreparedStatement.class, handler)
              : proxy(Statement.class, handler);
        default:
          return call(sql, m, args);
      }
    } catch (IOException e) {
      throw new SQLException(e.getMessage(), e);
    }
  }

  private static ResultSet rows(ResultSet delegate, Statement statement) {
    return proxy(
        ResultSet.class,
        (p, m, args) ->
            switch (m.getName()) {
              case "getStatement" -> statement;
              case "unwrap", "isWrapperFor" -> wrapper(p, m.getName(), args);
              default -> call(delegate, m, args);
            });
  }

  private final class Execution implements InvocationHandler {
    final Object statement;
    final FileGdbSql prepared;

    Execution(Object statement, FileGdbSql prepared) {
      this.statement = statement;
      this.prepared = prepared;
    }

    public Object invoke(Object p, Method m, Object[] args) throws Throwable {
      String method = m.getName();
      if (method.equals("getConnection")) return connection;
      if (method.equals("unwrap") || method.equals("isWrapperFor")) return wrapper(p, method, args);
      if (method.equals("addBatch") && prepared == null)
        throw new SQLFeatureNotSupportedException("Use prepared batch");
      if (method.equals("cancel")) store.cancel(statement);
      if (!method.startsWith("execute")) {
        Object result = call(statement, m, args);
        return result instanceof ResultSet r ? rows(r, (Statement) p) : result;
      }
      if (prepared == null && (args == null || args.length == 0))
        throw new SQLFeatureNotSupportedException("Use prepared batch");
      String text = prepared != null ? prepared.sql() : (String) args[0];
      if (failed && !text.strip().equalsIgnoreCase("rollback"))
        throw new SQLException("Rollback required", "25000");
      try {
        if (prepared == null && method.equals("execute")) {
          String command = text.strip().replaceFirst(";\\s*$", "").toUpperCase(Locale.ROOT);
          if (command.equals("BEGIN")) {
            connection.setAutoCommit(false);
            return false;
          }
          if (command.equals("COMMIT")) {
            connection.commit();
            return false;
          }
          if (command.equals("ROLLBACK")) {
            connection.rollback();
            return false;
          }
        }
        FileGdbSql plan = prepared == null ? FileGdbSql.parse(text) : prepared;
        if (prepared == null) args[0] = plan.sql();
        store.executing(statement);
        if (plan.writes()) {
          store.begin(false);
          schemaChanged |= plan.changesSchema();
        }
        FileGdbEngine.ACTIVE.set(store);
        Object result = call(statement, m, args);
        store.refresh();
        if (auto && plan.writes()) finish(true);
        if (auto && !plan.writes()) store.invalidate();
        return result instanceof ResultSet r ? rows(r, (Statement) p) : result;
      } catch (Throwable e) {
        failed = true;
        if (auto) {
          try {
            finish(false);
          } catch (Exception cleanup) {
            e.addSuppressed(cleanup);
          }
        }
        if (e instanceof java.util.concurrent.CancellationException)
          throw new SQLException("FileGDB operation cancelled", "57014", e);
        if (e instanceof IOException) throw new SQLException(e.getMessage(), e);
        throw e;
      } finally {
        store.executing(null);
        FileGdbEngine.ACTIVE.remove();
      }
    }
  }
}
