package ie.fleettrack;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

/** The work-hours wire contract. The legacy list still flattens each summary with its details. */
final class WorkHoursResponses {
    // Preserve the fixed UTC microseconds used by the existing cursors and review inputs.
    @JsonNaming(SnakeCaseStrategy.class)
    record Summary(UUID id,String organizationId,long userId,boolean gpsPermissionDenied,Timestamp closureReceivedAt,
        String startedAt,String endedAt,String reviewedAt,Long reviewedBy,Timestamp paidAt,Long paidBy,
        String paymentReference,String driverName,Timestamp declaredStartedAt,Timestamp declaredEndedAt,
        boolean hasCorrections,long seconds,boolean lateClosure,boolean unusualDuration) {}

    record Cursor(String startedAt,UUID id) {}
    record Page(List<Summary> items,Cursor next) {}
    record LegacyShift(@JsonUnwrapped Summary summary,List<Interruption> interruptions,List<Correction> corrections) {}
    record Details(List<Interruption> interruptions,List<Correction> corrections) {}

    @JsonNaming(SnakeCaseStrategy.class)
    record Interruption(Timestamp lastSignal,Timestamp resumedAt,long seconds) {}

    @JsonNaming(SnakeCaseStrategy.class)
    record Correction(long id,UUID shiftId,long actorId,String reason,Timestamp oldStart,Timestamp oldEnd,
        Timestamp newStart,Timestamp newEnd,Timestamp createdAt) {}

    @JsonNaming(SnakeCaseStrategy.class)
    record Started(UUID id,String organizationId,long userId,Timestamp startedAt,Timestamp endedAt,
        Timestamp closureReceivedAt,boolean gpsPermissionDenied,Timestamp reviewedAt,Long reviewedBy,
        Timestamp paidAt,Long paidBy,String paymentReference) {}

    private WorkHoursResponses() {}
}
