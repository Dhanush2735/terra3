package net.buildtheearth.terraminusminus.projection;

/** Minimal local copy of the interface (jackson plumbing stripped). */
public interface GeographicProjection {
    double[] toGeo(double x, double y) throws OutOfProjectionBoundsException;
    double[] fromGeo(double longitude, double latitude) throws OutOfProjectionBoundsException;
    boolean upright();
    double[] bounds();
    double metersPerUnit();
}
