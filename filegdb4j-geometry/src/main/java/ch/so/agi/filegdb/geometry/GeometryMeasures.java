package ch.so.agi.filegdb.geometry;

import java.util.List;

/** Planar XY measurements in coordinate system units, including circular segments. */
public final class GeometryMeasures {
  private final double length;
  private final double signedArea;

  private GeometryMeasures(double length, double signedArea) {
    this.length = length;
    this.signedArea = signedArea;
  }

  public double length() {
    return length;
  }

  public double signedArea() {
    return signedArea;
  }

  public static GeometryMeasures of(FileGdbGeometry shape) {
    List<FileGdbPart> parts;
    if (shape instanceof FileGdbPolygon) parts = ((FileGdbPolygon) shape).parts();
    else if (shape instanceof FileGdbPolyline) parts = ((FileGdbPolyline) shape).parts();
    else throw new IllegalArgumentException("Expected a line or polygon");
    double length = 0, area = 0;
    for (FileGdbPart part : parts) {
      GeometryMeasures m = of(part);
      length += m.length;
      area += m.signedArea;
    }
    return new GeometryMeasures(length, area);
  }

  public static GeometryMeasures of(FileGdbPart part) {
    double length = 0, area = 0;
    List<FileGdbPoint> points = part.points();
    int curve = 0;
    for (int i = 0; i + 1 < points.size(); i++) {
      FileGdbPoint a = points.get(i), b = points.get(i + 1), origin = points.get(0);
      area +=
          ((a.x() - origin.x()) * (b.y() - origin.y())
                  - (a.y() - origin.y()) * (b.x() - origin.x()))
              / 2;
      if (curve < part.segments().size() && part.segments().get(curve).startPointIndex() == i) {
        FileGdbSegment segment = part.segments().get(curve++);
        if (!(segment instanceof CircularArcSegment))
          throw new IllegalArgumentException("Unsupported measured curve");
        ArcGeometry arc = ArcGeometry.of(a, b, (CircularArcSegment) segment);
        if (arc == null) throw new IllegalArgumentException("Degenerate circular arc");
        double sweep = arc.sweep();
        length += arc.radius() * Math.abs(sweep);
        area += arc.radius() * arc.radius() * (sweep - Math.sin(sweep)) / 2;
      } else {
        length += Math.hypot(b.x() - a.x(), b.y() - a.y());
      }
    }
    if (curve != part.segments().size())
      throw new IllegalArgumentException("Unordered curve segments");
    return new GeometryMeasures(length, area);
  }
}
