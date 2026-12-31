package ch.so.agi.filegdb.write;

import static ch.so.agi.filegdb.write.CatalogDefinitions.*;

import ch.so.agi.filegdb.GdbException;
import ch.so.agi.filegdb.WriterLock;
import ch.so.agi.filegdb.catalog.Dataset;
import ch.so.agi.filegdb.index.AttributeIndex;
import ch.so.agi.filegdb.table.FileGdbTable;
import ch.so.agi.filegdb.geometry.CoordinatePrecision;
import ch.so.agi.filegdb.geometry.GeometryFieldDefinition;
import ch.so.agi.filegdb.geometry.GeometryKind;
import ch.so.agi.filegdb.io.GdbPaths;
import ch.so.agi.filegdb.table.FileGdbField;
import ch.so.agi.filegdb.table.FileGdbGeomField;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Creates a new file geodatabase with its system tables.
 *
 * <p>Ported from GDAL OpenFileGDB ({@code ogropenfilegdbdatasource_write.cpp}). The system catalog,
 * GDB_Items, GDB_ItemTypes, GDB_ItemRelationships and GDB_ItemRelationshipTypes tables are written
 * like the FileGDB SDK does.
 */
public final class GdbCreator implements AutoCloseable {

  private static final String WGS84_WKT =
      "GEOGCS[\"GCS_WGS_1984\",DATUM[\"D_WGS_1984\",SPHEROID[\"WGS_1984\",6378137.0,"
          + "298.257223563]],PRIMEM[\"Greenwich\",0.0],UNIT[\"Degree\",0.0174532925199433]]";

  private static final String WORKSPACE_XML =
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
          + "<DEWorkspace xmlns:typens=\"http://www.esri.com/schemas/ArcGIS/10.3\" "
          + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
          + "xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" "
          + "xsi:type=\"typens:DEWorkspace\">\n"
          + "  <CatalogPath>\\</CatalogPath>\n"
          + "  <Name/>\n"
          + "  <ChildrenExpanded>false</ChildrenExpanded>\n"
          + "  <WorkspaceType>esriLocalDatabaseWorkspace</WorkspaceType>\n"
          + "  <WorkspaceFactoryProgID/>\n"
          + "  <ConnectionString/>\n"
          + "  <ConnectionInfo xsi:nil=\"true\"/>\n"
          + "  <Domains xsi:type=\"typens:ArrayOfDomain\"/>\n"
          + "  <MajorVersion>3</MajorVersion>\n"
          + "  <MinorVersion>0</MinorVersion>\n"
          + "  <BugfixVersion>0</BugfixVersion>\n"
          + "</DEWorkspace>";

  private final Path directory;
  private TableFileWriter systemCatalog;
  private TableFileWriter spatialRefs;
  private TableFileWriter items;
  private TableFileWriter itemRelationships;
  private TableFileWriter dbtune;
  private TableFileWriter itemTypes;
  private TableFileWriter itemRelationshipTypes;
  private final String rootGuid;
  private final String workspaceGuid;
  private final Set<String> spatialRefTexts = new HashSet<>();
  private final java.util.Map<String, String> datasetUuids =
      new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final java.util.Map<String, ch.so.agi.filegdb.catalog.Domain> domains =
      new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final java.util.Map<String, String> domainUuids =
      new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final java.util.Map<String, List<FileGdbField>> datasetFields =
      new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final Set<String> names = new HashSet<>();
  private int nextTableNumber;

  private Runnable cancellation = () -> {};
  private final java.util.List<TableFileWriter> datasetWriters = new java.util.ArrayList<>();
  private record IndexedWriter(Dataset dataset, TableFileWriter writer, List<AttributeIndex> indexes) {}
  private final List<IndexedWriter> indexedWriters = new java.util.ArrayList<>();
  private final Set<String> appended = new HashSet<>();
  private ch.so.agi.filegdb.catalog.GdbCatalog existingCatalog;

  public static GdbCreator openExisting(Path directory, Runnable cancellation) throws IOException {
    return locked(directory, java.util.Objects.requireNonNull(cancellation), false);
  }

  private final WriterLock ownership;

  private static GdbCreator locked(Path directory, Runnable cancellation, boolean create)
      throws IOException {
    var lock = create ? WriterLock.forCreation(directory) : WriterLock.direct(directory, cancellation);
    try {
      return create ? new GdbCreator(directory, lock) : new GdbCreator(directory, cancellation, lock);
    } catch (IOException | RuntimeException e) {
      lock.close();
      throw e;
    }
  }

  private GdbCreator(Path directory, Runnable cancellation, WriterLock ownership) throws IOException {
    this.ownership = ownership;
    this.directory = directory;
    this.cancellation = cancellation;
    existingCatalog = ch.so.agi.filegdb.catalog.GdbCatalog.open(directory);
    rootGuid =
        existingCatalog.items().stream()
            .filter(
                i ->
                    i.type()
                            .replace("{", "")
                            .replace("}", "")
                            .equalsIgnoreCase(FOLDER_TYPE_UUID.substring(1, 37))
                        && "\\".equals(i.path()))
            .map(i -> i.uuid().toString())
            .findFirst()
            .orElseThrow(() -> new IOException("FileGDB root folder is missing"));
    workspaceGuid =
        existingCatalog.items().stream()
            .filter(
                i ->
                    i.type()
                        .replace("{", "")
                        .replace("}", "")
                        .equalsIgnoreCase(WORKSPACE_TYPE_UUID.substring(1, 37)))
            .map(i -> i.uuid().toString())
            .findFirst()
            .orElse("");
    // The row count includes deleted slots. Never reuse a dropped table number.
    try (var catalog = ch.so.agi.filegdb.table.FileGdbTableFile.open(GdbPaths.tableFile(directory, 1))) {
      nextTableNumber = Math.toIntExact(catalog.totalRecordCount() + 1);
    }
    for (ch.so.agi.filegdb.catalog.GdbItem item : existingCatalog.items()) {
      if (item.name() != null && !item.name().isEmpty())
        names.add(item.name().toLowerCase(Locale.ROOT));
      if (item.tableNumber() > 0) datasetUuids.put(item.name(), item.uuid().toString());
      ch.so.agi.filegdb.catalog.Domain domain =
          ch.so.agi.filegdb.catalog.DefinitionXml.domain(item.definition());
      if (domain != null) {
        domains.put(domain.name(), domain);
        domainUuids.put(domain.name(), item.uuid().toString());
      }
    }
  }

  // Opening for append acquires writable channels and therefore copies both table files.
  private TableFileWriter openSystem(int number) throws IOException {
    cancellation.run();
    var writer =
        TableFileWriter.append(
            ownership, GdbPaths.tableFile(directory, number), false, java.util.Map.of(), cancellation);
    writer.setCancellation(cancellation);
    return writer;
  }

  private TableFileWriter systemCatalog() throws IOException {
    if (systemCatalog == null) systemCatalog = openSystem(1);
    return systemCatalog;
  }

  private TableFileWriter spatialRefs() throws IOException {
    if (spatialRefs == null) spatialRefs = openSystem(3);
    return spatialRefs;
  }

  private TableFileWriter items() throws IOException {
    if (items == null) items = openSystem(4);
    return items;
  }

  private TableFileWriter itemRelationships() throws IOException {
    if (itemRelationships == null) itemRelationships = openSystem(6);
    return itemRelationships;
  }

  public GdbFeatureWriter appendFeatures(String name, boolean createSpatialIndex)
      throws IOException {
    ch.so.agi.filegdb.catalog.Dataset dataset = requireAppendable(name, true);
    TableFileWriter writer = appendDataset(dataset, createSpatialIndex);
    return new GdbFeatureWriter(dataset.name(), writer);
  }

  public GdbTableWriter appendRows(String name) throws IOException {
    ch.so.agi.filegdb.catalog.Dataset dataset = requireAppendable(name, false);
    return new GdbTableWriter(dataset.name(), appendDataset(dataset, false));
  }

  private TableFileWriter appendDataset(ch.so.agi.filegdb.catalog.Dataset dataset, boolean index)
      throws IOException {
    if (appended.contains(dataset.name()))
      throw new IOException("Dataset already opened for append: " + dataset.name());
    var indexes = checkAppend(existingCatalog, dataset, cancellation);
    java.nio.file.Path indexPath = ch.so.agi.filegdb.index.SpatialIndex.path(dataset.tableFile());
    if (Files.exists(indexPath))
      try (ch.so.agi.filegdb.table.FileGdbTableFile source =
          ch.so.agi.filegdb.table.FileGdbTableFile.open(dataset.tableFile())) {
        ch.so.agi.filegdb.index.SpatialIndex.validate(
            indexPath, source.geomField().geometry().spatialIndexGridResolution(), cancellation);
      }
    TableFileWriter writer =
        TableFileWriter.append(
            ownership,
            dataset.tableFile(),
            index,
            ch.so.agi.filegdb.catalog.DefinitionXml.fieldInfo(dataset.definition()),
            cancellation);
    writer.setCancellation(cancellation);
    writer.measurements(
        ch.so.agi.filegdb.catalog.DefinitionXml.measurementField(dataset.definition(), false),
        ch.so.agi.filegdb.catalog.DefinitionXml.measurementField(dataset.definition(), true));
    if (!indexes.isEmpty()) indexedWriters.add(new IndexedWriter(dataset, writer, indexes));
    appended.add(dataset.name());
    datasetWriters.add(writer);
    return writer;
  }

  private ch.so.agi.filegdb.catalog.Dataset requireAppendable(String name, boolean geometry)
      throws IOException {
    if (closed) throw new IllegalStateException("File geodatabase is closed");
    if (existingCatalog == null) throw new IOException("Append requires an edit session");
    ch.so.agi.filegdb.catalog.Dataset dataset =
        existingCatalog.datasets().stream()
            .filter(d -> d.name().equalsIgnoreCase(name))
            .findFirst()
            .orElseThrow(() -> new IOException("Dataset does not exist: " + name));
    if (dataset.isFeatureClass() != geometry) throw new IOException("Wrong dataset kind: " + name);
    return dataset;
  }

  /** Checks unsupported editing semantics before any dataset changes. */
  public static void checkAppendSupport(
      ch.so.agi.filegdb.catalog.GdbCatalog catalog,
      ch.so.agi.filegdb.catalog.Dataset dataset,
      Runnable cancellation)
      throws IOException {
    checkAppend(catalog, dataset, cancellation);
  }

  private static List<AttributeIndex> checkAppend(
      ch.so.agi.filegdb.catalog.GdbCatalog catalog, Dataset dataset, Runnable cancellation)
      throws IOException {
    cancellation.run();
    String unsupported =
        ch.so.agi.filegdb.catalog.DefinitionXml.unsupportedEditingReason(dataset.definition());
    if (unsupported != null)
      throw new IOException("Unsupported editing rules in " + dataset.name() + ": " + unsupported);
    try (ch.so.agi.filegdb.table.FileGdbTableFile table =
        ch.so.agi.filegdb.table.FileGdbTableFile.open(dataset.tableFile())) {
      String length = ch.so.agi.filegdb.catalog.DefinitionXml.measurementField(dataset.definition(), false);
      String area = ch.so.agi.filegdb.catalog.DefinitionXml.measurementField(dataset.definition(), true);
      for (ch.so.agi.filegdb.table.FileGdbField field : table.fields()) {
        if (field.name().equalsIgnoreCase(length) || field.name().equalsIgnoreCase(area)) {
          if (table.geomField() == null || field.type() != ch.so.agi.filegdb.table.FileGdbFieldType.FLOAT64)
            throw new IOException("Invalid measurement field " + field.name());
          continue;
        }
        if (field.type() == ch.so.agi.filegdb.table.FileGdbFieldType.GLOBALID
            || (!field.editable()
                && field.type() != ch.so.agi.filegdb.table.FileGdbFieldType.OBJECTID
                && field.type() != ch.so.agi.filegdb.table.FileGdbFieldType.GEOMETRY))
          throw new IOException(
              "Unsupported automatic field: " + dataset.name() + "." + field.name());
      }
    }
    for (ch.so.agi.filegdb.catalog.RelationshipClass relationship : catalog.relationships()) {
      // attributed n:m relationships are supported when appending rows: their mapping table is an
      // ordinary table of the geodatabase. Attachment and composite relationships imply editing
      // rules that are not maintained by the append writer.
      if ((relationship.originClassName().equalsIgnoreCase(dataset.name())
              || relationship.destinationClassName().equalsIgnoreCase(dataset.name()))
          && (relationship.attachment() || relationship.composite()))
        throw new IOException("Unsupported complex relationship: " + relationship.name());
    }
    try (var table = new FileGdbTable(dataset)) {
      return AttributeIndex.forEdit(table, cancellation);
    }
  }

  private static void rejectAttributeIndexes(Path table) throws IOException {
    String prefix =
        table.getFileName().toString().replace(".gdbtable", ".").toLowerCase(Locale.ROOT);
    try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(table.getParent())) {
      if (files.anyMatch(
          p ->
              p.getFileName().toString().toLowerCase(Locale.ROOT).startsWith(prefix)
                  && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".atx")))
        throw new IOException(
            "Attribute indexes are unsupported for editing: " + table.getFileName());
    }
  }

  /**
   * Drops one standalone dataset from a private edit workspace. Rejects linked objects and
   * unknown sidecars before removing the catalog rows. Always discard the edit on failure.
   */
  public void dropStandalone(String name) throws IOException {
    if (existingCatalog == null || closed || !datasetWriters.isEmpty())
      throw new IOException("Drop requires a fresh private edit");
    checkCatalogWritable();
    ch.so.agi.filegdb.catalog.Dataset dataset = existingCatalog.dataset(name)
        .orElseThrow(() -> new IOException("Missing dataset " + name));
    if (dataset.tableNumber() <= 8
        || ch.so.agi.filegdb.catalog.DefinitionXml.unsupportedEditingReason(dataset.definition()) != null)
      throw new IOException("Unsupported drop " + name);
    java.util.UUID uuid = existingCatalog.items().stream()
        .filter(i -> i.tableNumber() == dataset.tableNumber() && dataset.name().equals(i.name()))
        .findFirst().orElseThrow(() -> new IOException("Missing catalog item")).uuid();
    long object = 0, link = 0;
    try (ch.so.agi.filegdb.table.FileGdbTableFile source =
        ch.so.agi.filegdb.table.FileGdbTableFile.open(GdbPaths.tableFile(directory, 4))) {
      for (long i = 0; i < source.totalRecordCount(); i++) {
        Object[] row = source.readRow(i);
        if (row != null && uuid.equals(row[1])) object = i + 1;
      }
    }
    try (ch.so.agi.filegdb.table.FileGdbTableFile source =
        ch.so.agi.filegdb.table.FileGdbTableFile.open(GdbPaths.tableFile(directory, 6))) {
      for (long i = 0; i < source.totalRecordCount(); i++) {
        Object[] row = source.readRow(i);
        if (row == null || (!uuid.equals(row[2]) && !uuid.equals(row[3]))) continue;
        if (link != 0 || !uuid.equals(row[3]) || !rootGuid.equalsIgnoreCase(String.valueOf(row[2]))
            || !DATASET_IN_FOLDER_UUID.equalsIgnoreCase("{" + row[4] + "}"))
          throw new IOException("Dataset has dependent items: " + name);
        link = i + 1;
      }
    }
    if (object == 0 || link == 0) throw new IOException("Missing catalog records for " + name);
    String prefix = GdbPaths.tableFileName(dataset.tableNumber()).replace(".gdbtable", ".");
    java.util.List<Path> remove = new java.util.ArrayList<>();
    try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(directory, prefix + "*")) {
      for (Path file : files) {
        String suffix = file.getFileName().toString().substring(prefix.length());
        if (!suffix.matches("gdbtable|gdbtablx|spx|gdbindexes|[a-zA-Z0-9_]+[.]atx")
            || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
          throw new IOException("Unknown dataset component " + suffix);
        remove.add(file);
      }
    }
    itemRelationships().deleteRow(link);
    items().deleteRow(object);
    systemCatalog().deleteRow(dataset.tableNumber());
    for (Path file : remove) Files.delete(file);
  }

  private void checkCatalogWritable() throws IOException {
    for (int number : new int[] {1, 3, 4, 6})
      rejectAttributeIndexes(directory.resolve(GdbPaths.tableFileName(number)));
    cancellation.run();
  }

  private void checkName(String name) {
    if (name == null
        || !name.matches("[\\p{L}_][\\p{L}\\p{N}_]*")
        || name.length() > 160
        || name.toUpperCase(Locale.ROOT).startsWith("GDB_"))
      throw new IllegalArgumentException("Invalid catalog name: " + name);
    if (names.contains(name.toLowerCase(Locale.ROOT)))
      throw new IllegalArgumentException("Duplicate catalog name: " + name);
  }

  private void checkFields(List<FileGdbField> fields, String geometryName) {
    Set<String> used = new HashSet<>();
    if (geometryName != null) {
      if (!geometryName.matches("[\\p{L}_][\\p{L}\\p{N}_]*")
          || geometryName.length() > 64
          || !used.add(geometryName.toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException("Invalid geometry field: " + geometryName);
    }
    for (ch.so.agi.filegdb.table.FileGdbField field : fields) {
      if (field.name() == null
          || !field.name().matches("[\\p{L}_][\\p{L}\\p{N}_]*")
          || field.name().length() > 64
          || !used.add(field.name().toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException("Invalid or duplicate field: " + field.name());
      if (field.domain() != null) {
        ch.so.agi.filegdb.catalog.Domain domain = domains.get(field.domain());
        if (domain == null || domain.fieldType() != field.type())
          throw new IllegalArgumentException(
              "Unknown or incompatible domain on field: " + field.name());
      }
    }
  }

  private void registerDataset(String name, String uuid, List<FileGdbField> fields)
      throws IOException {
    names.add(name.toLowerCase(Locale.ROOT));
    datasetFields.put(
        name,
        java.util.Collections.unmodifiableList(
            new java.util.ArrayList<ch.so.agi.filegdb.table.FileGdbField>(fields)));
    for (String domain :
        fields.stream()
            .map(FileGdbField::domain)
            .filter(java.util.Objects::nonNull)
            .distinct()
            .collect(java.util.stream.Collectors.toList()))
      itemRelationships().writeRow(
          new Object[] {
            Uuids.generate(), uuid, domainUuids.get(domain), DOMAIN_IN_DATASET_UUID, null, null
          },
          null);
  }

  private ch.so.agi.filegdb.table.FileGdbFieldType keyType(String dataset, String name)
      throws IOException {
    if (!datasetFields.containsKey(dataset) && existingCatalog != null) {
      ch.so.agi.filegdb.catalog.Dataset d =
          existingCatalog
              .dataset(dataset)
              .orElseThrow(() -> new IOException("Dataset missing: " + dataset));
      try (ch.so.agi.filegdb.table.FileGdbTableFile t =
          ch.so.agi.filegdb.table.FileGdbTableFile.open(d.tableFile())) {
        datasetFields.put(dataset, t.fields());
      }
    }
    if ("OBJECTID".equals(name)) return ch.so.agi.filegdb.table.FileGdbFieldType.INT32;
    return datasetFields.get(dataset).stream()
        .filter(f -> f.name().equals(name))
        .findFirst()
        .orElseThrow(
            () -> new IllegalArgumentException("Unknown relationship key: " + dataset + "." + name))
        .type();
  }

  private boolean closed;

  private GdbCreator(Path directory, WriterLock ownership) throws IOException {
    this.ownership = ownership;
    this.directory = directory;
    this.rootGuid = Uuids.generate();
    this.workspaceGuid = Uuids.generate();

    Files.createDirectory(directory);
    Files.write(
        directory.resolve("gdb"),
        new byte[] {0x05, 0x00, 0x00, 0x00, (byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF});
    byte[] timestamps = new byte[400];
    java.util.Arrays.fill(timestamps, (byte) 0xFF);
    Files.write(directory.resolve("timestamps"), timestamps);

    try {
      this.systemCatalog = createSystemCatalog();
      this.dbtune = createDbtune();
      this.spatialRefs = createSpatialRefs();
      this.items = createItems();
      this.itemTypes = createItemTypes();
      this.itemRelationships = createItemRelationships();
      this.itemRelationshipTypes = createItemRelationshipTypes();
    } catch (Exception e) {
      closeQuietly();
      throw e;
    }
    this.nextTableNumber = (int) systemCatalog().totalRecordCount() + 1;
  }

  public static GdbCreator create(Path directory) throws IOException {
    if (directory == null) {
      throw new IllegalArgumentException("Directory is required");
    }
    if (!directory.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gdb")) {
      throw new IllegalArgumentException("File geodatabase directory must end with .gdb");
    }
    if (Files.exists(directory)) {
      throw new GdbException("Directory already exists: " + directory);
    }
    return locked(directory.toAbsolutePath().normalize(), () -> {}, true);
  }

  /**
   * Creates a feature class table and registers it in the catalog.
   *
   * <p>The returned writer owns the physical table and must be closed before the database itself is
   * closed.
   */
  public GdbFeatureWriter createFeatureClass(FeatureClassDefinition definition) throws IOException {
    if (closed) {
      throw new IllegalStateException("File geodatabase is already closed");
    }
    checkCatalogWritable();
    checkName(definition.name());
    checkFields(definition.fields(), definition.geometry().name());
    GeometryFieldDefinition geometry = definition.geometry();
    Path tableFile = directory.resolve(GdbPaths.tableFileName(nextTableNumber));
    if (Files.exists(tableFile))
      throw new IOException("Physical table already exists: " + tableFile);
    TableFileWriter table =
        TableFileWriter.create(ownership, tableFile, geometry.kind(), geometry.hasZ(), geometry.hasM());
    try {
      for (FileGdbField field : definition.fields()) {
        table.addField(field);
      }
      FileGdbGeomField geomField =
          new FileGdbGeomField(
              geometry.name(), geometry.alias(), geometry.nullable(), geometry.wkt(), geometry);
      table.addGeometryField(geomField);
      table.measurements(definition.lengthField(), definition.areaField());
      table.setSpatialIndex(definition.spatialIndex());
      table.writeFieldDescriptors();

      String layerGuid = Uuids.generate();
      addSpatialRef(geometry.wkt(), geometry.precision());

      systemCatalog().writeRow(new Object[] {definition.name(), 0L}, null);
      itemRelationships().writeRow(
          new Object[] {Uuids.generate(), rootGuid, layerGuid, DATASET_IN_FOLDER_UUID, null, null},
          null);

      String xml = DefinitionXmlWriter.featureClass(definition, (int) items().totalRecordCount() + 1);
      String physicalName = definition.name().toUpperCase(Locale.ROOT);
      items().writeRow(
          new Object[] {
            layerGuid,
            FEATURE_CLASS_TYPE_UUID,
            definition.name(),
            physicalName,
            "\\" + definition.name(),
            1L,
            (long) geometry.kind().id(),
            geometry.name(),
            null,
            "",
            xml,
            null,
            null,
            1L,
            null
          },
          null);

      nextTableNumber++;
      datasetUuids.put(definition.name(), layerGuid);
      registerDataset(definition.name(), layerGuid, definition.fields());
      table.setCancellation(cancellation);
      datasetWriters.add(table);
      return new GdbFeatureWriter(definition.name(), table);
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  /** Creates an attribute domain item in the catalog. */
  public void createDomain(ch.so.agi.filegdb.catalog.Domain domain) throws IOException {
    if (closed) {
      throw new IllegalStateException("File geodatabase is already closed");
    }
    if (existingCatalog != null) {
      java.util.Optional<ch.so.agi.filegdb.catalog.Domain> old =
          domains.values().stream()
              .filter(d -> d.name().equalsIgnoreCase(domain.name()))
              .findFirst();
      if (old.isPresent()) {
        if (!ch.so.agi.filegdb.catalog.DomainValues.equivalent(old.get(), domain))
          throw new IOException("Conflicting existing domain: " + domain.name());
        return;
      }
    }
    checkCatalogWritable();
    checkName(domain.name());
    ch.so.agi.filegdb.catalog.DomainValues.validate(domain);
    boolean coded = domain instanceof ch.so.agi.filegdb.catalog.CodedValueDomain;
    String typeUuid = coded ? CODED_DOMAIN_TYPE_UUID : RANGE_DOMAIN_TYPE_UUID;
    String definitionXml = DefinitionXmlWriter.domain(domain);
    String uuid = Uuids.generate();
    items().writeRow(
        new Object[] {
          uuid,
          typeUuid,
          domain.name(),
          "",
          "",
          null,
          null,
          null,
          null,
          "",
          definitionXml,
          null,
          null,
          null,
          null
        },
        null);
    domains.put(domain.name(), domain);
    domainUuids.put(domain.name(), uuid);
    names.add(domain.name().toLowerCase(Locale.ROOT));
  }

  private static String mappingTableOidName(RelationshipDefinition definition) {
    return definition.cardinality()
            == ch.so.agi.filegdb.catalog.RelationshipCardinality.MANY_TO_MANY
        ? "OBJECTID"
        : "";
  }

  /** Creates a relationship class item in the catalog. */
  public void createRelationship(RelationshipDefinition definition) throws IOException {
    if (closed) {
      throw new IllegalStateException("File geodatabase is already closed");
    }
    if (existingCatalog != null) {
      java.util.Optional<ch.so.agi.filegdb.catalog.RelationshipClass> old =
          existingCatalog.relationships().stream()
              .filter(r -> r.name().equalsIgnoreCase(definition.name()))
              .findFirst();
      if (old.isPresent()) {
        ch.so.agi.filegdb.catalog.RelationshipClass expected =
            ch.so.agi.filegdb.catalog.DefinitionXml.relationship(
                DefinitionXmlWriter.relationship(definition, 0, mappingTableOidName(definition)));
        if (!old.get().equals(expected))
          throw new IOException("Conflicting existing relationship: " + definition.name());
        return;
      }
      if (definition.composite()
          || (definition.cardinality()
                  == ch.so.agi.filegdb.catalog.RelationshipCardinality.MANY_TO_MANY
              && definition.mappingTable() == null))
        throw new IOException(
            "Use a simple relationship or an explicit mapping table for n:m");
      if ("OBJECTID".equalsIgnoreCase(definition.originPrimaryKey()))
        throw new IOException("New relationships must use explicit business keys, not OBJECTID");
    }
    checkCatalogWritable();
    if (definition.mappingTable() == null) {
      // a relationship over an existing mapping table intentionally shares its name
      checkName(definition.name());
    }
    String originUuid = datasetUuids.get(definition.originClassName());
    String destinationUuid = datasetUuids.get(definition.destinationClassName());
    if (originUuid == null || destinationUuid == null) {
      throw new GdbException(
          "Relationship classes require existing or newly created datasets: "
              + definition.originClassName()
              + " -> "
              + definition.destinationClassName());
    }

    if (definition.cardinality() == null
        || definition.cardinality() == ch.so.agi.filegdb.catalog.RelationshipCardinality.UNKNOWN)
      throw new IllegalArgumentException("Known relationship cardinality required");
    ch.so.agi.filegdb.table.FileGdbFieldType originType =
        keyType(definition.originClassName(), definition.originPrimaryKey());
    if (!java.util.EnumSet.of(
            ch.so.agi.filegdb.table.FileGdbFieldType.INT16,
            ch.so.agi.filegdb.table.FileGdbFieldType.INT32,
            ch.so.agi.filegdb.table.FileGdbFieldType.INT64,
            ch.so.agi.filegdb.table.FileGdbFieldType.STRING,
            ch.so.agi.filegdb.table.FileGdbFieldType.GUID,
            ch.so.agi.filegdb.table.FileGdbFieldType.GLOBALID)
        .contains(originType))
      throw new IllegalArgumentException("Unsupported relationship key type: " + originType);
    if (definition.cardinality()
        != ch.so.agi.filegdb.catalog.RelationshipCardinality.MANY_TO_MANY) {
      ch.so.agi.filegdb.table.FileGdbFieldType targetType =
          keyType(definition.destinationClassName(), definition.originForeignKey());
      boolean guids =
          (originType == ch.so.agi.filegdb.table.FileGdbFieldType.GLOBALID
              && targetType == ch.so.agi.filegdb.table.FileGdbFieldType.GUID);
      if (originType != targetType && !guids)
        throw new IllegalArgumentException("Incompatible relationship key types");
    }
    String mappingTableOidName = mappingTableOidName(definition);
    if (definition.cardinality()
        == ch.so.agi.filegdb.catalog.RelationshipCardinality.MANY_TO_MANY) {
      if (definition.mappingTable() != null) {
        // relationship over an existing mapping table (for example the association table of ili2db)
        if (datasetUuids.get(definition.mappingTable()) == null) {
          throw new GdbException("Mapping table does not exist: " + definition.mappingTable());
        }
        ch.so.agi.filegdb.table.FileGdbFieldType destinationType =
            keyType(definition.destinationClassName(), definition.destinationPrimaryKey());
        if (originType != keyType(definition.mappingTable(), definition.originForeignKey())
            || destinationType != keyType(definition.mappingTable(), definition.destinationForeignKey()))
          throw new IllegalArgumentException("Incompatible mapping table key types");
      } else {
        createTable(
                TableDefinition.builder(definition.name())
                    .field(FileGdbField.string(definition.originForeignKey(), 255).asNullable())
                    .field(FileGdbField.string(definition.destinationForeignKey(), 255).asNullable())
                    .build())
            .close();
      }
    }

    String xml =
        DefinitionXmlWriter.relationship(
            definition, (int) items().totalRecordCount() + 1, mappingTableOidName);
    long subtype;
    switch (definition.cardinality()) {
      case ONE_TO_ONE:
        subtype = 1;
        break;
      case ONE_TO_MANY:
        subtype = 2;
        break;
      case MANY_TO_MANY:
        subtype = 3;
        break;
      default:
        subtype = 2;
        break;
    }
    String uuid = Uuids.generate();
    items().writeRow(
        new Object[] {
          uuid,
          RELATIONSHIP_TYPE_UUID,
          definition.name(),
          definition.name().toUpperCase(Locale.ROOT),
          "\\" + definition.name(),
          subtype,
          0L,
          null,
          null,
          "",
          xml,
          null,
          null,
          1L,
          null
        },
        null);
    names.add(definition.name().toLowerCase(Locale.ROOT));
    itemRelationships().writeRow(
        new Object[] {Uuids.generate(), rootGuid, uuid, DATASET_IN_FOLDER_UUID, null, 1L}, null);
    itemRelationships().writeRow(
        new Object[] {
          Uuids.generate(), originUuid, uuid, DATASETS_RELATED_THROUGH_UUID, null, null
        },
        null);
    itemRelationships().writeRow(
        new Object[] {
          Uuids.generate(), destinationUuid, uuid, DATASETS_RELATED_THROUGH_UUID, null, null
        },
        null);
  }

  /** Creates a plain attribute table without geometry and registers it. */
  public GdbTableWriter createTable(TableDefinition definition) throws IOException {
    if (closed) {
      throw new IllegalStateException("File geodatabase is already closed");
    }
    String name = definition.name();
    checkName(name);
    checkFields(definition.fields(), null);
    Path tableFile = directory.resolve(GdbPaths.tableFileName(nextTableNumber));
    if (Files.exists(tableFile))
      throw new IOException("Physical table already exists: " + tableFile);
    TableFileWriter table = TableFileWriter.create(ownership, tableFile, GeometryKind.NONE, false, false);
    try {
      for (FileGdbField field : definition.fields()) {
        table.addField(field);
      }
      table.writeFieldDescriptors();
      String uuid = Uuids.generate();
      systemCatalog().writeRow(new Object[] {name, 0L}, null);
      itemRelationships().writeRow(
          new Object[] {Uuids.generate(), rootGuid, uuid, DATASET_IN_FOLDER_UUID, null, null},
          null);
      String xml =
          DefinitionXmlWriter.table(name, definition.fields(), (int) items().totalRecordCount() + 1);
      items().writeRow(
          new Object[] {
            uuid,
            TABLE_TYPE_UUID,
            name,
            name.toUpperCase(Locale.ROOT),
            "\\" + name,
            0L,
            0L,
            null,
            null,
            "",
            xml,
            null,
            null,
            1L,
            null
          },
          null);
      nextTableNumber++;
      datasetUuids.put(name, uuid);
      registerDataset(name, uuid, definition.fields());
      table.setCancellation(cancellation);
      datasetWriters.add(table);
      return new GdbTableWriter(name, table);
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private void updateAppendedMetadata() throws IOException {
    if (existingCatalog == null || appended.isEmpty()) return;
    try (ch.so.agi.filegdb.table.FileGdbTableFile source =
        ch.so.agi.filegdb.table.FileGdbTableFile.open(GdbPaths.tableFile(directory, 4))) {
      java.util.List<ch.so.agi.filegdb.table.FileGdbField> fields = source.fields();
      int nameIndex = -1, definitionIndex = -1;
      for (int i = 0; i < fields.size(); i++) {
        if (fields.get(i).name().equals("Name")) nameIndex = i;
        if (fields.get(i).name().equals("Definition")) definitionIndex = i;
      }
      for (long i = 0; i < source.totalRecordCount(); i++) {
        cancellation.run();
        Object[] row = source.readRow(i);
        if (row == null || !appended.contains(row[nameIndex])) continue;
        ch.so.agi.filegdb.catalog.Dataset dataset =
            existingCatalog.dataset((String) row[nameIndex]).orElseThrow(() -> new java.util.NoSuchElementException("dataset missing"));
        if (!dataset.isFeatureClass()) continue;
        TableFileWriter writer =
            datasetWriters.stream()
                .filter(w -> w.path().equals(dataset.tableFile()))
                .findFirst()
                .orElseThrow(() -> new java.util.NoSuchElementException("dataset missing"));
        if (!writer.changed()) continue;
        rejectAttributeIndexes(GdbPaths.tableFile(directory, 4));
        try (ch.so.agi.filegdb.table.FileGdbTableFile table =
            ch.so.agi.filegdb.table.FileGdbTableFile.open(dataset.tableFile())) {
          row[definitionIndex] =
              ch.so.agi.filegdb.catalog.DefinitionXml.withStorageExtent(
                  (String) row[definitionIndex],
                  table.geomField().geometry().extent(),
                  Files.exists(ch.so.agi.filegdb.index.SpatialIndex.path(dataset.tableFile())));
        }
        java.util.ArrayList<Object> values = new java.util.ArrayList<Object>();
        for (int f = 0; f < fields.size(); f++)
          if (f != source.objectIdFieldIndex() && f != source.geomFieldIndex()) values.add(row[f]);
        ch.so.agi.filegdb.geometry.FileGdbGeometry geometry =
            source.geomFieldIndex() < 0
                ? null
                : (ch.so.agi.filegdb.geometry.FileGdbGeometry) row[source.geomFieldIndex()];
        items().replaceRow(i + 1, values.toArray(), geometry);
      }
    }
  }

  @Override
  public void close() throws IOException {
    finish(true);
  }

  /** Releases writers without finalizing files. Only for workspaces being deleted. */
  public void discard() throws IOException {
    finish(false);
  }

  private void finish(boolean persist) throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try (ownership) {
      finishWriters(persist);
    }
  }

  private void finishWriters(boolean persist) throws IOException {
    IOException error = null;
    for (TableFileWriter writer : datasetWriters) {
      try {
        writer.finish(persist);
      } catch (IOException | RuntimeException e) {
        if (error == null) error = new IOException("Cannot close dataset writer", e);
        else error.addSuppressed(e);
      }
    }
    if (persist && error == null)
      try {
        // Leave the committed ATX files readable until all row writers have closed.
        for (var entry : indexedWriters) {
          if (!entry.writer.changed()) continue;
          try (var table = new FileGdbTable(entry.dataset)) {
            for (var index : entry.indexes) index.rebuild(table, cancellation, ownership);
          }
        }
        updateAppendedMetadata();
      } catch (IOException | RuntimeException e) {
        error = new IOException("Cannot update FileGDB metadata", e);
      }
    for (TableFileWriter writer :
        java.util.Arrays.asList(
            itemRelationshipTypes,
            itemRelationships,
            itemTypes,
            items,
            spatialRefs,
            dbtune,
            systemCatalog)) {
      if (writer == null) continue;
      try {
        writer.finish(persist);
      } catch (IOException | RuntimeException e) {
        if (error == null) error = new IOException("Cannot close FileGDB", e);
        else error.addSuppressed(e);
      }
    }
    if (error != null) {
      throw error;
    }
  }

  private void closeQuietly() {
    try {
      close();
    } catch (IOException ignored) {
      // original exception wins
    }
  }

  private void addSpatialRef(String wkt, CoordinatePrecision precision) throws IOException {
    String text = wkt == null || wkt.trim().isEmpty() ? "{B286C06B-0879-11D2-AACA-00C04FA33C20}" : wkt;
    if (!spatialRefTexts.add(text)) {
      return;
    }
    spatialRefs().writeRow(
        new Object[] {
          text,
          precision.xOrigin(),
          precision.yOrigin(),
          precision.xyScale(),
          precision.zOrigin(),
          precision.zScale(),
          precision.mOrigin(),
          precision.mScale(),
          precision.xyTolerance(),
          precision.zTolerance(),
          precision.mTolerance()
        },
        null);
  }

  private TableFileWriter createSystemCatalog() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000001.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.string("Name", 160));
      table.addField(FileGdbField.integer("FileFormat"));
      table.writeFieldDescriptors();
      for (String name :
          java.util.Arrays.asList(
              "GDB_SystemCatalog",
              "GDB_DBTune",
              "GDB_SpatialRefs",
              "GDB_Items",
              "GDB_ItemTypes",
              "GDB_ItemRelationships",
              "GDB_ItemRelationshipTypes",
              "GDB_ReplicaLog")) {
        long fileFormat = name.equals("GDB_ReplicaLog") ? 2 : 0;
        table.writeRow(new Object[] {name, fileFormat}, null);
      }
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createDbtune() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000002.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.string("Keyword", 32));
      table.addField(FileGdbField.string("ParameterName", 32));
      table.addField(FileGdbField.string("ConfigString", 2048).asNullable());
      table.writeFieldDescriptors();
      for (String[] row : DBTUNE_ROWS) {
        table.writeRow(new Object[] {row[0], row[1], row[2]}, null);
      }
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createSpatialRefs() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000003.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.string("SRTEXT", 2048));
      for (String name :
          java.util.Arrays.asList(
              "FalseX",
              "FalseY",
              "XYUnits",
              "FalseZ",
              "ZUnits",
              "FalseM",
              "MUnits",
              "XYTolerance",
              "ZTolerance",
              "MTolerance")) {
        table.addField(FileGdbField.real(name).asNullable());
      }
      table.writeFieldDescriptors();
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createItems() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000004.gdbtable"), GeometryKind.POLYGON, false, false);
    try {
      table.addField(FileGdbField.globalId("UUID").asRequired().notEditable());
      table.addField(FileGdbField.guid("Type"));
      table.addField(FileGdbField.string("Name", 160).asNullable());
      table.addField(FileGdbField.string("PhysicalName", 160).asNullable());
      table.addField(FileGdbField.string("Path", 260).asNullable());
      table.addField(FileGdbField.integer("DatasetSubtype1").asNullable());
      table.addField(FileGdbField.integer("DatasetSubtype2").asNullable());
      table.addField(FileGdbField.string("DatasetInfo1", 255).asNullable());
      table.addField(FileGdbField.string("DatasetInfo2", 255).asNullable());
      table.addField(FileGdbField.string("URL", 255).asNullable());
      table.addField(FileGdbField.xml("Definition").asNullable());
      table.addField(FileGdbField.xml("Documentation").asNullable());
      table.addField(FileGdbField.xml("ItemInfo").asNullable());
      table.addField(FileGdbField.integer("Properties").asNullable());
      table.addField(FileGdbField.binary("Defaults").asNullable());
      GeometryFieldDefinition shapeDefinition =
          GeometryFieldDefinition.of("Shape", GeometryKind.POLYGON).withWkt(WGS84_WKT);
      table.addGeometryField(new FileGdbGeomField("Shape", "", true, WGS84_WKT, shapeDefinition));
      table.writeFieldDescriptors();

      CoordinatePrecision wgs84Precision =
          new CoordinatePrecision(
              -180, -90, 1000000, 0.000002, -100000, 10000, 0.001, -100000, 10000, 0.001);
      addSpatialRef(WGS84_WKT, wgs84Precision);

      table.writeRow(
          new Object[] {
            rootGuid,
            FOLDER_TYPE_UUID,
            "",
            "",
            "\\",
            null,
            null,
            "",
            "",
            "",
            null,
            null,
            null,
            1L,
            null
          },
          null);
      table.writeRow(
          new Object[] {
            workspaceGuid,
            WORKSPACE_TYPE_UUID,
            "Workspace",
            "WORKSPACE",
            "",
            null,
            null,
            "",
            "",
            "",
            WORKSPACE_XML,
            null,
            null,
            0L,
            null
          },
          null);
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createItemTypes() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000005.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.guid("UUID"));
      table.addField(FileGdbField.guid("ParentTypeID"));
      table.addField(FileGdbField.string("Name", 160));
      table.writeFieldDescriptors();
      for (String[] row : ITEM_TYPES_ROWS) {
        table.writeRow(new Object[] {row[0], row[1], row[2]}, null);
      }
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createItemRelationships() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000006.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.globalId("UUID").asRequired().notEditable());
      table.addField(FileGdbField.guid("OriginID"));
      table.addField(FileGdbField.guid("DestID"));
      table.addField(FileGdbField.guid("Type"));
      table.addField(FileGdbField.xml("Attributes").asNullable());
      table.addField(FileGdbField.integer("Properties").asNullable());
      table.writeFieldDescriptors();
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }

  private TableFileWriter createItemRelationshipTypes() throws IOException {
    TableFileWriter table =
        TableFileWriter.create(
            ownership,
            directory.resolve("a00000007.gdbtable"), GeometryKind.NONE, false, false);
    try {
      table.addField(FileGdbField.guid("UUID"));
      table.addField(FileGdbField.guid("OrigItemTypeID"));
      table.addField(FileGdbField.guid("DestItemTypeID"));
      table.addField(FileGdbField.string("Name", 160).asNullable());
      table.addField(FileGdbField.string("ForwardLabel", 255).asNullable());
      table.addField(FileGdbField.string("BackwardLabel", 255).asNullable());
      table.addField(FileGdbField.smallInteger("IsContainment").asNullable());
      table.writeFieldDescriptors();
      for (String[] row : ITEM_RELATIONSHIP_TYPES_ROWS) {
        table.writeRow(
            new Object[] {row[0], row[1], row[2], row[3], row[4], row[5], Long.parseLong(row[6])},
            null);
      }
      return table;
    } catch (Exception e) {
      table.close();
      throw e;
    }
  }
}
