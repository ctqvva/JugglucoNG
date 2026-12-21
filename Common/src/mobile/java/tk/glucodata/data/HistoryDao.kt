package tk.glucodata.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for glucose history readings.
 * Multi-sensor: queries can filter by sensorSerial or return all sensors.
 */
@Dao
interface HistoryDao {
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(reading: HistoryReading)
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(readings: List<HistoryReading>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnoring(readings: List<HistoryReading>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDeletedReadings(readings: List<DeletedHistoryReading>)

    @Query("SELECT * FROM history_deleted_readings WHERE deletedAt >= :startTime ORDER BY deletedAt ASC")
    suspend fun getDeletedReadingsSince(startTime: Long): List<DeletedHistoryReading>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDeletedReadingsForRecovery(
        readings: List<DeletedHistoryReading>,
    ): List<Long>

    // ── Per-sensor queries (used for dashboard, chart, current reading) ──

    @Query("SELECT * FROM history_readings WHERE sensorSerial = :serial AND timestamp >= :startTime ORDER BY timestamp ASC")
    fun getHistoryFlowForSensor(serial: String, startTime: Long): Flow<List<HistoryReading>>

    @Query("SELECT * FROM history_readings WHERE sensorSerial = :serial AND timestamp >= :startTime ORDER BY timestamp ASC")
    suspend fun getReadingsSinceForSensor(serial: String, startTime: Long): List<HistoryReading>

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) AND timestamp >= :startTime ORDER BY timestamp ASC")
    fun getHistoryFlowForSensors(serials: List<String>, startTime: Long): Flow<List<HistoryReading>>

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) AND timestamp >= :startTime ORDER BY timestamp ASC")
    suspend fun getReadingsSinceForSensors(serials: List<String>, startTime: Long): List<HistoryReading>

    @Query("""
        SELECT * FROM history_readings
        WHERE sensorSerial = :sensorSerial
          AND timestamp >= :startTimeInclusive
          AND timestamp < :endTimeExclusive
        ORDER BY timestamp ASC
    """)
    suspend fun getSensorReadingsInTimeRange(
        sensorSerial: String,
        startTimeInclusive: Long,
        endTimeExclusive: Long
    ): List<HistoryReading>

    @Query("SELECT * FROM history_readings WHERE sensorSerial = :sensorSerial AND timestamp IN (:timestamps)")
    suspend fun getSensorReadingsAtTimestamps(
        sensorSerial: String,
        timestamps: List<Long>
    ): List<HistoryReading>

    @Query("""
        SELECT timestamp FROM history_readings
        WHERE sensorSerial IN (:serials)
          AND timestamp >= :startTime
          AND timestamp <= :endTime
        ORDER BY timestamp ASC
    """)
    suspend fun getTimestampsForSensors(
        serials: List<String>,
        startTime: Long,
        endTime: Long
    ): List<Long>

    @Query("SELECT * FROM history_readings WHERE sensorSerial = :serial ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestReadingForSensor(serial: String): HistoryReading?

    @Query("SELECT * FROM history_readings WHERE sensorSerial = :serial ORDER BY timestamp DESC LIMIT 1")
    fun getLatestReadingFlowForSensor(serial: String): Flow<HistoryReading?>

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestReadingForSensors(serials: List<String>): HistoryReading?

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) ORDER BY timestamp DESC LIMIT 1")
    fun getLatestReadingFlowForSensors(serials: List<String>): Flow<HistoryReading?>

    @Query("SELECT COUNT(*) FROM history_readings WHERE sensorSerial = :serial")
    suspend fun getCountForSensor(serial: String): Int

    @Query("SELECT MIN(timestamp) FROM history_readings WHERE sensorSerial = :serial")
    suspend fun getOldestTimestampForSensor(serial: String): Long?

    @Query("SELECT COUNT(*) FROM history_readings WHERE sensorSerial IN (:serials)")
    suspend fun getCountForSensors(serials: List<String>): Int

    @Query("SELECT MIN(timestamp) FROM history_readings WHERE sensorSerial IN (:serials)")
    suspend fun getOldestTimestampForSensors(serials: List<String>): Long?

    // ── All-sensor queries (used for export, global count, migration) ──

    @Query("SELECT * FROM history_readings WHERE timestamp >= :startTime ORDER BY timestamp ASC")
    fun getHistoryFlow(startTime: Long): Flow<List<HistoryReading>>

    // ── Windowed timeline (the chart, the history and journal screens) ──

    @Query("""
        SELECT * FROM history_readings
        WHERE timestamp >= :startTime
          AND timestamp <= :endTime
        ORDER BY timestamp ASC
    """)
    fun getReadingsBetweenFlow(startTime: Long, endTime: Long): Flow<List<HistoryReading>>

    /** The whole table in four numbers; see [HistoryTimestampIndexTracker]. */
    @Query("""
        SELECT COUNT(*) AS rowCount, MAX(id) AS maxId,
               MIN(timestamp) AS minTimestamp, MAX(timestamp) AS maxTimestamp
        FROM history_readings
    """)
    suspend fun getTableFingerprint(): HistoryTableFingerprint

    @Query("""
        SELECT COUNT(*) AS rowCount, MAX(id) AS maxId,
               MIN(timestamp) AS minTimestamp, MAX(timestamp) AS maxTimestamp
        FROM history_readings
    """)
    fun getTableFingerprintFlow(): Flow<HistoryTableFingerprint>

    @Query("SELECT id, timestamp, sensorSerial FROM history_readings WHERE id > :afterId ORDER BY id ASC")
    suspend fun getIndexRowsAfter(afterId: Long): List<HistoryIndexRow>

    @Query("SELECT id, timestamp, sensorSerial FROM history_readings WHERE timestamp >= :startTime AND timestamp <= :endTime ORDER BY timestamp ASC")
    suspend fun getIndexRowsBetween(startTime: Long, endTime: Long): List<HistoryIndexRow>

    @Query("""
        SELECT timestamp FROM history_readings
        WHERE sensorSerial = :serial AND timestamp > :afterTimestamp
        ORDER BY timestamp ASC
        LIMIT :limit
    """)
    suspend fun getTimestampsForSensorPage(serial: String, afterTimestamp: Long, limit: Int): List<Long>
    
    @Query("SELECT * FROM history_readings WHERE timestamp >= :startTime ORDER BY timestamp ASC")
    suspend fun getReadingsSince(startTime: Long): List<HistoryReading>

    /**
     * Keyset page on the unique (timestamp, sensorSerial) index; start after (Long.MIN_VALUE, "").
     * The MAX() is what SQLite seeks to. Given only `timestamp >= :startTime` it walked the index
     * from the start of history on every page, so a full backup grew with the square of its size.
     */
    @Query("""
        SELECT * FROM history_readings
        WHERE timestamp >= MAX(:startTime, :afterTimestamp)
          AND (timestamp > :afterTimestamp
               OR (timestamp = :afterTimestamp AND sensorSerial > :afterSensorSerial))
        ORDER BY timestamp ASC, sensorSerial ASC
        LIMIT :limit
    """)
    suspend fun getReadingsPageSince(
        startTime: Long,
        afterTimestamp: Long,
        afterSensorSerial: String,
        limit: Int
    ): List<HistoryReading>

    @Query("""
        SELECT * FROM history_readings
        WHERE timestamp >= :startTime
          AND timestamp <= :endTime
        ORDER BY timestamp ASC
    """)
    suspend fun getReadingsBetween(startTime: Long, endTime: Long): List<HistoryReading>
    
    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) AND timestamp >= :startTime AND timestamp <= :endTime ORDER BY timestamp ASC")
    suspend fun getReadingsBetweenForSensors(serials: List<String>, startTime: Long, endTime: Long): List<HistoryReading>

    @Query("SELECT * FROM history_readings ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestReading(): HistoryReading?

    @Query("SELECT * FROM history_readings ORDER BY timestamp DESC LIMIT 1")
    fun getLatestReadingFlow(): Flow<HistoryReading?>
    
    @Query("SELECT COUNT(*) FROM history_readings")
    suspend fun getCount(): Int
    
    @Query("SELECT MIN(timestamp) FROM history_readings")
    suspend fun getOldestTimestamp(): Long?

    @Query("SELECT DISTINCT sensorSerial FROM history_readings")
    suspend fun getAllSensorSerials(): List<String>

    @Query(
        """
        SELECT * FROM history_readings
        WHERE id > :afterId
          AND NOT EXISTS (
              SELECT 1 FROM history_deleted_readings deleted
              WHERE deleted.sensorSerial = history_readings.sensorSerial
                AND deleted.timestamp = history_readings.timestamp
          )
        ORDER BY id ASC
        LIMIT :limit
        """
    )
    suspend fun getRecoveryReadingsPage(afterId: Long, limit: Int): List<HistoryReading>

    @Query(
        """
        SELECT * FROM history_deleted_readings
        WHERE deletedAt > :afterDeletedAt
           OR (deletedAt = :afterDeletedAt AND timestamp > :afterTimestamp)
           OR (deletedAt = :afterDeletedAt AND timestamp = :afterTimestamp
               AND sensorSerial > :afterSensorSerial)
        ORDER BY deletedAt ASC, timestamp ASC, sensorSerial ASC
        LIMIT :limit
        """
    )
    suspend fun getRecoveryDeletedReadingsPage(
        afterDeletedAt: Long,
        afterTimestamp: Long,
        afterSensorSerial: String,
        limit: Int,
    ): List<DeletedHistoryReading>

    @Query("""
        SELECT sensorSerial, MIN(timestamp) AS firstMs, MAX(timestamp) AS lastMs, COUNT(*) AS readings
        FROM history_readings GROUP BY sensorSerial
        HAVING SUM(CASE WHEN source = 'sensor' THEN 1 ELSE 0 END) > 0
        ORDER BY sensorSerial
    """)
    fun sensorSummaries(): Flow<List<SensorHistorySummary>>

    @Query("""
        SELECT DISTINCT sensorSerial FROM history_readings
        WHERE timestamp BETWEEN :start AND :end AND source = 'sensor' ORDER BY sensorSerial
    """)
    fun localSensorIds(start: Long, end: Long): Flow<List<String>>

    // ── Cleanup queries ──

    @Query("DELETE FROM history_readings WHERE sensorSerial = :serial")
    suspend fun deleteForSensor(serial: String)

    @Query("DELETE FROM history_readings")
    suspend fun deleteAllReadings()

    @Query("DELETE FROM history_deleted_readings")
    suspend fun deleteAllDeletedReadings()

    /**
     * Tombstones every stored reading, so a re-sync from the sensor's own store cannot bring
     * back what the user just cleared. Same rows [insertDeletedReadings] writes for one
     * deleted reading, in a single statement.
     */
    @Query("""
        INSERT OR IGNORE INTO history_deleted_readings (timestamp, sensorSerial, deletedAt)
        SELECT timestamp, sensorSerial, :deletedAt FROM history_readings
    """)
    suspend fun tombstoneAllReadings(deletedAt: Long)

    // Native sync reconstructs timestamps from seconds. Block both representations
    // of the removed row, without claiming the rest of the minute or any other sensor.
    @Query("""
        INSERT OR IGNORE INTO history_deleted_readings (timestamp, sensorSerial, deletedAt)
        SELECT timestamp, sensorSerial, :deletedAt FROM history_readings WHERE sensorSerial IN (:serials)
        UNION ALL
        SELECT (timestamp / 1000) * 1000, sensorSerial, :deletedAt FROM history_readings
        WHERE sensorSerial IN (:serials) AND source = 'sensor' AND timestamp % 1000 != 0
    """)
    suspend fun tombstoneSensorReadings(serials: List<String>, deletedAt: Long)

    @Query("SELECT MAX(timestamp) FROM history_deleted_readings WHERE sensorSerial IN (:serials)")
    suspend fun getLatestDeletedTimestampForSensors(serials: List<String>): Long?

    @Query("""
        DELETE FROM history_readings
        WHERE sensorSerial IN (:serials) AND timestamp = :timestamp
    """)
    suspend fun deleteReadingsAtTimestamp(serials: List<String>, timestamp: Long): Int

    @Query("SELECT * FROM history_readings WHERE sensorSerial IN (:serials) AND timestamp = :timestamp")
    suspend fun getReadingsAtTimestamp(serials: List<String>, timestamp: Long): List<HistoryReading>

    @Query("""
        SELECT timestamp FROM history_deleted_readings
        WHERE sensorSerial IN (:serials) AND timestamp BETWEEN :startTime AND :endTime
    """)
    suspend fun getDeletedTimestampsForSensors(serials: List<String>, startTime: Long, endTime: Long): List<Long>

    // A tombstone dated more than a minute after its own deletion is mostly a row a clock or
    // dating fault put in the future: its time names no reading, so a driver that maps
    // tombstones back to its own records leaves it out.
    @Query("""
        SELECT timestamp FROM history_deleted_readings
        WHERE sensorSerial IN (:serials) AND timestamp BETWEEN :startTime AND :endTime
        AND timestamp <= deletedAt + 60000
    """)
    suspend fun getDeletedTimestampsDatedBeforeDeletion(serials: List<String>, startTime: Long, endTime: Long): List<Long>

    @Query("""
        SELECT COUNT(*) FROM history_deleted_readings
        WHERE sensorSerial IN (:serials)
        AND timestamp >= :startTimeInclusive AND timestamp < :endTimeExclusive
    """)
    suspend fun countDeletedReadings(serials: List<String>, startTimeInclusive: Long, endTimeExclusive: Long): Int

    @Query("""
        SELECT sensorSerial FROM history_deleted_readings
        WHERE sensorSerial IN (:serials) AND timestamp = :timestamp
    """)
    suspend fun getDeletedSerialsAtTimestamp(serials: List<String>, timestamp: Long): List<String>

    @Query("""
        DELETE FROM history_deleted_readings
        WHERE sensorSerial IN (:serials) AND timestamp = :timestamp
    """)
    suspend fun deleteTombstonesAtTimestamp(serials: List<String>, timestamp: Long): Int

    @Query("""
        DELETE FROM history_readings
        WHERE sensorSerial IN (:serials) AND timestamp > :timestampExclusive
    """)
    suspend fun deleteReadingsForSensorsAfter(serials: List<String>, timestampExclusive: Long): Int

    @Query("""
        SELECT COUNT(*) FROM history_deleted_readings
        WHERE sensorSerial = :sensorSerial AND timestamp = :timestamp
    """)
    suspend fun isReadingDeleted(sensorSerial: String, timestamp: Long): Int

    @Query("""
        SELECT timestamp FROM history_deleted_readings
        WHERE sensorSerial = :sensorSerial AND timestamp IN (:timestamps)
    """)
    suspend fun getDeletedTimestampsForSensor(
        sensorSerial: String,
        timestamps: List<Long>
    ): List<Long>

    @Query(
        """
        SELECT DISTINCT (timestamp / 60000) * 60000 FROM history_readings
        WHERE sensorSerial = :sensorSerial
          AND (timestamp / 60000) * 60000 IN (:minuteTimestamps)
        """
    )
    suspend fun getExistingMinuteTimestampsForSensor(
        sensorSerial: String,
        minuteTimestamps: List<Long>,
    ): List<Long>

    // Deliberately absent: there is no query here that overwrites a stored
    // reading's `value` or `rawValue`. Those are what the sensor measured, and
    // the one caller that used to rewrite them — the calibration pass — is what
    // corrupted stores, because it fed on its own output. What a reading
    // *displays* is recorded in `reading_display` instead. If you find yourself
    // wanting an UPDATE here, you almost certainly want ReadingDisplayDao.

    @Query("""
        UPDATE history_readings SET sensorSerial = :newSerial 
        WHERE sensorSerial = :oldSerial
    """)
    suspend fun retagSensor(oldSerial: String, newSerial: String)

    @Query("""
        DELETE FROM history_readings
        WHERE sensorSerial = :sensorSerial
          AND timestamp >= :startTimeInclusive
          AND timestamp < :endTimeExclusive
    """)
    suspend fun deleteSensorRowsInTimeRange(
        sensorSerial: String,
        startTimeInclusive: Long,
        endTimeExclusive: Long
    ): Int
}
