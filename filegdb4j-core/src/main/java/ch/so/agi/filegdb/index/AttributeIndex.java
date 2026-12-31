package ch.so.agi.filegdb.index;

import ch.so.agi.filegdb.WriterLock;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_16LE;

import ch.so.agi.filegdb.table.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Single-column FileGDB v1 index. The caller rechecks the full predicate on candidate rows. */
public record AttributeIndex(String name, String field, FileGdbFieldType type) {
  /** Index names are file components and must not contain path separators. */
  public AttributeIndex {
    if (!name.matches("[\\p{L}0-9_]+")) throw new IllegalArgumentException("Invalid index name");
    Objects.requireNonNull(field);
    Objects.requireNonNull(type);
  }

  // Each 4 KiB page starts with next-page and key count. The third word is
  // reserved on leaves, or holds the first child on branches. The fixed-size
  // ID area precedes all keys, even when the page is only partially filled.
  private static final int PAGE = 4096;
  private static final int HEADER = 12;

  private static int capacity(int width) {
    return (PAGE - HEADER) / (Integer.BYTES + width);
  }

  private static final int TRAILER = 22;

  private static Path sibling(Path table, String suffix) {
    return table.resolveSibling(table.getFileName().toString().replace(".gdbtable", suffix));
  }

  Path path(Path table) {
    return sibling(table, "." + name + ".atx");
  }

  private static String string(ByteBuffer b) throws IOException {
    int n = b.getInt();
    if (n < 0 || n > b.remaining() / 2) throw new IOException("Invalid index descriptor");
    byte[] data = new byte[2 * n];
    b.get(data);
    return new String(data, UTF_16LE);
  }

  /** Reads usable native attribute index descriptors for query planning. */
  public static List<AttributeIndex> read(FileGdbTable table) throws IOException {
    return read(table, false);
  }

  private static List<AttributeIndex> read(FileGdbTable table, boolean forEdit) throws IOException {
    Path file = sibling(table.path(), ".gdbindexes");
    if (!Files.exists(file)) return List.of();
    try {
      return descriptors(table, file, forEdit);
    } catch (BufferUnderflowException ex) {
      throw new IOException("Invalid index catalog " + file, ex);
    }
  }

  private static List<AttributeIndex> descriptors(FileGdbTable table, Path file, boolean forEdit)
      throws IOException {
    var indexes = new ArrayList<AttributeIndex>();
    var b = ByteBuffer.wrap(Files.readAllBytes(file)).order(LITTLE_ENDIAN);
    int count = b.getInt();
    if (count < 0 || count > 65535) throw new IOException("Unsupported index catalog " + file);
    for (int i = 0; i < count; i++) {
      String name = string(b);
      b.getShort();
      int flags = b.getInt();
      b.getShort();
      int columns = b.getInt();
      String field = string(b);
      b.getShort();
      if (flags != 2) continue;
      var f = table.field(field).orElse(null);
      if (columns == 1 && name.matches("[\\p{L}0-9_]+") && f != null) {
        var ix = new AttributeIndex(name, field, f.type());
        if (ix.width() != 0 && Files.isRegularFile(ix.path(table.path()))) {
          indexes.add(ix);
          continue;
        }
      }
      if (forEdit) throw new IOException("Missing or unsupported attribute index " + name);
    }
    return indexes;
  }

  private int width() {
    return switch (type) {
      case INT16 -> 2;
      case INT32 -> 4;
      case INT64 -> 8;
      case STRING -> 160;
      default -> 0;
    };
  }

  private static ByteBuffer read(FileChannel channel, long offset, int length) throws IOException {
    var b = ByteBuffer.allocate(length).order(LITTLE_ENDIAN);
    while (b.hasRemaining()) {
      if (channel.read(b, offset + b.position()) < 0) throw new EOFException("Incomplete ATX");
    }
    return b.flip();
  }

  private static String prefix(String value, int width) {
    return (value + " ".repeat(width / 2)).substring(0, width / 2);
  }

  private int compare(ByteBuffer b, int width, int pos, Object key) {
    int offset = HEADER + 4 * capacity(width) + pos * width;
    if (type == FileGdbFieldType.STRING)
      return new String(b.array(), offset, width, UTF_16LE).compareTo(prefix((String) key, width));
    long v =
        switch (width) {
          case 2 -> b.getShort(offset);
          case 4 -> b.getInt(offset);
          default -> b.getLong(offset);
        };
    return Long.compare(v, ((Number) key).longValue());
  }

  /** Checks the descriptors and all matching files before opening a writer. */
  public static List<AttributeIndex> forEdit(FileGdbTable table, Runnable cancellation)
      throws IOException {
    Path path = table.path();
    var known = new HashSet<Path>();
    var indexes = read(table, true);
    for (var index : indexes) {
      if (!known.add(index.path(path))) throw new IOException("Duplicate index " + index.name);
      index.lookup(path, null, null, false, cancellation);
    }
    String prefix =
        path.getFileName().toString().replace(".gdbtable", ".").toLowerCase(Locale.ROOT);
    try (var files = Files.newDirectoryStream(path.getParent())) {
      for (Path file : files) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.startsWith(prefix) && name.endsWith(".atx") && !known.contains(file))
          throw new IOException("Attribute indexes include an unknown file: " + file);
      }
    }
    return indexes;
  }

  /** Returns candidate object identifiers in key order. Recheck the full predicate. */
  public List<Long> lookup(Path table, Object lower, Object upper) throws IOException {
    return lookup(table, lower, upper, true, () -> {});
  }

  private List<Long> lookup(
      Path table, Object lower, Object upper, boolean collect, Runnable cancellation)
      throws IOException {
    try (var file = FileChannel.open(path(table))) {
      long end = file.size() - TRAILER;
      if (end < PAGE || end % PAGE != 0) throw new IOException("Unsupported ATX layout");
      var trailer = read(file, end, TRAILER);
      int width = trailer.get(0) & 255, depth = trailer.getInt(6);
      if (trailer.getInt(18) != 1
          || depth < 1
          || depth > 4
          || width == 0
          || (type == FileGdbFieldType.STRING ? width % 2 != 0 || width > 160 : width != width()))
        throw new IOException("Unsupported ATX type or version");
      var ids = new ArrayList<Long>();
      int page = 1;
      long remaining = end / PAGE;
      while (page != 0) {
        cancellation.run();
        if (page < 1 || page > end / PAGE || --remaining < 0)
          throw new IOException("Invalid ATX link");
        var b = read(file, (page - 1L) * PAGE, PAGE);
        int count = b.getInt(4);
        if (count < 0 || count > capacity(width)) throw new IOException("Invalid ATX page");
        int i = 0;
        while (i < count && lower != null && compare(b, width, i, lower) < 0) i++;
        if (depth > 1) {
          page = b.getInt(8 + i * 4);
          if (page == 0) throw new IOException("Missing ATX child");
          depth--;
          continue;
        }
        for (; i < count; i++) {
          if (upper != null && compare(b, width, i, upper) > 0) return ids;
          if (collect) ids.add(Integer.toUnsignedLong(b.getInt(12 + i * 4)));
        }
        page = b.getInt(0);
      }
      return ids;
    }
  }

  private static void descriptor(ByteBuffer out, String name, int flags, String field) {
    out.putInt(name.length()).put(name.getBytes(UTF_16LE)).putShort((short) 0);
    out.putInt(flags).putShort((short) (flags == 16 ? -1 : 0)).putInt(1);
    out.putInt(field.length()).put(field.getBytes(UTF_16LE)).putShort((short) 0);
  }

  /** Adds one v1 index in a private writable workspace. */
  public void create(FileGdbTable table, Runnable cancellation) throws IOException {
    try (var lock = WriterLock.component(table.path(), cancellation)) {
      create(table, cancellation, lock);
    }
  }

  private void create(FileGdbTable table, Runnable cancellation, WriterLock lock) throws IOException {
    if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,15}") || width() == 0)
      throw new IOException("Unsupported FileGDB index " + name + " on " + type);
    if (Files.exists(path(table.path()))
        || read(table, true).stream()
            .anyMatch(i -> i.name.equalsIgnoreCase(name) || i.field.equalsIgnoreCase(field)))
      throw new IOException("Duplicate FileGDB index " + name);
    Path file = sibling(table.path(), ".gdbindexes");
    byte[] old = Files.exists(file) ? Files.readAllBytes(file) : new byte[0];
    var out = ByteBuffer.allocate(old.length + 2048).order(LITTLE_ENDIAN);
    if (old.length == 0) {
      out.putInt(table.isFeatureClass() ? 3 : 2);
      descriptor(out, "FDO_OBJECTID", 16, table.fields().get(table.objectIdFieldIndex()).name());
      if (table.isFeatureClass()) descriptor(out, "FDO_SHAPE", 4, table.geomField().name());
    } else {
      out.put(old);
      out.putInt(0, out.getInt(0) + 1);
    }
    descriptor(out, name, 2, field);
    rebuild(table, cancellation, lock);
    Files.write(file, Arrays.copyOf(out.array(), out.position()));
  }

  private record Entry(Object key, int id) implements Comparable<Entry> {
    public int compareTo(Entry other) {
      int order =
          key instanceof String s
              ? s.compareTo((String) other.key)
              : Long.compare(((Number) key).longValue(), ((Number) other.key).longValue());
      return order != 0 ? order : Integer.compare(id, other.id);
    }
  }

  private void key(ByteBuffer b, Object v) {
    switch (type) {
      case STRING -> b.put(((String) v).getBytes(UTF_16LE));
      case INT16 -> b.putShort(((Number) v).shortValue());
      case INT32 -> b.putInt(((Number) v).intValue());
      case INT64 -> b.putLong(((Number) v).longValue());
      default -> throw new IllegalStateException();
    }
  }

  /** Rebuilds from live rows. Bound both the sort buffer and the number of open runs. */
  public void rebuild(FileGdbTable table, Runnable cancellation) throws IOException {
    try (var lock = WriterLock.component(table.path(), cancellation)) {
      rebuild(table, cancellation, lock);
    }
  }

  /** Rebuild under the lock of an already open database writer. */
  public void rebuild(FileGdbTable table, Runnable cancellation, WriterLock lock) throws IOException {
    lock.requireComponent(table.path());
    if (width() == 0 || table.field(field).map(FileGdbField::type).orElse(null) != type)
      throw new IOException("Incompatible index field " + field);
    Path target = path(table.path());
    Path work = Files.createTempDirectory(target.getParent(), ".atx-sort-");
    try {
      var buffer = new ArrayList<Entry>();
      var runs = new ArrayList<Path>();
      int count = 0;
      for (var row : table) {
        cancellation.run();
        Object value = row.get(field);
        if (value == null) continue;
        if (value instanceof String text) value = prefix(text, width());
        buffer.add(new Entry(value, Math.toIntExact(row.objectId())));
        count = Math.incrementExact(count);
        if (buffer.size() == 8192) runs.add(spill(work, buffer));
      }
      Path result = work.resolve("index");
      try (var pages =
          FileChannel.open(result, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        Level leaves = new Level(pages, count, true, 1);
        if (runs.isEmpty()) {
          Collections.sort(buffer);
          for (var e : buffer) leaves.add(e);
        } else {
          if (!buffer.isEmpty()) runs.add(spill(work, buffer));
          while (runs.size() > 32) {
            var next = new ArrayList<Path>();
            for (int i = 0; i < runs.size(); i += 32) {
              var group = runs.subList(i, Math.min(i + 32, runs.size()));
              Path merged = Files.createTempFile(work, "merged", ".bin");
              try (var out = output(merged)) {
                merge(group, e -> write(out, e), cancellation);
                out.writeInt(0);
              }
              next.add(merged);
              for (Path run : group) Files.delete(run);
            }
            runs = next;
          }
          merge(runs, leaves::add, cancellation);
        }
        if (count == 0) leaves.emit();
        if (leaves.remaining != 0 || !leaves.entries.isEmpty())
          throw new IOException("Incomplete ATX run");
        var trailer = ByteBuffer.allocate(TRAILER).order(LITTLE_ENDIAN);
        trailer
            .put((byte) width())
            .put((byte) (type == FileGdbFieldType.STRING ? 32 : 64))
            .putInt(1)
            .putInt(leaves.depth)
            .putInt(count)
            .putInt(0)
            .putInt(1)
            .flip();
        pages.position(pages.size());
        while (trailer.hasRemaining()) pages.write(trailer);
      }
      cancellation.run();
      Files.move(result, target, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      try (var files = Files.newDirectoryStream(work)) {
        for (Path file : files) Files.deleteIfExists(file);
      }
      Files.delete(work);
    }
  }

  // Each level buffers a single page. Precompute the root-first page numbers,
  // then stream leaves and propagate only their high keys up the tree.
  private final class Level {
    final FileChannel file;
    final boolean leaf;
    final int depth, start, pages, fanout;
    final Level parent;
    final List<Entry> entries = new ArrayList<>();
    int remaining, emitted;

    Level(FileChannel file, int total, boolean leaf, int level) throws IOException {
      if (level > 4) throw new IOException("ATX depth exceeds four levels");
      this.file = file;
      this.leaf = leaf;
      remaining = total;
      fanout = capacity(width()) + (leaf ? 0 : 1);
      pages = Math.max(1, Math.ceilDiv(total, fanout));
      parent = pages == 1 ? null : new Level(file, pages, false, level + 1);
      start = parent == null ? 1 : parent.start + parent.pages;
      depth = parent == null ? level : parent.depth;
    }

    void add(Entry entry) throws IOException {
      entries.add(entry);
      // A branch requires at least two children. Avoid a final singleton.
      int size = !leaf && remaining == fanout + 1 ? fanout - 1 : Math.min(remaining, fanout);
      if (entries.size() == size) emit();
    }

    void emit() throws IOException {
      int number = start + emitted++;
      var page = ByteBuffer.allocate(PAGE).order(LITTLE_ENDIAN);
      int keys = entries.size() - (leaf ? 0 : 1);
      page.putInt(emitted < pages ? number + 1 : 0).putInt(keys);
      if (leaf) page.putInt(0);
      for (var entry : entries) page.putInt(entry.id);
      page.position(HEADER + capacity(width()) * Integer.BYTES);
      for (int i = 0; i < keys; i++) key(page, entries.get(i).key);
      page.rewind();
      file.position((number - 1L) * PAGE);
      while (page.hasRemaining()) file.write(page);
      if (parent != null) parent.add(new Entry(entries.getLast().key, number));
      remaining -= entries.size();
      entries.clear();
    }
  }

  private static DataOutputStream output(Path path) throws IOException {
    return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)));
  }

  private Path spill(Path work, List<Entry> entries) throws IOException {
    Collections.sort(entries);
    Path run = Files.createTempFile(work, "run", ".bin");
    try (var out = output(run)) {
      for (var entry : entries) write(out, entry);
      out.writeInt(0);
    }
    entries.clear();
    return run;
  }

  private void write(DataOutputStream out, Entry entry) throws IOException {
    out.writeInt(entry.id);
    if (entry.key instanceof String s) out.writeUTF(s);
    else out.writeLong(((Number) entry.key).longValue());
  }

  @FunctionalInterface
  private interface Sink {
    void add(Entry entry) throws IOException;
  }

  private record Head(Entry entry, DataInputStream stream) {}

  private void merge(List<Path> runs, Sink sink, Runnable cancellation) throws IOException {
    var queue = new PriorityQueue<Head>(Comparator.comparing(Head::entry));
    var streams = new ArrayList<DataInputStream>();
    try {
      for (Path run : runs) {
        var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(run)));
        streams.add(in);
        queue.add(new Head(next(in), in));
      }
      while (!queue.isEmpty()) {
        cancellation.run();
        var head = queue.remove();
        sink.add(head.entry);
        var in = head.stream;
        Entry next = next(in);
        if (next != null) queue.add(new Head(next, in));
      }
    } finally {
      for (var in : streams) in.close();
    }
  }

  private Entry next(DataInputStream in) throws IOException {
    int id = in.readInt();
    if (id == 0) return null; // End marker. FileGDB object IDs start at one.
    Object key = type == FileGdbFieldType.STRING ? in.readUTF() : in.readLong();
    return new Entry(key, id);
  }
}
