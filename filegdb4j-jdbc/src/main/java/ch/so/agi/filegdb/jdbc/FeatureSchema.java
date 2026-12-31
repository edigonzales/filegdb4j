package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.catalog.CrsDefinition;
import ch.so.agi.filegdb.geometry.*;
import ch.so.agi.filegdb.table.FileGdbField;
import ch.so.agi.filegdb.write.FeatureClassDefinition;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.h2.table.Column;
import org.h2.value.TypeInfo;

/** SQL column comment specifying geometry family, EPSG code, dimension and storage options. */
final class FeatureSchema {
  static final String RING_ALIAS = "filegdb4j:WKB:ring-directions:v1";
  private static Map<Integer, String> extraCrs;

  // Keep the small original definitions byte-compatible. Load the wider catalogue only on demand.
  private static synchronized String definition(int epsg) throws IOException {
    try (var resource = FeatureSchema.class.getResourceAsStream(epsg + ".wkt")) {
      if (resource != null)
        return new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
    }
    if (extraCrs == null) {
      var codes = new HashMap<Integer, String>();
      try (var resource = FeatureSchema.class.getResourceAsStream("epsg.tsv")) {
        if (resource == null) throw new IOException("Missing CRS catalogue");
        var reader = new BufferedReader(new InputStreamReader(resource, StandardCharsets.UTF_8));
        for (String line; (line = reader.readLine()) != null; ) {
          int tab = line.indexOf('\t');
          codes.put(Integer.parseInt(line.substring(0, tab)), line.substring(tab + 1));
        }
      }
      extraCrs = Map.copyOf(codes);
    }
    String wkt = extraCrs.get(epsg);
    if (wkt == null) throw new IOException("Missing WKT for EPSG:" + epsg);
    return wkt;
  }

  private static boolean hasColumn(List<Column> columns, String name) {
    return columns.stream().anyMatch(c -> c.getName().equalsIgnoreCase(name));
  }

  private static String measure(List<Column> columns, List<FileGdbField> fields, String name) {
    while (true) {
      String candidate = name;
      if (columns.stream().noneMatch(c -> c.getName().equalsIgnoreCase(candidate))) break;
      name += "_";
    }
    columns.add(new Column(name, TypeInfo.TYPE_DOUBLE));
    fields.add(FileGdbField.real(name).asNullable().notEditable());
    return name;
  }

  static FeatureClassDefinition create(
      String name, List<Column> columns, List<FileGdbField> fields, Column shape)
      throws IOException {
    String[] spec = shape.getComment().split(":");
    boolean keepRings = spec.length == 7 && spec[6].equals("rings");
    if ((!keepRings && spec.length != 6) || !(spec[3].equals("2") || spec[3].equals("3")))
      throw new IOException("Expected FILEGDB:type:epsg:dimensions:measurements:spatialIndex");
    int epsg = Integer.parseInt(spec[2]);
    String wkt = definition(epsg);
    GeometryKind kind =
        switch (spec[1]) {
          case "POINT" -> GeometryKind.POINT;
          case "MULTIPOINT" -> GeometryKind.MULTIPOINT;
          case "LINESTRING", "MULTILINESTRING", "COMPOUNDCURVE", "MULTICURVE" -> GeometryKind.LINE;
          case "POLYGON", "MULTIPOLYGON", "CURVEPOLYGON", "MULTISURFACE" -> GeometryKind.POLYGON;
          default -> throw new IOException("Unsupported geometry type " + spec[1]);
        };
    String length = "", area = "";
    if (Boolean.parseBoolean(spec[4])) {
      if (kind == GeometryKind.LINE || kind == GeometryKind.POLYGON)
        length = measure(columns, fields, "Shape_Length");
      if (kind == GeometryKind.POLYGON) area = measure(columns, fields, "Shape_Area");
    }
    if (keepRings) {
      if (kind != GeometryKind.POLYGON) throw new IOException("Ring directions require polygons");
      String marker = "T_RingOrder";
      while (hasColumn(columns, marker)) marker += "_";
      columns.add(new Column(marker, TypeInfo.TYPE_VARBINARY));
      fields.add(FileGdbField.binary(marker).asNullable().withAlias(RING_ALIAS));
    }
    columns.remove(shape);
    columns.add(shape);
    boolean geographic = wkt.startsWith("GEOGCS");
    var precision =
        geographic
            ? new CoordinatePrecision(-400, -400, 1e10, 1e-8, -1e5, 1e4, .001, -1e5, 1e4, .001)
            : new CoordinatePrecision(-1e7, -1e7, 1e6, 0.001, -1e5, 1e6, .001, -1e5, 1e4, .001);
    var definition =
        new GeometryFieldDefinition(
            shape.getName(),
            shape.getComment(),
            shape.isNullable(),
            wkt,
            kind,
            spec[3].equals("3"),
            false,
            precision,
            null,
            List.of());
    return new FeatureClassDefinition(
        name,
        "",
        fields,
        definition,
        new CrsDefinition(epsg, epsg, wkt),
        Boolean.parseBoolean(spec[5]),
        length,
        area);
  }
}
