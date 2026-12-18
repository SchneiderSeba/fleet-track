package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TelemetryPositionTest {
    private final ObjectMapper json = new ObjectMapper();
    private ObjectNode fix() throws Exception {
        return (ObjectNode) json.readTree("""
            {"valid":true,"fixTime":"2026-12-18T16:30:00+02:00","latitude":53.35,"longitude":-6.27,
             "speed":10,"course":90,"attributes":{"fleetSequence":25.0,"fleetRecovered":true}}
            """);
    }

    @Test void normalizesTraccarNumericSequenceAndUtcWithoutLosingOptionalFields() throws Exception {
        var fix = TelemetryPosition.read(fix());
        assertEquals(25,fix.sequence());
        assertEquals(OffsetDateTime.parse("2026-12-18T14:30:00Z"),fix.recordedAt());
        assertEquals(18.52,fix.speedKmh(),1e-10);
        assertNull(fix.accuracy());
        assertNull(fix.altitude());
        assertTrue(fix.explicitlyRecovered());
    }

    @Test void rejectsBadTimestampAndCoordinatesWithStableReasons() throws Exception {
        assertEquals("INVALID_TIMESTAMP", assertThrows(TelemetryPosition.Invalid.class,
            () -> TelemetryPosition.read(fix().put("fixTime","invalid-date"))).getMessage());
        assertEquals("INVALID_LATITUDE", assertThrows(TelemetryPosition.Invalid.class,
            () -> TelemetryPosition.read(fix().put("latitude",91))).getMessage());
        assertEquals("INVALID_SPEED", assertThrows(TelemetryPosition.Invalid.class,
            () -> TelemetryPosition.read(fix().put("speed","Infinity"))).getMessage());
    }

    @Test void rejectsFractionalAndOversizedSequencesWithoutRounding() throws Exception {
        for (String invalid : new String[]{"25.1","9223372036854775808","1e-2000000000","-1"}) {
            var input = fix();
            ((ObjectNode)input.get("attributes")).put("fleetSequence",invalid);
            assertEquals("INVALID_SEQUENCE",assertThrows(TelemetryPosition.Invalid.class,
                () -> TelemetryPosition.read(input)).getMessage());
        }
    }
    @Test void distinguishesMeasuredZeroMissingAndLegacyPhoneSpeed() throws Exception {
        var input = fix().put("speed",0);
        var legacy = TelemetryPosition.read(input);
        assertFalse(legacy.hasMeasuredSpeed("phone-legacy"));
        assertTrue(legacy.hasMeasuredSpeed("sim-001"));
        var attributes = (ObjectNode) input.get("attributes");
        attributes.put("fleetSpeedMeasured",1.0);
        assertTrue(TelemetryPosition.read(input).hasMeasuredSpeed("phone-current"));
        attributes.put("fleetSpeedMeasured",0);
        assertFalse(TelemetryPosition.read(input).hasMeasuredSpeed("phone-current"));
        input.remove("speed");
        attributes.remove("fleetSpeedMeasured");
        assertFalse(TelemetryPosition.read(input).hasMeasuredSpeed("tracker"));
    }
}
