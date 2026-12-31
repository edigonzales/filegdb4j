package ch.so.agi.filegdb.write;

import ch.so.agi.filegdb.geometry.*;

/** Extent of stored (quantized) coordinates, including extrema between curve vertices. */
final class TableExtent {
  double minX = Double.NaN;
  double minY = Double.NaN;
  double maxX = Double.NaN;
  double maxY = Double.NaN;
  double minZ = Double.NaN;
  double maxZ = Double.NaN;
  double minM = Double.NaN, maxM = Double.NaN;

  void reset() {
    minX = minY = maxX = maxY = minZ = maxZ = minM = maxM = Double.NaN;
  }

  void add(FileGdbGeometry geometry) {
    if (geometry instanceof FileGdbPoint point) include(point);
    else if (geometry instanceof FileGdbMultiPoint points) points.points().forEach(this::include);
    else if (geometry instanceof FileGdbPolyline line) line.parts().forEach(this::part);
    else if (geometry instanceof FileGdbPolygon polygon) polygon.parts().forEach(this::part);
    Envelope bounds = GeometryBounds.of(geometry);
    if (bounds != null) {
      include(new FileGdbPoint(bounds.xMin(), bounds.yMin()));
      include(new FileGdbPoint(bounds.xMax(), bounds.yMax()));
    }
  }

  private void part(FileGdbPart part) {
    part.points().forEach(this::include);
  }

  private void include(FileGdbPoint point) {
    if (Double.isNaN(point.x()) || Double.isNaN(point.y())) {
      return;
    }
    minX = Double.isNaN(minX) ? point.x() : Math.min(minX, point.x());
    minY = Double.isNaN(minY) ? point.y() : Math.min(minY, point.y());
    maxX = Double.isNaN(maxX) ? point.x() : Math.max(maxX, point.x());
    maxY = Double.isNaN(maxY) ? point.y() : Math.max(maxY, point.y());
    if (point.m() != null && Double.isFinite(point.m())) {
      minM = Double.isNaN(minM) ? point.m() : Math.min(minM, point.m());
      maxM = Double.isNaN(maxM) ? point.m() : Math.max(maxM, point.m());
    }
    if (point.z() != null && Double.isFinite(point.z())) {
      minZ = Double.isNaN(minZ) ? point.z() : Math.min(minZ, point.z());
      maxZ = Double.isNaN(maxZ) ? point.z() : Math.max(maxZ, point.z());
    }
  }
}
