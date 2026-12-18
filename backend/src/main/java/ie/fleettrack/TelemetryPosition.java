package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.DateTimeException;

/** Shared normalization for Traccar callbacks and pre-V23 pending rows. */
record TelemetryPosition(long sequence, OffsetDateTime recordedAt, double latitude,
                         double longitude, double speedKmh, double heading, Double accuracy,
                         Double altitude, boolean explicitlyRecovered, Boolean speedMeasured) {

    static final class Invalid extends RuntimeException {
        Invalid(String reason) { super(reason); }
    }

    static TelemetryPosition read(JsonNode position) {
        if (!position.path("valid").asBoolean()) throw new Invalid("INVALID_FIX");
        JsonNode attributes = position.path("attributes");
        JsonNode speed = position.path("speed");
        Boolean speedMeasured = switch (attributes.path("fleetSpeedMeasured").asText()) {
            case "0", "0.0", "false" -> false;
            case "1", "1.0", "true" -> true;
            default -> null;
        };
        if (speed.isMissingNode() || speed.isNull()) speedMeasured = false;
        double speedKmh = Boolean.FALSE.equals(speedMeasured) ? 0 : number(speed, "INVALID_SPEED") * 1.852;
        if (!Double.isFinite(speedKmh) || speedKmh < 0) throw new Invalid("INVALID_SPEED");
        String recovered = attributes.path("fleetRecovered").asText();
        return new TelemetryPosition(sequence(attributes.path("fleetSequence")), timestamp(position.path("fixTime").asText()),
            bounded(position.path("latitude"), "INVALID_LATITUDE", -90, 90),
            bounded(position.path("longitude"), "INVALID_LONGITUDE", -180, 180),
            speedKmh, bounded(position.path("course"), "INVALID_HEADING", 0, 360),
            optional(position.path("accuracy"), "INVALID_ACCURACY", 0),
            optional(position.path("altitude"), "INVALID_ALTITUDE", -Double.MAX_VALUE),
            recovered.equals("1") || recovered.equals("1.0") || recovered.equals("true"),speedMeasured);
    }

    boolean hasMeasuredSpeed(String deviceId) {
        // Old phone payloads used zero when the browser returned no speed.
        return speedMeasured != null ? speedMeasured : speedKmh != 0 || !deviceId.startsWith("phone-");
    }

    static OffsetDateTime timestamp(String text) {
        try {
            var result = OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC);
            // Keep the accepted dates in the application and database's common range.
            if (result.getYear() < 1 || result.getYear() > 9999) throw new Invalid("INVALID_TIMESTAMP");
            return result;
        } catch (DateTimeException | NullPointerException malformed) {
            throw new Invalid("INVALID_TIMESTAMP");
        }
    }

    private static long sequence(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return 0; // Older trackers omitted the sequence.
        if (!node.isNumber() && !node.isTextual()) throw new Invalid("INVALID_SEQUENCE");
        try {
            String text = node.asText();
            // The Traccar forwarder can encode an integer as e.g. 25.0.
            if (text.length() > 64) throw new Invalid("INVALID_SEQUENCE");
            var decimal = new BigDecimal(text);
            if (decimal.precision() - (long)decimal.scale() > 19 || decimal.scale() > 64) throw new Invalid("INVALID_SEQUENCE");
            long result = decimal.longValueExact();
            if (result < 0) throw new Invalid("INVALID_SEQUENCE");
            return result;
        } catch (ArithmeticException | NumberFormatException malformed) {
            throw new Invalid("INVALID_SEQUENCE");
        }
    }

    private static double bounded(JsonNode node, String reason, double min, double max) {
        double value = number(node, reason);
        if (value < min || value > max) throw new Invalid(reason);
        return value;
    }

    private static Double optional(JsonNode node, String reason, double min) {
        if (node.isNull() || node.isMissingNode()) return null;
        return bounded(node, reason, min, Double.MAX_VALUE);
    }

    private static double number(JsonNode node, String reason) {
        if (!node.isNumber() && !node.isTextual()) throw new Invalid(reason);
        double value = node.asDouble(Double.NaN);
        if (!Double.isFinite(value)) throw new Invalid(reason);
        return value;
    }
}
