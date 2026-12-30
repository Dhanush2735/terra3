// ============================================================
// FILE: RegionConfidence.java
//
// M5 continued: confidence is measured PER REGION, because the
// model does not work equally well everywhere and pretending it
// does is the failure this whole project keeps running into.
//
// THE MEASUREMENTS (CaseAudit --calibration, 75/25 split, share
// of held-out buildings whose true year is within 10 years of the
// year the model showed):
//
//   central Munich .............. 0.38   (132 buildings)
//   Tokyo/Kyoto/Seoul/Istanbul/Taipei ... 0.39   (103 buildings)
//   Sao Paulo/Buenos Aires/Cape Town/Mexico City/Lima ... 0.12   (43 buildings)
//
// The third row is the important one. In Latin America and Africa
// the cohort model is WORSE than the simple per-building rule on
// per-building accuracy (12 % vs 21 % within 10 years, leave-one-
// out), because those cities mix colonial churches with 2010s
// towers and almost no building carries a date to anchor on.
//
// So a modelled structure in that region is labelled with the
// confidence it has actually earned — and a player looking at the
// numbers can see where the model stops being useful. Anything
// outside the measured boxes gets the lowest measured value, not
// the European one.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

public final class RegionConfidence {

    private RegionConfidence() {}

    /** Measured in central Munich: within 10 years 38 % of the time. */
    public static final double EUROPE   = 0.38;
    /** Measured on Tokyo/Kyoto/Seoul/Istanbul/Taipei: 39 %. */
    public static final double EAST_ASIA = 0.39;
    /** Measured on Sao Paulo/Buenos Aires/Cape Town/Mexico City/Lima: 12 %. */
    public static final double LATAM_AFRICA = 0.12;
    /** Nowhere measured yet. Lower than every measured region on purpose. */
    public static final double UNMEASURED = 0.10;

    /** Rough boxes, deliberately generous — they gate a confidence label, not a decision. */
    public static double conf(double lat, double lon) {
        if (lat >= 35 && lat <= 60 && lon >= -10 && lon <= 40) return EUROPE;
        if (lat >= 20 && lat <= 46 && lon >= 100 && lon <= 146) return EAST_ASIA;
        if (lat >= -40 && lat <= 33 && lon >= -120 && lon <= -34) return LATAM_AFRICA;
        if (lat >= -35 && lat <= 33 && lon >= -20 && lon <= 52) return LATAM_AFRICA;
        return UNMEASURED;
    }

    public static String name(double lat, double lon) {
        double c = conf(lat, lon);
        if (c == EUROPE) return "europe";
        if (c == EAST_ASIA) return "east-asia";
        if (c == LATAM_AFRICA) return "latam-africa";
        return "unmeasured";
    }
}
