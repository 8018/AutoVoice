package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2Models.DomainOperation;
import com.autovoice.server.telemetry.TelemetryV2Models.IngestHealthRow;
import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.autovoice.server.telemetry.TelemetryV2Models.SessionRow;
import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;

import java.sql.SQLException;
import java.util.List;

/**
 * Write-side persistence abstraction for the Telemetry 2.0 engine. The SQLite
 * implementation ({@link SqliteTelemetryV2Store}) is the only user of these mutating
 * methods; read-side query code opens its own connection.
 */
public interface TelemetryRepository extends AutoCloseable {

    /** @return generated row id, or {@code 0} when the event_uid already existed */
    long insertRawEvent(RawEventRow row) throws SQLException;

    /** All raw rows of a turn ordered by insertion id. */
    List<RawEventRow> findRawEventsByTurn(String turnId) throws SQLException;

    TurnFact findTurnFact(String turnId) throws SQLException;

    void saveTurnFact(TurnFact fact) throws SQLException;

    /** Apply the old fact at -1 and the new fact at +1 inside the caller's transaction. */
    void applyRollupDelta(TurnFact before, TurnFact after) throws SQLException;

    void insertDomainOperation(DomainOperation operation) throws SQLException;

    void upsertSession(SessionRow session) throws SQLException;

    void insertIngestHealth(IngestHealthRow health) throws SQLException;

    /** True when the turn has at least one raw event other than nav ops/handshakes. */
    boolean hasReducibleEvents(String turnId) throws SQLException;

    boolean updateTurnAudioPath(String turnId, String audioPath, long updatedMs) throws SQLException;

    void insertAudioAudit(String action, String targetDeviceId, String targetTurnId,
                          String actorRole, String remoteAddr, long tsMs) throws SQLException;

    /** Delete rows past the retention cutoff and restore rollup consistency. */
    void cleanupOlderThan(long cutoffMs) throws SQLException;

    String dbPath();

    @Override
    void close() throws SQLException;
}
