# FileGDB JDBC

This Java 21+ driver uses H2 2.3.232 to plan SQL over filegdb4j tables. The directory remains
the row store. The JDBC module is optional for users of the Java 8 core and geometry APIs.
It has no INTERLIS, native FileGDB or GDAL runtime dependency. This is a development build.

## Try it

Build with `./gradlew :filegdb4j-jdbc:driverZip`. Extract the ZIP in
`filegdb4j-jdbc/build/distributions` and run the example from that directory with a **new** path.

```sh
java -cp '*' Example.java /tmp/parcels.gdb
```

This creates an indexed table, inserts one row, reopens it and prints `9007199254740993 Brücke`.
Include every JAR from the ZIP on your application classpath. JDBC service discovery registers
`ch.so.agi.filegdb.jdbc.FileGdbDriver`. Open an existing local directory with
`DriverManager.getConnection("jdbc:filegdb:/data/survey.gdb")`. Pass options as JDBC properties.

| Property | Default | Effect |
| --- | --- | --- |
| `create` | false | Require a new path and initialise an empty catalog in the private workspace |
| `busy_timeout` | 5000 | Writer lock timeout in milliseconds, including recovery. Zero tries once. |
| `exclusive` | false | Acquire the writer lock before reading the existing catalog |
| `readOnly` | false | Disallow writes and recovery. Incompatible with create or exclusive |

Use trusted SQL and trusted local directories only. Close external applications before editing.
Reserve disk space beside the target for a full working copy. Atomic directory moves on the same
filesystem are required. The driver serialises writers and checks for changes before publishing.
Readers can see the last committed directory while a writer works. Close and reopen after external
schema changes. There is no cross-process snapshot isolation or distributed transaction manager.

## Transactions and SQL

For bulk writes call `setAutoCommit(false)`, then `commit()` or `rollback()`. An execution failure
in manual mode requires rollback. Closing discards uncommitted work. Recreate statements after
rolling back DDL. Auto-commit can copy an existing directory per write. A writable open resolves
an interrupted commit from the adjacent journal. Keep all recovery files together.

Use explicit insert column lists and omit the generated OBJECTID. Supported operations include
SELECT, joins, grouping, paging, prepared DML batches, CREATE TABLE, CREATE INDEX and DROP TABLE
for standalone datasets. One command per execution. Savepoints, ALTER TABLE, DROP INDEX,
stored procedures and general JDBC conformance are outside this version.
Use `getPrimaryKeys` and `getIndexInfo` for physical keys. Other metadata may reflect H2 capabilities.
Avoid relying on SQL constraints beyond physical nullability, type checks and assigned domains.
Use `connection.unwrap(FileGdbCatalog.class)` for domains and simple or explicitly mapped
relationship classes. A field uses `VARCHAR(10) COMMENT 'DOMAIN:LandUse'` after registering LandUse.

```sql
CREATE TABLE plots(code BIGINT, shape VARBINARY COMMENT 'FILEGDB:POLYGON:2056:2:true:true');
CREATE INDEX ix_plots ON plots(code);
```

The geometry comment selects family, EPSG, dimensions, automatic measurements and spatial index.
Bind SQL/MM WKB with `setBytes`. One geometry column per table. The optional suffix `:rings`,
as in `FILEGDB:CURVEPOLYGON:2056:2:true:true:rings`, requests a nullable binary field
`T_RingOrder` for polygons. Its field alias identifies the versioned direction vector.
It records which rings had to be reversed for FileGDB. External writers that restructure
rings should clear this field. Without a matching vector, reads return standard WKB winding.

The offline catalogue covers 3,919 horizontal EPSG codes. Unknown codes fail before creation.
`generate_crs.py` rebuilds the additional entries from PROJ with GDAL and checks the Esri WKT1
round trip. See `META-INF/EPSG-NOTICE` for provenance. The driver does not reproject coordinates.
Measurements are planar in CRS units.
Area and length use registered fields, including circular arcs. Existing business fields with the
same name remain distinct. Managed GlobalIDs and editor tracking prevent editing.

Attribute indexes use single-column v1 ATX for INT16, INT32, INT64 and text. Use ASCII index names
of up to 16 characters starting with a letter. Equality lookups recheck text prefix candidates.
For a modified table, the first integer equality probe builds a transaction-local map of
keys to object IDs. Subsequent changes update this map until flush or rollback. Text and range
queries on modified tables use scans. Rebuilds sort keys in memory at flush time, with up to
four tree levels. Candidate lists also need heap. Unsupported index variants can prevent edits.
Inspect physical access counts with `connection.unwrap(FileGdbDriver.Statistics.class)`.

## Verification and dependencies

Run `./gradlew -PtestJavaVersion=25 :filegdb4j-jdbc:gdalTest` with GDAL 3.13.3, ogrinfo and
Python osgeo on PATH for the independent checks. The regular JDBC test task runs Java checks.
No ArcGIS runtime was used. The H2 integration depends on internal APIs. Re-run the complete
driver suite before changing versions. [H2 source](https://github.com/h2database/h2database/tree/version-2.3.232)
and the H2, PROJ and filegdb4j notices are referenced or included in the distribution.
