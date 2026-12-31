package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.geometry.*;
import java.io.*;
import java.nio.*;
import java.util.*;

/** SQL/MM WKB boundary. FileGDB stores flat rings and segments indexed by their starting vertex. */
final class ShapeBinary {
  private final GeometryFieldDefinition field;
  private final String type;
  private final BitSet flipped = new BitSet();

  // The trailing bit carries the ring count, including an all-zero direction vector.
  byte[] ringDirections(int count) {
    var bits = (BitSet) flipped.clone();
    bits.set(count);
    return bits.toByteArray();
  }

  private final ByteArrayOutputStream output = new ByteArrayOutputStream();
  private final ByteBuffer number = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);

  ShapeBinary(GeometryFieldDefinition field) {
    this.field = field;
    String alias = field.alias();
    type = alias != null && alias.startsWith("FILEGDB:") ? alias.split(":")[1] : "";
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("Invalid or incompatible FileGDB WKB");
  }

  private int header(ByteBuffer input) {
    int order = input.get();
    require(order == 0 || order == 1);
    input.order(order == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
    int kind = input.getInt();
    require(kind / 1000 == dimensions());
    return kind % 1000;
  }

  private int dimensions() {
    return (field.hasZ() ? 1 : 0) + (field.hasM() ? 2 : 0);
  }

  private FileGdbPoint point(ByteBuffer b) {
    return new FileGdbPoint(
        b.getDouble(),
        b.getDouble(),
        field.hasZ() ? b.getDouble() : null,
        field.hasM() ? b.getDouble() : null);
  }

  private static int count(ByteBuffer b) {
    int n = b.getInt();
    require(n >= 0 && n <= b.remaining());
    return n;
  }

  private FileGdbPart line(ByteBuffer b, int kind) {
    var points = new ArrayList<FileGdbPoint>();
    var curves = new ArrayList<FileGdbSegment>();
    int components = kind == 9 ? count(b) : 1;
    for (int i = 0; i < components; i++) {
      int component = kind == 9 ? header(b) : kind;
      require(component == 2 || component == 8);
      int n = count(b);
      require(n >= 2 && (component != 8 || n % 2 == 1));
      var first = point(b);
      if (points.isEmpty()) points.add(first);
      else require(first.equals(points.getLast()));
      for (int j = 1; j < n; j++) {
        if (component == 8) {
          var through = point(b);
          curves.add(
              new CircularArcSegment(points.size() - 1, through.x(), through.y(), false, false));
          j++;
        }
        points.add(point(b));
      }
    }
    return new FileGdbPart(points, curves);
  }

  private void polygon(ByteBuffer b, int kind, List<FileGdbPart> parts) {
    require(kind == 3 || kind == 10);
    int size = count(b);
    for (int i = 0; i < size; i++) {
      var ring = line(b, kind == 3 ? 2 : header(b));
      require(!ring.points().isEmpty() && ring.points().getFirst().equals(ring.points().getLast()));
      // FileGDB exterior rings run clockwise.
      if ((GeometryMeasures.of(ring).signedArea() > 0) == (i == 0)) {
        flipped.set(parts.size());
        ring = reverse(ring);
      }
      parts.add(ring);
    }
  }

  private static FileGdbPart reverse(FileGdbPart ring) {
    var reversed = new ArrayList<FileGdbSegment>();
    for (var segment : ring.segments().reversed()) {
      if (!(segment instanceof CircularArcSegment arc))
        throw new IllegalArgumentException("Unsupported WKB curve");
      reversed.add(
          new CircularArcSegment(
              ring.points().size() - 2 - arc.startPointIndex(),
              arc.interiorX(),
              arc.interiorY(),
              arc.byCenter(),
              arc.byCenter() && !arc.counterClockwise()));
    }
    return new FileGdbPart(ring.points().reversed(), reversed);
  }

  FileGdbGeometry decode(byte[] bytes) {
    var b = ByteBuffer.wrap(bytes);
    int kind = header(b);
    FileGdbGeometry result;
    switch (field.kind()) {
      case POINT -> {
        require(kind == 1);
        result = point(b);
      }
      case MULTIPOINT -> {
        require(kind == 4);
        var points = new ArrayList<FileGdbPoint>();
        for (int n = count(b); n > 0; n--) {
          require(header(b) == 1);
          points.add(point(b));
        }
        result = new FileGdbMultiPoint(points);
      }
      case LINE -> {
        var parts = new ArrayList<FileGdbPart>();
        if (kind == 5 || kind == 11)
          for (int n = count(b); n > 0; n--) parts.add(line(b, header(b)));
        else parts.add(line(b, kind));
        result = new FileGdbPolyline(parts);
      }
      case POLYGON -> {
        var parts = new ArrayList<FileGdbPart>();
        if (kind == 6 || kind == 12)
          for (int n = count(b); n > 0; n--) polygon(b, header(b), parts);
        else polygon(b, kind, parts);
        result = new FileGdbPolygon(parts);
      }
      default -> throw new IllegalArgumentException("Unsupported FileGDB geometry");
    }
    require(!b.hasRemaining());
    return result;
  }

  private void integer(int value) {
    output.write(number.putInt(0, value).array(), 0, 4);
  }

  private void ordinate(double value) {
    output.writeBytes(number.putDouble(0, value).array());
  }

  private void header(int kind) {
    output.write(1);
    integer(kind + 1000 * dimensions());
  }

  private void point(FileGdbPoint p) {
    ordinate(p.x());
    ordinate(p.y());
    if (field.hasZ()) ordinate(p.z());
    if (field.hasM()) ordinate(p.m());
  }

  private void line(FileGdbPart part, boolean compound, boolean includeHeader) {
    var points = part.points();
    if (!compound) {
      require(part.segments().isEmpty());
      if (includeHeader) header(2);
      integer(points.size());
      points.forEach(this::point);
      return;
    }
    header(9);
    var segments = new HashMap<Integer, CircularArcSegment>();
    for (var segment : part.segments()) {
      if (!(segment instanceof CircularArcSegment arc))
        throw new IllegalArgumentException("Unsupported WKB curve");
      segments.put(arc.startPointIndex(), arc);
    }
    int count = 0;
    for (int i = 0; i < points.size() - 1; i++)
      if (i == 0 || segments.containsKey(i) || segments.containsKey(i - 1)) count++;
    integer(count);
    for (int i = 0; i < points.size() - 1; ) {
      var arc = segments.get(i);
      if (arc == null) {
        int j = i + 1;
        while (j < points.size() - 1 && !segments.containsKey(j)) j++;
        header(2);
        integer(j - i + 1);
        for (int k = i; k <= j; k++) point(points.get(k));
        i = j;
      } else {
        var a = points.get(i);
        var b = points.get(i + 1);
        var mid =
            arc.byCenter()
                ? ArcGeometry.of(a, b, arc).point(.5)
                : new FileGdbPoint(arc.interiorX(), arc.interiorY());
        header(8);
        integer(3);
        point(a);
        point(
            new FileGdbPoint(
                mid.x(),
                mid.y(),
                field.hasZ() ? Double.NaN : null,
                field.hasM() ? Double.NaN : null));
        point(b);
        i++;
      }
    }
  }

  byte[] encode(FileGdbGeometry geometry) {
    return encode(geometry, null);
  }

  byte[] encode(FileGdbGeometry geometry, byte[] directions) {
    output.reset();
    if (geometry instanceof FileGdbPoint p) {
      header(1);
      point(p);
    } else if (geometry instanceof FileGdbMultiPoint mp) {
      header(4);
      integer(mp.points().size());
      for (var p : mp.points()) {
        header(1);
        point(p);
      }
    } else if (geometry instanceof FileGdbPolyline line) {
      boolean multi = type.startsWith("MULTI") || line.parts().size() != 1;
      boolean curves =
          type.contains("CURVE") || line.parts().stream().anyMatch(p -> !p.segments().isEmpty());
      if (multi) {
        header(curves ? 11 : 5);
        integer(line.parts().size());
      }
      for (var part : line.parts()) line(part, curves, true);
    } else if (geometry instanceof FileGdbPolygon polygon) {
      var groups = new ArrayList<List<FileGdbPart>>();
      for (var ring : polygon.parts()) {
        if (groups.isEmpty() || GeometryMeasures.of(ring).signedArea() < 0)
          groups.add(new ArrayList<>());
        groups.getLast().add(ring);
      }
      boolean multi = type.startsWith("MULTI") || groups.size() != 1;
      boolean curves =
          type.contains("CURVE")
              || type.equals("MULTISURFACE")
              || polygon.parts().stream().anyMatch(p -> !p.segments().isEmpty());
      if (multi) {
        header(curves ? 12 : 6);
        integer(groups.size());
      }
      var bits = directions == null ? new BitSet() : BitSet.valueOf(directions);
      boolean restore = bits.length() == polygon.parts().size() + 1;
      int index = 0;
      for (var rings : groups) {
        header(curves ? 10 : 3);
        integer(rings.size());
        // Foreign data has no direction vector. Return conventional WKB winding in that case.
        for (var ring : rings) {
          line(!restore || bits.get(index) ? reverse(ring) : ring, curves, curves);
          index++;
        }
      }
    } else throw new IllegalArgumentException("Unsupported WKB geometry");
    return output.toByteArray();
  }
}
