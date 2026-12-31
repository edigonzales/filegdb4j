# filegdb4j

Pure Java access to the Esri file geodatabase format (`.gdb` directories).

No GDAL/OGR runtime, no FFM, no native libraries. The binary format
implementation is ported from the [GDAL](https://gdal.org) **OpenFileGDB**
driver (MIT licensed). Reference version for the port is **GDAL 3.13.3**
(`ogr/ogrsf_frmts/openfilegdb/`).

The library is developed standalone and free of Apache Hop and ili2db
dependencies. First consumer is the
[hop-vector-raster-plugin](https://github.com/edigonzales/hop-vector-raster-plugin)
Vector Reader/Writer, where the format is available as `FILEGEODATABASE`;
the optional [JDBC driver](filegdb4j-jdbc/README.md) is used by `ili2filegdb`.

- Group id: `ch.so.agi`
- Packages: `ch.so.agi.filegdb`, `ch.so.agi.filegdb.geometry`,
  `ch.so.agi.filegdb.jts`, `ch.so.agi.filegdb.jdbc`, `ch.so.agi.filegdb.cli`
- Java 21, Gradle (Groovy DSL)

## Status

| Area | State |
|---|---|
| Catalog (`a00000001`, `GDB_Items`), dataset/CRS metadata | done |
| Tables: fields and rows (INT16/32/64, FLOAT32/64, STRING, XML, BINARY, GUID/GLOBALID, DATETIME, DATE, TIME, DATETIME_WITH_OFFSET, OBJECTID) | done |
| Geometry read: Point, MultiPoint, Polyline, Polygon (XY, Z, M), ring organisation | done |
| Geometry read: circular arcs (interior point and center), cubic Bezier, ellipse parameters | done (stroked for JTS) |
| Writer: circular arc segments, XY/XYZ/XYM/XYZM | done |
| Domains (coded value, range) and field domain assignment | read |
| Relationship classes (1:1, 1:n, n:m, composite, attributed, attachment) | read |
| Writer: new dataset, feature class, rows (attributes, Point/MultiPoint/Polyline/Polygon, XY/Z/M) | done |
| Writer: plain attribute tables | done |
| Writer: coded/range domains, field assignments and simple 1:1 / 1:n relationship classes | GDAL cross-checked |
| Writer: n:m mapping-table construction | experimental; no complete data export API |
| Writer: native spatial index (`.spx`) | built at close by default |
| JDBC: attribute indexes, updates/deletes | Single-column text/integer ATX, standard tables and feature classes |
| Bezier and ellipse segments | read; writing not supported |
| MultiPatch | not supported |

The Java reader is verified against `ogrinfo` from GDAL 3.13.3: all layer
feature counts and the layer geometry classification of the reference
geodatabase match. Additional fixtures cover UTF-16 strings, sparse rows with
large object ids and 3D tables in the version 4 (ArcGIS Pro) format.

Created databases are verified with `ogrinfo` and `ogr2ogr` from the same GDAL
version: layers, field types, null values, dates, GUIDs, CRS and geometries are
recognised.

## Modules

| Module | Artifact | Contents |
|---|---|---|
| `filegdb4j-geometry` | `filegdb4j-geometry` | Geometry model and Esri shape buffer codec (pure JDK) |
| `filegdb4j-core` | `filegdb4j-core` | Tables, catalog, domains, relationships, public API |
| `filegdb4j-jts` | `filegdb4j-jts` | JTS adapter (`jts-core`) |
| `filegdb4j-jdbc` | `filegdb4j-jdbc` | JDBC driver and H2 table engine (Java 21) |
| `filegdb4j-test-support` | `filegdb4j-test-support` | Fixtures, `ogrinfo`/`ogr2ogr` helpers |
| `filegdb4j-cli` | `filegdb4j-cli` | Small inspection command line tool |

Core depends only on Geometry and the JDK. JTS and JDBC are separate adapters over Core.
The CLI and test support use Core and JTS. Hop uses the libraries on the classpath.
Only JDBC brings in H2.

## Build

All artifacts require Java 21 or later. This raises the minimum JVM for Geometry,
Core and JTS from Java 8 to Java 21 in the current 0.1.0 snapshot. Hop uses
Java 21 and interlis-db uses Java 25. The public library API and the classpath
setup remain unchanged.

```bash
./gradlew build          # compile and run tests
./gradlew publishToMavenLocal
```

### Dependency resolution

Gradle uses Maven Central and the Gradle Plugin Portal by default. To use the authenticated
mirror at `https://jars.sogeo.services/maven-all/`, set both `sogeoMirrorUsername` and
`sogeoMirrorPassword` in the user Gradle properties, or set `SOGEO_MAVEN_MIRROR_USERNAME`
and `SOGEO_MAVEN_MIRROR_PASSWORD`. Keep credentials outside the checkout.

### Maven snapshots

Both [SOGEO](https://jars.sogeo.services/snapshots/) and
[interlis.guru](https://jars.interlis.guru/snapshots/) serve the same verified build.
Choose one repository per consumer to avoid mixing timestamped snapshots.

| Module | Maven coordinates |
|---|---|
| `filegdb4j-geometry` | `ch.so.agi:filegdb4j-geometry:0.1.0-SNAPSHOT` |
| `filegdb4j-core` | `ch.so.agi:filegdb4j-core:0.1.0-SNAPSHOT` |
| `filegdb4j-jts` | `ch.so.agi:filegdb4j-jts:0.1.0-SNAPSHOT` |
| `filegdb4j-jdbc` | `ch.so.agi:filegdb4j-jdbc:0.1.0-SNAPSHOT` |

`filegdb4j-test-support` and `filegdb4j-cli` are not published to remote
repositories. The generated POMs preserve the dependency chain from JTS to Core
to Geometry.

For a local consumer such as
`../hop-vector-raster-plugin`, publish the current checkout to the local Maven
repository first:

```bash
./gradlew publishToMavenLocal
```

The main branch workflow verifies library API compatibility, builds a single bundle,
and deploys it in two independent jobs. Each job resolves the four modules from its
own repository with an empty Maven cache and compares the downloaded JARs
with the bundle. Publication jobs use the SOGEO mirror credentials above for Maven
Central plugins and dependencies. Snapshot uploads and downloads go directly to
the selected repository. Pull requests only run verification.

| Destination | GitHub Actions secrets | Gradle properties for the corresponding publication |
|---|---|---|
| interlis.guru | `INTERLIS_MAVEN_USERNAME`, `INTERLIS_MAVEN_TOKEN` | `MAVEN_USERNAME`, `MAVEN_PASSWORD` |
| SOGEO | `SOGEO_MAVEN_USERNAME`, `SOGEO_MAVEN_PASSWORD` | `sogeoSnapshotsUsername`, `sogeoSnapshotsPassword` |

Use `./gradlew publishSnapshots --dry-run` to inspect both targets without uploading.
Use `./gradlew verifyApiCompatibility` to check all four published APIs against
the previous snapshot. This compares public signatures per declaring class.
The Hop exporter requires Core, Geometry and JTS. It can append rows to
supported JDBC-indexed datasets without H2.
The JDBC driver is tested separately.

Tests that need reference data or the GDAL command line tools are skipped when
they are not available. The fixture directory is passed through the
`filegdb.test.data` system property; the build sets it to `test-data/` when the
directory exists. `ogrinfo`/`ogr2ogr` are discovered through `gdal.prefix`,
`GDAL_PREFIX`, `PATH` or `~/miniforge3/envs/gdal/bin`.

## Usage

```java
try (FileGeodatabase gdb = FileGeodatabase.open(Path.of("npl_2546.gdb"))) {
  for (Dataset dataset : gdb.datasets()) {
    System.out.println(dataset.name() + " " + dataset.crs().effectiveWkid());
  }
  try (FileGdbTable table = gdb.featureClass("grundnutzung")) {
    for (FileGdbRow row : table) {
      System.out.println(row.get("T_Id") + ": " + row.geometry());
    }
  }
}
```

Writing:

```java
try (FileGeodatabase gdb = FileGeodatabase.create(Path.of("new.gdb"))) {
  FeatureClassDefinition definition =
      FeatureClassDefinition.builder("roads")
          .field(FileGdbField.string("name", 255).asRequired())
          .field(FileGdbField.real("length").asNullable())
          .geometry(GeometryFieldDefinition.of("shape", GeometryKind.POLYGON))
          .crs(new CrsDefinition(2056, 2056, ""))
          .build();
  try (GdbFeatureWriter writer = gdb.createFeatureClass(definition)) {
    writer.write(new Object[] {"A1", 12.5}, polygon);
    writer.write(new Object[] {"B2", null}, null);
  }
}
```

CLI:

```bash
./gradlew :filegdb4j-cli:run --args="info test-data/gdal/npl_2546.gdb"
./gradlew :filegdb4j-cli:run --args="dump test-data/gdal/npl_2546.gdb grundnutzung --limit 5"
./gradlew :filegdb4j-cli:run --args="domains test-data/gdal/Domains.gdb"
./gradlew :filegdb4j-cli:run --args="relationships test-data/gdal/relationships.gdb"
```

## Verification with GDAL

Create the reference environment once:

```bash
conda create -y -n gdal -c conda-forge gdal=3.13.3
```

The integration tests compare all feature counts and the geometry
classification with `ogrinfo -al -so`; additional reference tests can use
`ogr2ogr`.

## Reference and license

The port follows the GDAL OpenFileGDB implementation file by file and keeps the
MIT license and attribution of the original authors. Source files that port
logic carry a note with the corresponding GDAL file. GDAL is licensed under the
MIT license, see <https://github.com/OSGeo/gdal>.

Reference checkout for development:

```bash
git clone --depth 1 --branch v3.13.3 --filter=blob:none --sparse \
  https://github.com/OSGeo/gdal.git gdal-3.13.3-ref
cd gdal-3.13.3-ref && git sparse-checkout set ogr/ogrsf_frmts/openfilegdb
```

## Test data

- `test-data/gdal/npl_2546.gdb` is a GDAL/ili2db generated geodatabase of the
  Solothurn Nutzungsplanung reading
  (`SO_ARP_Nutzungsplanung_Publikation_20201005`), used as a realistic reference
  because it contains feature classes, plain tables, coded value domains and
  several DateTime fields.
- `test-data/gdal/Domains.gdb` and `test-data/gdal/relationships.gdb` are test
  data from the GDAL repository
  (`autotest/ogr/data/filegdb/`, MIT licensed) and cover coded value domains,
  range domains and relationship classes for all cardinalities.
- `test-data/gdal/test_utf16.gdb`, `testdatetimeutc.gdb` and
  `objectid64/3features.gdb` (also GDAL test data) cover UTF-16 string
  decoding, sparse rows with large object ids and 3D polygons in the version 4
  table format.
- `test-data/gdal/curves.gdb` and `test-data/gdal/curve_circle_by_center.gdb`
  cover curved segments with interior point arcs, center based arcs and full
  circles.

## XY precision, circular arcs and spatial queries

`GeometryFieldDefinition.withPrecision(...)` exposes `CoordinatePrecision.withXY(resolution,
tolerance, xOrigin, yOrigin)`. Resolution is the coordinate storage grid spacing; tolerance is
metadata used by downstream geometry operations and does not itself round coordinates. Values are
in CRS coordinate units. Resolution must be positive, tolerance at least twice the resolution,
and coordinates must fit the nonnegative grid domain (at most 9e15 grid units). Invalid values
fail before writing. Existing library defaults remain unchanged.

`GeometryCodec` writes native circular segments, specified by an interior point or a centre and
direction, including major arcs and full circles. Bounds include circular extrema. Polyline
endpoints and direction are retained; only polygon rings are oriented for FileGDB. The core
geometry model has no dependency on Hop. The Hop provider supplies the exact curve adapter;
the plain JTS adapter continues to expose a linear geometry view. Declared Z/M dimensions require
finite ordinates; missing values are rejected instead of silently becoming zero.

`FeatureClassDefinition.builder(name).spatialIndex(false)` disables index creation. Otherwise
closing the feature writer builds a native v1 `.spx` using sorted runs on disk and records the grid
size in the table header. Indexing covers envelopes conservatively; GDAL can use the resulting
index. The regression suite checks native-index filtering with GDAL 3.11.4 and its in-memory index
disabled, and covers row-index boundaries through 8,193 rows. Close/finish must succeed before a
dataset is used; an interrupted standalone write is not a committed database.

`table.query(new Envelope(xmin, ymin, xmax, ymax))` returns inclusive **geometry-envelope**
intersections in source coordinates. `QueryResult.indexUsed()` reports whether the index was used;
`geometriesRead()` counts decoded geometries. The overload with `false` forces a scan. Native v1/v2
candidate pages are supported, with separator pruning for single-grid trees. The high-level
query uses indexes produced by this writer and foreign point-layer indexes; other foreign geometry-cell indexes require a scan to
preserve envelope semantics (notably for filters inside polygon holes). Malformed compatible
indexes cause an error. Bezier/ellipse envelope queries currently fail explicitly.

Query results and candidate IDs are currently materialized. Index construction spills entry runs,
with at most 64 merge inputs open at once; page descriptors still grow with dataset size. This is not yet a fully
streaming large-dataset query API. For attribute lookups and transactional updates see the JDBC module.

Interop detail observed with GDAL 3.11.4: its WKT reconstruction of centre-defined measured
arcs may insert synthetic intermediate points with M=0 and a repeated start Z. Stored endpoint
ordinates remain present; the Hop adapter interpolates its reconstructed intermediate Z/M values.
A GDAL-mediated measured-curve round-trip therefore needs separate validation.

### Domain and relationship schema

`Domain` exposes `splitPolicy()` and `mergePolicy()`. Existing constructors use
`DEFAULT_VALUE` for both. Policies read from catalog XML are preserved. Create domains
before the fields which reference them with `withDomain(name)`. The creator validates
duplicate catalog names, field/domain types and relationship key references before
writing those definitions. Both participating datasets must already exist in the
database or have been created in the current edit session. Ordinary field values are not checked for domain membership
by the low-level writer; `DomainValues.contains()` is available to callers.

Existing databases can be changed through `FileGeodatabase.edit()`. The library does not enforce unique keys,
foreign-key existence or relationship cardinality on row data. GDAL cross-checks
cover coded/range domains, field assignments and simple 1:1 / 1:n relationships;
this does not claim testing with ArcGIS. Run with `GDAL_PREFIX=/path/to/gdal` to use
its `bin/ogrinfo`. The canonical Ubuntu CI build installs GDAL so this verification
runs before snapshot publication.


### Editing an existing FileGDB

```java
try (var edit = FileGeodatabase.edit(Path.of("buildings.gdb"))) {
  try (var writer = edit.database().appendFeatures("buildings", true)) {
    writer.write(attributes, geometry); // existing target field order; OBJECTID is generated
  }
  // createTable, createFeatureClass, createDomain and createRelationship are also available.
  edit.commit();
}
```

`FileGeodatabase.open()` remains read-only. On a trusted local filesystem, `edit()` locks
the canonical target and inventories the directory. The private
sibling directory initially contains only the directory structure. Reads use the original
until a writer opens that file. At that point the whole file is copied and verified.
New files and entirely rebuilt indexes are written directly in the workspace. Removing an
original hides its name from the edit. Closing without commit discards these changes.

After all writers close, commit seals the view and syncs the private files. It completes
the candidate with hard links to untouched files or with verified, synced copies where
links are unavailable. The original inventory is checked again before publication.
Budget space for each file opened for writing, sort runs and new indexes. Without hard
links, allow room for a full copy at commit.
A byte-identical edit skips the directory swap.

Use `edit.view()` to reopen catalogs or writers with Java NIO within the transaction.
Keep paths on their session filesystem and close handles before commit. Converting a
view to a native file or URI, or calling `edit.database().path()` for native access,
materializes a complete private copy. A stringified path alone cannot represent the
merged view. Hop and JDBC use the lazy view.

### Integrity checks

Close external readers and writers first. All applications must honour the same writer lock.
Hop and JDBC acquire it through the edit session. Direct database, table and index writers
on native FileGDB paths contend for the same lock and fail immediately if it is busy or
recovery is pending. These low-level operations write in place. Use an edit session for
rollback and recovery.

| Mode | Opening an existing database | Before publication |
| --- | --- | --- |
| `MANAGED` (default) | Record relative names, types, lengths, modification times and available file keys | Check the manifest and rehash originals copied, replaced or deleted by this edit |
| `STRICT` | Also record every original file's SHA-256 digest | Check the manifest and rehash every original |

`MANAGED` hashes each original during its first private copy or before replacing or deleting it.
The cost depends on the number of components and the size of the affected files. An external
writer can change bytes in place while preserving size, timestamp and file identity. In managed
mode such a change can go unnoticed on untouched files or before the first digest is recorded.
Choose `STRICT` to retain the previous full content checks. Neither mode prevents an
uncooperative application from interfering with reads or writing during publication.

```java
try (var edit = FileGeodatabase.edit(path, IntegrityMode.STRICT)) {
  // Make changes through edit.database() and close writers.
  edit.commit();
}
```

Publication uses two atomic
directory moves with a backup and journal. The next writable open recovers interrupted
swaps. Concurrent readers may observe a gap between moves. This protocol covers process
interruption and makes no guarantee against power loss. Keep recovery backups and journals
in place. The adjacent lock file remains after the operating system releases the lock.

To reproduce the space check, build the core and geometry jars and use a fresh disposable
path with at least 6 GiB free. The last argument to `create` is the payload size in GiB.
The update appends one row to a small table and checks an untouched binary table. The CSV
columns are mode, original bytes, private bytes after opening and after appending, then seconds
for opening, appending and committing.

```sh
./gradlew :filegdb4j-core:jar :filegdb4j-geometry:jar
cp="filegdb4j-core/build/libs/*:filegdb4j-geometry/build/libs/*"
dir=$(mktemp -d)
java -cp "$cp" tools/OverlayBenchmark.java create "$dir/sample.gdb" 1
java -cp "$cp" tools/OverlayBenchmark.java update "$dir/sample.gdb" managed
# Repeat on a fresh database with "strict" to compare the full scans.
```

Append preserves OBJECTIDs, deleted slots, field definitions and coordinate precision.
Version-3 tables with 4/5/6-byte offsets and UTF-8/UTF-16 strings are supported. Field
metadata exposes typed constant `defaultValue()` values. The low-level writer expects
all attribute values; applying defaults and checking domain membership remain caller
responsibilities. Existing spatial indexes are rebuilt from all stored geometries;
`false` only suppresses creation of a missing index. Empty appends leave data unchanged.

Core and JDBC maintain single-column v1 attribute indexes for INT16, INT32,
INT64 and text. This includes the append API used by Hop. An unknown, missing
or unsupported ATX file blocks the edit. Index creation through SQL still requires JDBC.
Managed GlobalIDs, subtypes, attribute
rules, attachments, controller memberships and complex relationships on edited datasets
are rejected. Unmodified datasets are copied unchanged. JDBC supports indexed updates and deletes. Registered area and length fields are calculated from the stored geometry. Equivalent existing
domains and relationships can be reused; conflicting definitions are rejected.
