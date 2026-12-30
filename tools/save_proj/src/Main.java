import net.buildtheearth.terraminusminus.projection.*;
import net.buildtheearth.terraminusminus.projection.dymaxion.BTEDymaxionProjection;

/**
 * Standalone converter for a BTE Terra world:
 *   block coords  <->  lat / lon
 * Uses the vendored projection classes with the exact settings from
 * bte_generator_settings.json5: scale 7318261.522857145, vertical flip.
 */
public class Main {
    static final double SCALE = 7318261.522857145;
    static final BTEDymaxionProjection P = new BTEDymaxionProjection();

    static double[] toGeo(double bx, double bz) throws Exception {
        // scale, then flip vertical
        double[] g = P.toGeo(bx / SCALE, -bz / SCALE);
        return new double[]{ g[1], g[0] };   // [lat, lon]
    }

    static double[] fromGeo(double lat, double lon) throws Exception {
        double[] p = P.fromGeo(lon, lat);
        return new double[]{ p[0] * SCALE, -p[1] * SCALE };  // [blockX, blockZ]
    }

    public static void main(String[] a) throws Exception {
        if (a.length >= 1 && a[0].equals("in")) {
            for (int i = 1; i + 1 < a.length; i += 2) {
                double bx = Double.parseDouble(a[i]), bz = Double.parseDouble(a[i + 1]);
                double[] g = toGeo(bx, bz);
                System.out.printf("block %.0f,%.0f  ->  lat %.6f  lon %.6f%n", bx, bz, g[0], g[1]);
            }
        } else {
            for (int i = 0; i + 1 < a.length; i += 2) {
                double lat = Double.parseDouble(a[i]), lon = Double.parseDouble(a[i + 1]);
                double[] b = fromGeo(lat, lon);
                System.out.printf("lat %.6f lon %.6f  ->  block %.0f,%.0f%n", lat, lon, b[0], b[1]);
            }
        }
    }
}
