import ch.so.agi.filegdb.FileGeodatabase;
import ch.so.agi.filegdb.IntegrityMode;
import ch.so.agi.filegdb.table.FileGdbField;
import ch.so.agi.filegdb.write.TableDefinition;
import java.nio.file.*;
import java.util.*;

/** Standalone synthetic workload. Always use a disposable local directory. */
class OverlayBenchmark {
  static long bytes(Path root) throws Exception {
    long bytes = 0;
    try (var paths = Files.walk(root)) {
      for (var path : paths.filter(Files::isRegularFile).toList()) bytes += Files.size(path);
    }
    return bytes;
  }

  static void create(Path target, int gib) throws Exception {
    if (Files.getFileStore(target.getParent()).getUsableSpace() < (gib + 5L) << 30)
      throw new IllegalArgumentException("Insufficient free space");
    var random = new SplittableRandom(67);
    var payload = new byte[256 * 1024];
    try (var db = FileGeodatabase.create(target)) {
      try (var table =
          db.createTable(
              TableDefinition.builder("counter").field(FileGdbField.integer("n")).build())) {
        table.write(new Object[] {1L});
      }
      for (int i = 0; i < gib; i++) {
        try (var table =
            db.createTable(
                TableDefinition.builder("tiles" + i)
                    .field(FileGdbField.integer("tile_id"))
                    .field(FileGdbField.binary("payload"))
                    .build())) {
          for (int tile = 0; tile < 4096; tile++) {
            random.nextBytes(payload);
            table.write(new Object[] {(long) tile, payload});
          }
        }
        System.out.println("Written GiB: " + (i + 1));
      }
    }
  }

  static void update(Path target, IntegrityMode mode) throws Exception {
    Path work = target.resolveSibling("." + target.getFileName() + ".filegdb4j-work.gdb");
    long total = bytes(target);
    long start = System.nanoTime();
    long opened, staged, initial, written;
    try (var edit = FileGeodatabase.edit(target, mode)) {
      opened = System.nanoTime();
      initial = bytes(work);
      try (var writer = edit.database().appendRows("counter")) {
        writer.write(new Object[] {2L});
      }
      staged = bytes(work);
      written = System.nanoTime();
      edit.commit();
    }
    long done = System.nanoTime();
    try (var db = FileGeodatabase.open(target);
        var counter = db.table("counter");
        var tiles = db.table("tiles0")) {
      if (counter.rowCount() != 2
          || ((Number) counter.read(2).get("n")).longValue() != 2
          || tiles.rowCount() != 4096
          || ((byte[]) tiles.read(1).get("payload")).length != 262144)
        throw new AssertionError("Unexpected rows");
    }
    System.out.printf(
        Locale.ROOT,
        "%s,%d,%d,%d,%.3f,%.3f,%.3f%n",
        mode,
        total,
        initial,
        staged,
        (opened - start) / 1e9,
        (written - opened) / 1e9,
        (done - written) / 1e9);
  }

  public static void main(String[] args) throws Exception {
    var dir = Path.of(args[1]).toAbsolutePath().normalize();
    switch (args[0]) {
      case "create" -> create(dir, Integer.parseInt(args[2]));
      case "update" ->
          update(
              dir,
              args.length > 2
                  ? IntegrityMode.valueOf(args[2].toUpperCase(Locale.ROOT))
                  : IntegrityMode.MANAGED);
      default ->
          throw new IllegalArgumentException(
              "create new.gdb GiB | update disposable.gdb [managed|strict]");
    }
  }
}
