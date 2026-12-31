package ch.so.agi.filegdb.jdbc;

import java.io.IOException;
import java.sql.*;
import org.h2.tools.SimpleResultSet;

/** The physical row identifier and ATX files are not H2 constraints. */
final class FileGdbMetadata {
  private FileGdbMetadata() {}

  static ResultSet keys(Store store, String catalog, Object[] args, boolean primary)
      throws SQLException {
    var out = new SimpleResultSet();
    for (String name : new String[] {"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME"})
      out.addColumn(name, Types.VARCHAR, 256, 0);
    if (primary) {
      out.addColumn("COLUMN_NAME", Types.VARCHAR, 256, 0);
      out.addColumn("KEY_SEQ", Types.SMALLINT, 5, 0);
      out.addColumn("PK_NAME", Types.VARCHAR, 256, 0);
    } else {
      out.addColumn("NON_UNIQUE", Types.BOOLEAN, 1, 0);
      out.addColumn("INDEX_QUALIFIER", Types.VARCHAR, 256, 0);
      out.addColumn("INDEX_NAME", Types.VARCHAR, 256, 0);
      out.addColumn("TYPE", Types.SMALLINT, 5, 0);
      out.addColumn("ORDINAL_POSITION", Types.SMALLINT, 5, 0);
      out.addColumn("COLUMN_NAME", Types.VARCHAR, 256, 0);
      out.addColumn("ASC_OR_DESC", Types.VARCHAR, 1, 0);
      out.addColumn("CARDINALITY", Types.BIGINT, 19, 0);
      out.addColumn("PAGES", Types.BIGINT, 19, 0);
      out.addColumn("FILTER_CONDITION", Types.VARCHAR, 256, 0);
    }
    if (args[0] != null && !args[0].equals(catalog) || args[1] != null && !args[1].equals("PUBLIC"))
      return out;
    try {
      var dataset = store.catalog().dataset((String) args[2]);
      if (dataset.isEmpty()) return out;
      String name = dataset.get().name();
      try (var t = store.catalog().table(name)) {
        var oid = t.fields().get(t.objectIdFieldIndex()).name();
        if (primary) out.addRow(catalog, "PUBLIC", name, oid, (short) 1, "FDO_" + oid);
        else {
          out.addRow(
              catalog,
              "PUBLIC",
              name,
              false,
              null,
              "FDO_" + oid,
              DatabaseMetaData.tableIndexOther,
              (short) 1,
              oid,
              "A",
              t.rowCount(),
              null,
              null);
          if (!(Boolean) args[3])
            for (var index : store.indexes(t)) {
              out.addRow(
                  catalog,
                  "PUBLIC",
                  name,
                  true,
                  null,
                  index.name(),
                  DatabaseMetaData.tableIndexOther,
                  (short) 1,
                  index.field(),
                  "A",
                  null,
                  null,
                  null);
            }
        }
      }
    } catch (IOException e) {
      throw new SQLException("Cannot inspect FileGDB metadata", e);
    }
    return out;
  }
}
