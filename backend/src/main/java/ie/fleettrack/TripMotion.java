package ie.fleettrack;

import java.time.Duration;

final class TripMotion {
    private static final double STOP_THRESHOLD_KMH = 3;
    private static final Duration MAX_INTERVAL = Duration.ofSeconds(TripHistory.GPS_GAP_SECONDS);
    enum Kind { DUPLICATE, GAP, UNKNOWN, STOPPED, MOVING, TRANSITION }

    static Kind classify(TripHistory.Point a, TripHistory.Point b) {
        Duration interval = Duration.between(a.time(),b.time());
        if (!interval.isPositive()) return Kind.DUPLICATE;
        if (b.signalGap() || interval.compareTo(MAX_INTERVAL) > 0) return Kind.GAP;
        if (a.speed() == null || b.speed() == null) return Kind.UNKNOWN;
        boolean aMoving = a.speed() > STOP_THRESHOLD_KMH;
        boolean bMoving = b.speed() > STOP_THRESHOLD_KMH;
        if (aMoving != bMoving) return Kind.TRANSITION;
        return aMoving ? Kind.MOVING : Kind.STOPPED;
    }

    private TripMotion() {}
}
