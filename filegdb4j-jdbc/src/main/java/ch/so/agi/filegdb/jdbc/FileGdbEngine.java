package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.geometry.*;
import ch.so.agi.filegdb.index.AttributeIndex;
import ch.so.agi.filegdb.table.*;
import ch.so.agi.filegdb.write.*;
import java.io.*;
import java.util.*;
import org.h2.api.TableEngine;
import org.h2.command.Prepared;
import org.h2.command.ddl.CreateTableData;
import org.h2.command.query.AllColumnsForPlan;
import org.h2.engine.SessionLocal;
import org.h2.index.*;
import org.h2.message.DbException;
import org.h2.result.*;
import org.h2.table.*;
import org.h2.value.*;

/** H2 table factory used only by the FileGDB driver. No H2 row store is allocated. */
public final class FileGdbEngine implements TableEngine {
  static final ThreadLocal<Store> ACTIVE = new ThreadLocal<>();

  @Override
  public Table createTable(CreateTableData data) {
    try {
      Store store = Objects.requireNonNull(ACTIVE.get(), "Missing FileGDB connection");
      if (!store.loading) {
        var fields = new ArrayList<FileGdbField>();
        Column shape = null;
        for (var c : data.columns) {
          if (c.getComment() != null && c.getComment().startsWith("FILEGDB:")) {
            if (shape != null || c.getType().getValueType() != Value.VARBINARY)
              throw new IOException("Expected one binary geometry field");
            shape = c;
            continue;
          }
          if (c.getDefaultExpression() != null || c.isIdentity())
            throw new IOException("Unsupported default: " + c.getName());
          FileGdbField attribute = field(c);
          if (c.getComment() != null && c.getComment().startsWith("DOMAIN:"))
            attribute = attribute.withDomain(c.getComment().substring(7));
          fields.add(attribute);
        }
        if (shape == null) store.create(new TableDefinition(data.tableName, fields));
        else store.create(FeatureSchema.create(data.tableName, data.columns, fields, shape));
        var physical = store.reader(data.tableName);
        data.columns.add(
            0,
            new Column(
                physical.fields().get(physical.objectIdFieldIndex()).name(),
                TypeInfo.TYPE_INTEGER));
      }
      return new NativeTable(data, store);
    } catch (Exception e) {
      throw DbException.convert(e);
    }
  }

  static String sqlType(FileGdbField f) {
    return switch (f.type()) {
      case INT16 -> "SMALLINT";
      case INT32, OBJECTID -> "INTEGER";
      case INT64 -> "BIGINT";
      case FLOAT32 -> "REAL";
      case FLOAT64 -> "DOUBLE PRECISION";
      case DATE -> "DATE";
      case TIME -> "TIME(3)";
      case DATETIME -> "TIMESTAMP(3)";
      case DATETIME_WITH_OFFSET -> "TIMESTAMP(3) WITH TIME ZONE";
      case GEOMETRY, BINARY -> "VARBINARY";
      case GUID, GLOBALID, STRING, XML -> "VARCHAR";
      default -> throw new IllegalArgumentException("Unsupported column " + f.name());
    };
  }

  private static FileGdbField field(Column c) throws IOException {
    var type =
        switch (c.getType().getValueType()) {
          case Value.SMALLINT -> FileGdbFieldType.INT16;
          case Value.INTEGER -> FileGdbFieldType.INT32;
          case Value.BIGINT -> FileGdbFieldType.INT64;
          case Value.REAL -> FileGdbFieldType.FLOAT32;
          case Value.DOUBLE -> FileGdbFieldType.FLOAT64;
          case Value.VARCHAR -> FileGdbFieldType.STRING;
          case Value.VARBINARY -> FileGdbFieldType.BINARY;
          case Value.TIME -> FileGdbFieldType.TIME;
          case Value.DATE -> FileGdbFieldType.DATE;
          case Value.TIMESTAMP -> FileGdbFieldType.DATETIME;
          case Value.TIMESTAMP_TZ -> FileGdbFieldType.DATETIME_WITH_OFFSET;
          default -> throw new IOException("Unsupported FileGDB column " + c);
        };
    int width = type == FileGdbFieldType.STRING ? Math.toIntExact(c.getType().getPrecision()) : 0;
    return new FileGdbField(
        c.getName(),
        "",
        type,
        c.isNullable(),
        false,
        true,
        width,
        type == FileGdbFieldType.DATETIME,
        null);
  }
}

final class NativeTable extends TableBase {
  private final Store store;
  private final ArrayList<Index> indexes = new ArrayList<>();
  private final int oid, geometry, directions;
  private final GeometryFieldDefinition definition;
  private final List<FileGdbField> fields;

  NativeTable(CreateTableData data, Store store) throws IOException {
    super(data);
    this.store = store;
    var table = store.reader(getName());
    fields = table.fields();
    oid = table.objectIdFieldIndex();
    geometry = table.geomFieldIndex();
    definition = geometry < 0 ? null : table.geomField().geometry();
    if (oid < 0 || fields.size() != getColumns().length)
      throw new IOException("Invalid table " + getName());
    int marker = -1;
    if (definition != null
        && definition.alias() != null
        && definition.alias().startsWith("FILEGDB:")
        && definition.alias().endsWith(":rings")) {
      for (int i = 0; i < fields.size(); i++) {
        var f = fields.get(i);
        if (f.type() == FileGdbFieldType.BINARY && FeatureSchema.RING_ALIAS.equals(f.alias())) {
          if (marker >= 0) throw new IOException("Ambiguous ring directions in " + getName());
          marker = i;
        }
      }
      if (marker < 0) throw new IOException("Missing ring directions in " + getName());
    }
    directions = marker;
    indexes.add(new Access(this, null, -1));
    indexes.add(new Access(this, null, oid));
    for (var ix : AttributeIndex.read(table)) {
      for (int i = 0; i < fields.size(); i++)
        if (fields.get(i).name().equalsIgnoreCase(ix.field())) indexes.add(new Access(this, ix, i));
    }
  }

  private Object[] attributes(Row row) throws IOException {
    var values = new ArrayList<Object>();
    for (int i = 0; i < fields.size(); i++) {
      if (i == oid || i == geometry) continue;
      var v = row.getValue(i);
      Object value =
          v == ValueNull.INSTANCE
              ? null
              : ValueToObjectConverter.valueToDefaultObject(v, null, false);
      if (value instanceof String s
          && fields.get(i).maxWidth() > 0
          && s.length() > fields.get(i).maxWidth())
        throw DbException.getInvalidValueException(fields.get(i).name(), s);
      var domain = fields.get(i).domain();
      if (domain != null && !domain.isBlank() && value != null) {
        var definition =
            store
                .catalog()
                .domain(domain)
                .orElseThrow(() -> new IOException("Missing domain " + domain));
        if (!ch.so.agi.filegdb.catalog.DomainValues.contains(definition, value.toString()))
          throw new IOException("Invalid domain value for " + fields.get(i).name());
      }
      values.add(value);
    }
    return values.toArray();
  }

  private void write(Row old, Row row) {
    try {
      long id = old == null ? 0 : old.getKey();
      if (row != null
          && (old == null
              ? row.getValue(oid) != ValueNull.INSTANCE
              : row.getValue(oid) == ValueNull.INSTANCE || row.getValue(oid).getLong() != id))
        throw new IOException("OBJECTID is generated and immutable");
      if (geometry < 0) {
        var w = store.rows(getName());
        if (row == null) w.deleteRow(id);
        else if (old == null) id = w.write(attributes(row));
        else w.updateRow(id, attributes(row));
      } else {
        var w = store.features(getName());
        var codec = new ShapeBinary(definition);
        var shape =
            row == null || row.getValue(geometry) == ValueNull.INSTANCE
                ? null
                : codec.decode(row.getValue(geometry).getBytes());
        if (row != null && directions >= 0)
          row.setValue(
              directions,
              shape instanceof FileGdbPolygon polygon
                  ? ValueVarbinary.getNoCopy(codec.ringDirections(polygon.parts().size()))
                  : ValueNull.INSTANCE);
        if (row == null) w.deleteRow(id);
        else if (old == null) id = w.write(attributes(row), shape);
        else w.updateRow(id, attributes(row), shape);
      }
      if (row != null) {
        row.setKey(id);
        row.setValue(oid, ValueInteger.get(Math.toIntExact(id)));
      }
      store.modified(getName(), id, old, row);
      getDatabase().getNextModificationDataId();
    } catch (Exception e) {
      throw DbException.convert(e);
    }
  }

  @Override
  public void updateRows(Prepared command, SessionLocal session, LocalResult changes) {
    while (changes.next()) {
      command.checkCanceled();
      Row old = changes.currentRowForTable();
      if (!changes.next()) throw DbException.getInternalError();
      write(old, changes.currentRowForTable());
    }
  }

  @Override
  public void updateRow(SessionLocal s, Row a, Row b) {
    write(a, b);
  }

  @Override
  public void addRow(SessionLocal s, Row r) {
    write(null, r);
  }

  @Override
  public void removeRow(SessionLocal s, Row r) {
    write(r, null);
  }

  @Override
  public Index addIndex(
      SessionLocal s,
      String name,
      int id,
      IndexColumn[] cols,
      int unique,
      IndexType type,
      boolean create,
      String comment) {
    if (unique != 0 || cols.length != 1 || cols[0].sortType != 0)
      throw DbException.getUnsupportedException("Only ordinary single-column indexes");
    var column = cols[0].column.getColumnId();
    var ix = new AttributeIndex(name, fields.get(column).name(), fields.get(column).type());
    try {
      store.index(getName(), ix);
    } catch (IOException e) {
      throw DbException.convert(e);
    }
    var index = new Access(this, ix, column);
    indexes.add(index);
    return index;
  }

  @Override
  public long truncate(SessionLocal s) {
    throw DbException.getUnsupportedException("TRUNCATE");
  }

  @Override
  public void close(SessionLocal s) {}

  @Override
  public void checkSupportAlter() {
    throw DbException.getUnsupportedException("ALTER");
  }

  @Override
  public TableType getTableType() {
    return TableType.TABLE;
  }

  @Override
  public Index getScanIndex(SessionLocal s) {
    return indexes.getFirst();
  }

  @Override
  public ArrayList<Index> getIndexes() {
    return indexes;
  }

  @Override
  public long getMaxDataModificationId() {
    return Long.MAX_VALUE;
  }

  @Override
  public boolean isDeterministic() {
    return false;
  }

  @Override
  public boolean canGetRowCount(SessionLocal s) {
    return false;
  }

  @Override
  public boolean canDrop() {
    return FileGdbEngine.ACTIVE.get() == store;
  }

  @Override
  public void removeChildrenAndResources(SessionLocal s) {
    if (!canDrop()) throw DbException.getUnsupportedException("DROP");
    try {
      store.drop(getName());
    } catch (IOException e) {
      throw DbException.convert(e);
    }
    indexes.clear();
    super.removeChildrenAndResources(s);
  }

  @Override
  public long getRowCount(SessionLocal s) {
    return getRowCountApproximation(s);
  }

  @Override
  public long getRowCountApproximation(SessionLocal s) {
    try {
      return store.reader(getName()).rowCount();
    } catch (IOException e) {
      throw DbException.convert(e);
    }
  }

  private class Access extends Index {
    final int column;
    final AttributeIndex ix;

    Access(NativeTable table, AttributeIndex ix, int column) {
      super(
          table,
          0,
          column < 0 ? "GDB_SCAN" : ix == null ? "GDB_OBJECTID" : ix.name(),
          column < 0
              ? IndexColumn.wrap(table.getColumns())
              : IndexColumn.wrap(new Column[] {table.getColumns()[column]}),
          0,
          column < 0 ? IndexType.createScan(false) : IndexType.createNonUnique(false));
      this.column = column;
      this.ix = ix;
    }

    private Object key(SearchRow row) {
      if (row == null
          || column < 0
          || row.getValue(column) == null
          || row.getValue(column) == ValueNull.INSTANCE) return null;
      Value value = row.getValue(column);
      return ix != null && ix.type() == FileGdbFieldType.STRING
          ? value.getString()
          : value.getLong();
    }

    @Override
    public Cursor find(SessionLocal session, SearchRow first, SearchRow last, boolean reverse) {
      try {
        String name = NativeTable.this.getName();
        var table = store.reader(name);
        Object lo = key(first), hi = key(last);
        boolean text = ix != null && ix.type() == FileGdbFieldType.STRING;
        boolean indexed =
            ix != null
                && !store.changed(name)
                && (lo != null || hi != null)
                && (!text || lo != null && lo.equals(hi));
        boolean pending = ix != null && !text && store.changed(name) && lo != null && lo.equals(hi);
        Iterator<Long> candidates =
            indexed
                ? ix.lookup(table.path(), lo, hi).iterator()
                : pending ? store.matching(name, ix, column, (long) lo) : null;
        if (candidates != null) store.indexLookups++;
        long start = column == oid && lo != null ? Math.max(1, (long) lo) : 1;
        long stop =
            column == oid && hi != null
                ? Math.min(table.totalRecordCount(), (long) hi)
                : table.totalRecordCount();
        return new Cursor() {
          long next = start;
          Row current;

          public boolean next() {
            try {
              while (candidates != null ? candidates.hasNext() : next <= stop) {
                long id = candidates == null ? next++ : candidates.next();
                store.rowsRead++;
                var r = table.read(id);
                if (r == null) continue;
                current = getTemplateRow();
                current.setKey(id);
                for (int i = 0; i < fields.size(); i++) {
                  Object v = i == oid ? Math.toIntExact(id) : r.get(i);
                  if (v instanceof FileGdbGeometry g)
                    v =
                        new ShapeBinary(definition)
                            .encode(g, directions < 0 ? null : (byte[]) r.get(directions));
                  if (v instanceof UUID) v = v.toString();
                  // FileGDB encodes local dates as fractional days. Round off binary noise
                  // at the JDBC column scale without truncating other field types.
                  var value =
                      v == null
                          ? ValueNull.INSTANCE
                          : ValueToObjectConverter.objectToValue(session, v, Value.UNKNOWN);
                  var target = NativeTable.this.getColumns()[i].getType();
                  current.setValue(
                      i,
                      switch (fields.get(i).type()) {
                        case TIME, DATETIME, DATETIME_WITH_OFFSET -> value.castTo(target, session);
                        default -> value.convertTo(target, session);
                      });
                }
                return true;
              }
              current = null;
              return false;
            } catch (IOException e) {
              throw DbException.convert(e);
            }
          }

          public boolean previous() {
            throw DbException.getUnsupportedException("reverse");
          }

          public Row get() {
            return current;
          }

          public SearchRow getSearchRow() {
            return current;
          }
        };
      } catch (IOException e) {
        throw DbException.convert(e);
      }
    }

    @Override
    public double getCost(
        SessionLocal s,
        int[] masks,
        TableFilter[] filters,
        int pos,
        SortOrder order,
        AllColumnsForPlan all) {
      if (column < 0) return 1000 + getRowCountApproximation(s);
      return masks != null && masks[column] != 0 ? (column == oid ? 1 : 5) : Double.MAX_VALUE;
    }

    // An ATX only selects candidates. Dirty tables and text ranges use an unordered scan.
    @Override
    public String getCreateSQL() {
      return null;
    }

    @Override
    public boolean isFindUsingFullTableScan() {
      return column < 0;
    }

    @Override
    public long getRowCount(SessionLocal s) {
      return NativeTable.this.getRowCount(s);
    }

    @Override
    public long getRowCountApproximation(SessionLocal s) {
      return getRowCount(s);
    }

    @Override
    public boolean needRebuild() {
      return false;
    }

    @Override
    public void close(SessionLocal s) {}

    @Override
    public void remove(SessionLocal s) {
      throw DbException.getUnsupportedException("DROP INDEX");
    }

    @Override
    public void truncate(SessionLocal s) {
      throw DbException.getUnsupportedException("TRUNCATE");
    }

    @Override
    public void remove(SessionLocal s, Row r) {
      throw DbException.getInternalError();
    }

    @Override
    public void add(SessionLocal s, Row r) {
      throw DbException.getInternalError();
    }
  }
}
