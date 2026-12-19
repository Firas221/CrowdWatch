package crowdwatch.core;

import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;

/**
 * The venue's crowd-level rules: the three occupancy thresholds and the three density limits, and how an area's
 * count becomes a level (the more dangerous of percentage and density, with hysteresis on the way down).
 */
final class CrowdLevels {
    // MODERATE / HIGH / CRITICAL start percentages, copied from the venue
    private int[] thresholds = {50, 75, 90};
    // people per m2 for MODERATE, HIGH, CRITICAL (areas with a size)
    private double[] density = {2.0, 4.0, 5.0};

    int[] thresholds() {
        return thresholds;
    }

    double[] density() {
        return density;
    }

    void setThresholds(int[] t) {
        thresholds = t.clone();
    }

    void setDensity(double[] d) {
        density = d.clone();
    }

    /**
     * Converts an occupancy percentage to a crowd level. For the sample airport (60/80/95): below 60 LOW, 60-79
     * MODERATE, 80-94 HIGH, 95 and above CRITICAL.
     */
    CrowdLevel forPercent(int percent) {
        if (percent >= thresholds[2]) return CrowdLevel.CRITICAL;
        if (percent >= thresholds[1]) return CrowdLevel.HIGH;
        if (percent >= thresholds[0]) return CrowdLevel.MODERATE;
        return CrowdLevel.LOW;
    }

    /** The level from people per square metre (LOW if the area's size is not known). */
    CrowdLevel forDensity(Area a) {
        double d = a.density();
        if (a.sizeM2 <= 0) return CrowdLevel.LOW;
        if (d >= density[2]) return CrowdLevel.CRITICAL;
        if (d >= density[1]) return CrowdLevel.HIGH;
        if (d >= density[0]) return CrowdLevel.MODERATE;
        return CrowdLevel.LOW;
    }

    /**
     * The new level for an area's count, with hysteresis: a level only drops once the occupancy is at least {@code
     * hysteresisPercent} points below the threshold of the current level (or, with a size, the density is more than
     * 5% below its limit), so a count hovering at a boundary does not flip the level on every reading. Rising is
     * immediate.
     */
    CrowdLevel next(Area a, int hysteresisPercent) {
        // during a scheduled event the area's thresholds are lower: the same as a higher percentage
        int pct = a.percent() + a.thresholdOffset;
        CrowdLevel byDensity = forDensity(a);
        CrowdLevel next = forPercent(pct);
        if (byDensity.compareTo(next) > 0) next = byDensity; // the more dangerous of the two
        if (next.compareTo(a.level) >= 0 || a.level == CrowdLevel.LOW) return next;
        int threshold = thresholds[a.level.ordinal() - 1]; // MODERATE -> thresholds[0], HIGH -> [1], CRITICAL -> [2]
        boolean holdByPercent = pct > threshold - hysteresisPercent;
        boolean holdByDensity = a.sizeM2 > 0 && a.density() > density[a.level.ordinal() - 1] * 0.95;
        return holdByPercent || holdByDensity ? a.level : next;
    }

    /** @return the percentage at which the area becomes CRITICAL, after any event offset */
    int criticalPercent(Area a) {
        return thresholds[2] - a.thresholdOffset;
    }
}
