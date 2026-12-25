package tk.glucodata.data

import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorIdentity
import tk.glucodata.chart.MainSensorOwnership
import kotlin.math.abs

internal object HistoryDisplayMerge {
    private const val SENSOR_MINUTE_BUCKET_MS = 60_000L
    /**
     * How far past its own rows a sensor keeps ownership of a stretch.
     *
     * This is the chart's own gap rule, not a number of its own, and that is the whole point.
     * The chart connects two readings up to [tk.glucodata.GlucoseChartGap.THRESHOLD_MS] apart;
     * a hole narrower than that is not drawn as a hole. While this padding was five minutes,
     * every dropout between ten and seventeen minutes fell in the space between the two rules:
     * the merge handed the middle of it to a lower-ranked sensor, and the chart — which breaks
     * the line on a sensor change — drew a line it was about to bridge as two holes with a
     * fragment between them, at another sensor's calibration.
     *
     * A 2026-08-30 trace has it exactly: sixteen minutes missing from the live sensor, filled
     * by a third sensor reading half a mmol lower, rendered as an outage that was not one.
     *
     * So another sensor may only own what the chart would genuinely draw broken.
     */
    private const val OVERLAP_PADDING_MS = tk.glucodata.GlucoseChartGap.THRESHOLD_MS
    private const val COVERAGE_SEGMENT_GAP_MS = 15L * 60L * 1000L
    private const val REPLICA_TIMESTAMP_TOLERANCE_MS = 30_000L
    private const val REPLICA_CLOSE_TIMESTAMP_MS = 15_000L
    private const val REPLICA_MATCH_ROUNDS = 2
    private const val REPLICA_VALUE_TOLERANCE_MGDL = 1f


    private data class LogicalSensorBucket(
        val sensorId: String,
        val bucket: Long
    )

    private data class StableDeliveryCollapse(
        val readings: List<HistoryReading>,
        val winners: Set<HistoryReading>,
    )

    private class PreferredMatchResolver(preferredSerial: String?) {
        private val canonicalPreferred = SensorIdentity.resolveAppSensorId(preferredSerial)
        private val matchCache = HashMap<String, Boolean>()

        /**
         * Whether a preferred sensor was named at all — not whether it has any
         * readings here. The distinction matters: a selected main that has gone
         * quiet still names a preference, and ranking the other sensors against
         * each other is exactly what that case needs.
         */
        val hasPreferred: Boolean get() = canonicalPreferred != null

        fun matches(sensorSerial: String?): Boolean {
            val preferred = canonicalPreferred ?: return false
            val raw = sensorSerial?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return matchCache.getOrPut(raw) {
                SensorIdentity.matches(raw, preferred)
            }
        }
    }

    private class LogicalSensorResolver {
        private val cache = HashMap<String, String?>()

        fun resolve(sensorSerial: String?): String? {
            val raw = sensorSerial?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return cache.getOrPut(raw) {
                SensorIdentity.resolveRoomStorageSensorId(raw)
                    ?: SensorIdentity.resolveAppSensorId(raw)
                    ?: raw
            }
        }
    }

    /**
     * [readings] must be the **whole** stored timeline, not a slice of it.
     *
     * [applyPreferredOverlapDominance] decides which sensor wins by building the
     * preferred sensor's coverage segments out of the rows it is handed. Given a
     * window that contains none of that sensor's rows — any span older than the
     * current sensor — it suppresses nothing and every other sensor draws raw;
     * given a window that clips those rows, the segments are truncated and rows
     * are dropped at the seam. Both were shipped once, as a bounded dashboard
     * query, and showed up as a foreign sensor's line on the chart and a hole in
     * the middle of it.
     *
     * Slice after merging, never before — or merge the slice against the
     * store's coverage with [mergeWindow], which is the same answer.
     */
    fun mergeReadings(
        readings: List<HistoryReading>,
        preferredSerial: String?,
        isSealedStatsOwner: ((HistoryReading) -> Boolean)? = null,
        statsOwnership: ((List<HistoryReading>) -> MainSensorOwnership)? = null,
    ): List<HistoryReading> {
        if (readings.isEmpty()) return emptyList()

        val resolver = PreferredMatchResolver(preferredSerial)
        val logicalResolver = LogicalSensorResolver()
        if (hasSingleStoredSensor(readings)) {
            return collapseSingleLogicalSensorBuckets(readings, resolver)
        }
        singleLogicalSensorId(readings, logicalResolver)?.let {
            return collapseSingleLogicalSensorBuckets(readings, resolver)
        }

        val coalesced = collapseLogicalSensorBuckets(readings, resolver, logicalResolver)
        return mergeCoalesced(
            coalesced = coalesced,
            resolver = resolver,
            // Build coverage from the un-collapsed stored rows, matching
            // HistoryTimestampIndex / StoreCoverage so sub-minute duplicates in
            // a sensor's boundary minute cannot cause mergeReadings and
            // mergeWindow to rank fallback sensors differently.
            coverage = RowCoverage(sortedByTimestampIfNeeded(readings), resolver, logicalResolver),
            isSealedStatsOwner = isSealedStatsOwner,
            statsOwnership = statsOwnership,
        )
    }

    private fun sortedByTimestampIfNeeded(readings: List<HistoryReading>): List<HistoryReading> {
        for (i in 1 until readings.size) {
            if (readings[i].timestamp < readings[i - 1].timestamp) {
                return readings.sortedBy(HistoryReading::timestamp)
            }
        }
        return readings
    }

    /**
     * Merges a *window* of the store so that the result is exactly the whole
     * timeline's merge restricted to that window.
     *
     * The whole-timeline rule above holds because dominance is a property of
     * where each sensor has readings across the whole store — and that is the
     * only whole-store fact it needs. [coverage] supplies it from the
     * timestamps alone (see [HistoryTimestampIndex]), so the rows themselves
     * are read only for the window. Everything else the merge does — per-minute
     * bucket collapse, richest-row choice, the final one-per-timestamp pass —
     * is local to a minute, so a window padded by [WINDOW_PADDING_MS] on each
     * side and trimmed afterwards agrees with the full merge at its edges.
     *
     * [readings] are the stored rows in the padded window, ascending; the
     * caller trims the result back to the window it asked for.
     */
    fun mergeWindow(
        readings: List<HistoryReading>,
        preferredSerial: String?,
        coverage: HistoryCoverage,
    ): List<HistoryReading> {
        if (readings.isEmpty()) return emptyList()

        val resolver = PreferredMatchResolver(preferredSerial)
        val logicalResolver = LogicalSensorResolver()
        // The fast paths are decided by the sensors the *store* holds, exactly
        // as the whole merge decides them, not by which sensors happen to have
        // rows in this window.
        val storedSerials = coverage.rawSerials
        if (storedSerials.size <= 1) {
            return collapseSingleLogicalSensorBuckets(readings, resolver)
        }
        if (singleLogicalSensorId(storedSerials, logicalResolver) != null) {
            return collapseSingleLogicalSensorBuckets(readings, resolver)
        }

        val coalesced = collapseLogicalSensorBuckets(readings, resolver, logicalResolver)
        return mergeCoalesced(coalesced, resolver, StoreCoverage(coverage, resolver, logicalResolver))
    }

    /**
     * How far beyond the requested window the rows must be read for
     * [mergeWindow] to agree with the whole merge at the edges: a minute bucket
     * can straddle the edge, and two-round local replica matching inspects
     * neighbors up to 2 minutes outside the window whose buckets can extend one
     * minute further.
     */
    const val WINDOW_PADDING_MS = 3L * SENSOR_MINUTE_BUCKET_MS

    /**
     * The rows to read for a window: [WINDOW_PADDING_MS] each side, without
     * running off either end of the clock. An open-ended tail is asked for
     * with `Long.MAX_VALUE`, and padding that wrapped to a negative bound and
     * read nothing at all.
     */
    fun paddedWindow(startTime: Long, endTime: Long): LongRange {
        val start = if (startTime < Long.MIN_VALUE + WINDOW_PADDING_MS) Long.MIN_VALUE else startTime - WINDOW_PADDING_MS
        val end = if (endTime > Long.MAX_VALUE - WINDOW_PADDING_MS) Long.MAX_VALUE else endTime + WINDOW_PADDING_MS
        return start..end
    }

    private fun mergeCoalesced(
        coalesced: List<HistoryReading>,
        resolver: PreferredMatchResolver,
        coverage: DominanceCoverage,
        isSealedStatsOwner: ((HistoryReading) -> Boolean)? = null,
        statsOwnership: ((List<HistoryReading>) -> MainSensorOwnership)? = null,
    ): List<HistoryReading> {
        // A Nightscout pull and Clone can persist the same physical reading under
        // different virtual sensors. Preserve the first delivery's transport
        // provenance while keeping the owning sensor's identity so late Clone
        // catch-up or arrival-order flips do not fragment the preferred curve.
        val stableDeliveries = collapseEquivalentDeliveries(coalesced, resolver, coverage, isSealedStatsOwner)
        val filtered = applyPreferredOverlapDominance(
            stableDeliveries.readings,
            resolver,
            coverage,
            stableDeliveries.winners,
            // A recovered record can name the discarded copy. Only surviving
            // sources can claim a sample, or both copies would be lost.
            statsOwnership?.invoke(stableDeliveries.readings) ?: MainSensorOwnership.NONE,
        )
        val merged = ArrayList<HistoryReading>(filtered.size)
        var currentTimestamp = Long.MIN_VALUE
        var currentBest: HistoryReading? = null

        for (reading in filtered) {
            if (currentBest == null || reading.timestamp != currentTimestamp) {
                currentBest?.let(merged::add)
                currentTimestamp = reading.timestamp
                currentBest = reading
            } else {
                currentBest = choosePreferred(currentBest, reading, resolver)
            }
        }

        currentBest?.let(merged::add)
        return merged
    }

    private fun hasSingleStoredSensor(readings: List<HistoryReading>): Boolean {
        if (readings.size < 2) return true
        val firstSensor = readings.first().sensorSerial
        for (index in 1 until readings.size) {
            if (readings[index].sensorSerial != firstSensor) return false
        }
        return true
    }

    private fun singleLogicalSensorId(
        readings: List<HistoryReading>,
        logicalResolver: LogicalSensorResolver
    ): String? {
        var firstSensorId: String? = null
        for (reading in readings) {
            val sensorId = logicalResolver.resolve(reading.sensorSerial) ?: return null
            if (firstSensorId == null) {
                firstSensorId = sensorId
            } else if (sensorId != firstSensorId) {
                return null
            }
        }
        return firstSensorId
    }

    private fun singleLogicalSensorId(
        serials: Collection<String>,
        logicalResolver: LogicalSensorResolver
    ): String? {
        var firstSensorId: String? = null
        for (serial in serials) {
            val sensorId = logicalResolver.resolve(serial) ?: return null
            if (firstSensorId == null) {
                firstSensorId = sensorId
            } else if (sensorId != firstSensorId) {
                return null
            }
        }
        return firstSensorId
    }

    private fun collapseSingleLogicalSensorBuckets(
        readings: List<HistoryReading>,
        resolver: PreferredMatchResolver
    ): List<HistoryReading> {
        if (readings.size < 2) return readings
        if (!hasAdjacentMinuteBucketDuplicates(readings)) return readings

        val collapsed = ArrayList<HistoryReading>(readings.size)
        var currentBucket = Long.MIN_VALUE
        var currentBest: HistoryReading? = null

        for (reading in readings) {
            val bucket = reading.timestamp / SENSOR_MINUTE_BUCKET_MS
            if (currentBest == null || bucket != currentBucket) {
                currentBest?.let(collapsed::add)
                currentBucket = bucket
                currentBest = reading
            } else {
                currentBest = choosePreferred(currentBest, reading, resolver)
            }
        }

        currentBest?.let(collapsed::add)
        return collapsed
    }

    private fun hasAdjacentMinuteBucketDuplicates(readings: List<HistoryReading>): Boolean {
        var previousBucket = readings.first().timestamp / SENSOR_MINUTE_BUCKET_MS
        for (index in 1 until readings.size) {
            val bucket = readings[index].timestamp / SENSOR_MINUTE_BUCKET_MS
            if (bucket == previousBucket) {
                return true
            }
            previousBucket = bucket
        }
        return false
    }

    /** Same per-minute winner as the merged timeline, without dropping overlapping sensors. */
    fun collapseSensorLines(readings: List<HistoryReading>): List<HistoryReading> {
        val serials = readings.map { it.sensorSerial }.distinct()
        val ids = SensorIdentity.distinctLogicalSensorIds(serials)
        val owners = serials.associateWith { serial -> ids.firstOrNull { SensorIdentity.matches(serial, it) } ?: serial }
        val resolver = PreferredMatchResolver(null)
        return readings.groupBy { owners[it.sensorSerial] }.values
            .flatMap { collapseSingleLogicalSensorBuckets(it, resolver) }
            .sortedBy { it.timestamp }
    }

    private fun collapseLogicalSensorBuckets(
        readings: List<HistoryReading>,
        resolver: PreferredMatchResolver,
        logicalResolver: LogicalSensorResolver
    ): List<HistoryReading> {
        // Room queries return chronological rows. Only rows in the same minute
        // can compete for a logical-sensor bucket, so do not allocate a hash
        // entry and compound key for every minute of a multi-year history.
        // Keep the original unordered-input behaviour for other callers.
        val chronological = (1 until readings.size).all {
            readings[it - 1].timestamp <= readings[it].timestamp
        }
        if (chronological) {
            val collapsed = ArrayList<HistoryReading>(readings.size)
            val bySensor = LinkedHashMap<String, HistoryReading>()
            var minute = Long.MIN_VALUE
            fun flushMinute() {
                // Match the stable sort of the old map: equal timestamps retain
                // the insertion order of their logical sensor within this minute.
                if (bySensor.size == 1) collapsed.add(bySensor.values.first())
                else if (bySensor.isNotEmpty()) collapsed.addAll(bySensor.values.sortedBy { it.timestamp })
                bySensor.clear()
            }
            for (reading in readings) {
                val sensor = logicalResolver.resolve(reading.sensorSerial) ?: continue
                val bucket = reading.timestamp / SENSOR_MINUTE_BUCKET_MS
                if (bucket != minute) {
                    flushMinute()
                    minute = bucket
                }
                val existing = bySensor[sensor]
                bySensor[sensor] = if (existing == null) reading else choosePreferred(existing, reading, resolver)
            }
            flushMinute()
            return collapsed
        }

        val byBucket = LinkedHashMap<LogicalSensorBucket, HistoryReading>(readings.size)
        for (reading in readings) {
            val sensorSerial = reading.sensorSerial?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val resolvedSensorId = logicalResolver.resolve(sensorSerial) ?: continue
            val key = LogicalSensorBucket(
                sensorId = resolvedSensorId,
                bucket = reading.timestamp / SENSOR_MINUTE_BUCKET_MS
            )
            val existing = byBucket[key]
            byBucket[key] = if (existing == null) reading else choosePreferred(existing, reading, resolver)
        }
        return byBucket.values.sortedBy { it.timestamp }
    }

    /**
     * Pairs Nightscout and Clone deliveries of the same physical reading 1-to-1
     * using bounded two-round mutual-best matching within
     * [REPLICA_TIMESTAMP_TOLERANCE_MS] and [REPLICA_VALUE_TOLERANCE_MGDL].
     *
     * Pairs within [REPLICA_CLOSE_TIMESTAMP_MS] (15s) rank first by timestamp
     * proximity (and cannot form a 4-edge chain across 1-minute buckets, so two
     * rounds exhaust them completely). Pairs between 15s and 30s prefer the
     * same minute bucket first, which strictly alternates along any 30s-offset
     * 1-minute chain so every replica pair collapses in round 1 without
     * propagating decisions outside [WINDOW_PADDING_MS].
     */
    private fun collapseEquivalentDeliveries(
        readings: List<HistoryReading>,
        resolver: PreferredMatchResolver,
        coverage: DominanceCoverage,
        isSealedStatsOwner: ((HistoryReading) -> Boolean)? = null,
    ): StableDeliveryCollapse {
        if (readings.size < 2) return StableDeliveryCollapse(readings, emptySet())

        var hasNightscout = false
        var hasClone = false
        for (reading in readings) {
            val src = reading.source
            if (src == GlucoseReadingSource.NIGHTSCOUT) {
                hasNightscout = true
            } else if (GlucoseReadingSource.cloneTransport(src) != null) {
                hasClone = true
            }
            if (hasNightscout && hasClone) break
        }
        if (!hasNightscout || !hasClone) {
            return StableDeliveryCollapse(readings, emptySet())
        }

        val matched = BooleanArray(readings.size)
        val bestPartner = IntArray(readings.size)
        val sealedStatsOwner = if (isSealedStatsOwner != null) {
            BooleanArray(readings.size) { idx -> isSealedStatsOwner(readings[idx]) }
        } else {
            null
        }
        val collapsed = ArrayList<HistoryReading>(readings.size)
        val winners = LinkedHashSet<HistoryReading>()
        var collapsedAny = false

        for (round in 0 until REPLICA_MATCH_ROUNDS) {
            bestPartner.fill(-1)
            var windowLeft = 0
            for (i in readings.indices) {
                if (matched[i]) continue
                val current = readings[i]
                val src = current.source
                if (src != GlucoseReadingSource.NIGHTSCOUT && GlucoseReadingSource.cloneTransport(src) == null) {
                    continue
                }
                while (
                    windowLeft < i &&
                    current.timestamp - readings[windowLeft].timestamp > REPLICA_TIMESTAMP_TOLERANCE_MS
                ) {
                    windowLeft++
                }
                var bestIndex = -1
                var bestValueDelta = 0f
                var j = windowLeft
                while (j < readings.size) {
                    val candidate = readings[j]
                    if (candidate.timestamp - current.timestamp > REPLICA_TIMESTAMP_TOLERANCE_MS) break
                    if (j != i && !matched[j]) {
                        // A ±30 s replica pair can cross a minute boundary where each
                        // endpoint owns a distinct sealed statistics minute. Never
                        // collapse two distinct sealed minutes together.
                        val distinctSealedMinutes = sealedStatsOwner != null &&
                            sealedStatsOwner[i] &&
                            sealedStatsOwner[j] &&
                            ReadingDisplay.minuteOf(current.timestamp) != ReadingDisplay.minuteOf(candidate.timestamp)
                        val valueDelta = if (distinctSealedMinutes) {
                            null
                        } else {
                            replicatedDeliveryValueDelta(current, candidate)
                        }
                        if (
                            valueDelta != null &&
                            (bestIndex < 0 || isBetterReplicaPair(
                                current, candidate, valueDelta,
                                current, readings[bestIndex], bestValueDelta,
                                resolver,
                            ))
                        ) {
                            bestIndex = j
                            bestValueDelta = valueDelta
                        }
                    }
                    j++
                }
                bestPartner[i] = bestIndex
            }

            var matchedInRound = false
            for (i in readings.indices) {
                if (matched[i]) continue
                val partnerIndex = bestPartner[i]
                if (partnerIndex > i && !matched[partnerIndex] && bestPartner[partnerIndex] == i) {
                    matched[i] = true
                    matched[partnerIndex] = true
                    matchedInRound = true
                    val left = readings[i]
                    val right = readings[partnerIndex]
                    val (nightscout, clone) = if (left.source == GlucoseReadingSource.NIGHTSCOUT) {
                        left to right
                    } else {
                        right to left
                    }
                    val firstDelivery = chooseFirstDelivery(nightscout, clone, resolver)
                    val carrier = chooseReplicaCarrier(
                        nightscout = nightscout,
                        clone = clone,
                        firstDelivery = firstDelivery,
                        resolver = resolver,
                        coverage = coverage,
                        isSealedStatsOwner = isSealedStatsOwner,
                    )
                    val merged = mergeReplicaDelivery(carrier, firstDelivery)
                    collapsed.add(merged)
                    winners.add(merged)
                    collapsedAny = true
                }
            }
            if (!matchedInRound) break
        }

        for (i in readings.indices) {
            if (!matched[i]) {
                collapsed.add(readings[i])
            }
        }

        if (collapsedAny) {
            collapsed.sortBy(HistoryReading::timestamp)
        }
        return StableDeliveryCollapse(collapsed, winners)
    }

    private fun isBetterReplicaPair(
        leftA: HistoryReading,
        rightA: HistoryReading,
        valueDeltaA: Float,
        leftB: HistoryReading,
        rightB: HistoryReading,
        valueDeltaB: Float,
        resolver: PreferredMatchResolver,
    ): Boolean {
        val timeDeltaA = abs(leftA.timestamp - rightA.timestamp)
        val timeDeltaB = abs(leftB.timestamp - rightB.timestamp)
        val closeA = timeDeltaA <= REPLICA_CLOSE_TIMESTAMP_MS
        val closeB = timeDeltaB <= REPLICA_CLOSE_TIMESTAMP_MS
        if (closeA != closeB) return closeA

        val sameBucketA = leftA.timestamp / SENSOR_MINUTE_BUCKET_MS == rightA.timestamp / SENSOR_MINUTE_BUCKET_MS
        val sameBucketB = leftB.timestamp / SENSOR_MINUTE_BUCKET_MS == rightB.timestamp / SENSOR_MINUTE_BUCKET_MS
        if (!closeA && sameBucketA != sameBucketB) return sameBucketA

        if (timeDeltaA != timeDeltaB) return timeDeltaA < timeDeltaB
        if (valueDeltaA != valueDeltaB) return valueDeltaA < valueDeltaB
        if (sameBucketA != sameBucketB) return sameBucketA

        val cloneA = if (leftA.source == GlucoseReadingSource.NIGHTSCOUT) rightA else leftA
        val cloneB = if (leftB.source == GlucoseReadingSource.NIGHTSCOUT) rightB else leftB
        val prefA = resolver.matches(cloneA.sensorSerial)
        val prefB = resolver.matches(cloneB.sensorSerial)
        if (prefA != prefB) return prefA

        val firstOrderA = minOf(firstDeliveryOrder(leftA), firstDeliveryOrder(rightA))
        val firstOrderB = minOf(firstDeliveryOrder(leftB), firstDeliveryOrder(rightB))
        if (firstOrderA != firstOrderB) return firstOrderA < firstOrderB

        val minIdA = minOf(leftA.id, rightA.id)
        val minIdB = minOf(leftB.id, rightB.id)
        if (minIdA != minIdB) return minIdA < minIdB

        val maxIdA = maxOf(leftA.id, rightA.id)
        val maxIdB = maxOf(leftB.id, rightB.id)
        if (maxIdA != maxIdB) return maxIdA < maxIdB

        return minOf(leftA.timestamp, rightA.timestamp) < minOf(leftB.timestamp, rightB.timestamp)
    }

    private fun replicatedDeliveryValueDelta(left: HistoryReading, right: HistoryReading): Float? {
        if (!isNightscoutClonePair(left.source, right.source)) return null
        if (abs(left.timestamp - right.timestamp) > REPLICA_TIMESTAMP_TOLERANCE_MS) return null
        val leftValue = left.value.takeIf { it.isFinite() && it > 0f }
            ?: left.rawValue.takeIf { it.isFinite() && it > 0f }
        val rightValue = right.value.takeIf { it.isFinite() && it > 0f }
            ?: right.rawValue.takeIf { it.isFinite() && it > 0f }
        if (leftValue == null || rightValue == null) return null
        val delta = abs(leftValue - rightValue)
        return delta.takeIf { it <= REPLICA_VALUE_TOLERANCE_MGDL }
    }

    private fun isNightscoutClonePair(leftSource: String, rightSource: String): Boolean {
        val leftNightscout = leftSource == GlucoseReadingSource.NIGHTSCOUT
        val rightNightscout = rightSource == GlucoseReadingSource.NIGHTSCOUT
        val leftClone = GlucoseReadingSource.cloneTransport(leftSource) != null
        val rightClone = GlucoseReadingSource.cloneTransport(rightSource) != null
        return (leftNightscout && rightClone) || (rightNightscout && leftClone)
    }

    private fun firstDeliveryOrder(reading: HistoryReading): Long =
        reading.firstStoredAt.takeIf { it > 0L } ?: reading.id

    private fun chooseFirstDelivery(
        current: HistoryReading,
        candidate: HistoryReading,
        resolver: PreferredMatchResolver,
    ): HistoryReading {
        val currentOrder = firstDeliveryOrder(current)
        val candidateOrder = firstDeliveryOrder(candidate)
        if (candidateOrder != currentOrder) {
            return if (candidateOrder < currentOrder) candidate else current
        }
        if (candidate.id != current.id) {
            return if (candidate.id < current.id) candidate else current
        }
        return choosePreferred(current, candidate, resolver)
    }

    private fun chooseReplicaCarrier(
        nightscout: HistoryReading,
        clone: HistoryReading,
        firstDelivery: HistoryReading,
        resolver: PreferredMatchResolver,
        coverage: DominanceCoverage,
        isSealedStatsOwner: ((HistoryReading) -> Boolean)? = null,
    ): HistoryReading {
        if (isSealedStatsOwner != null) {
            // Preserve whichever endpoint of the replica pair actually sealed
            // this minute so statistics match the chart and stay invariant when
            // the user switches preferred sensors — whether Nightscout sealed
            // during a long Clone outage or while selected after an earlier
            // Clone arrival, or Clone sealed before switching to Nightscout.
            val nightscoutSealed = isSealedStatsOwner(nightscout)
            val cloneSealed = isSealedStatsOwner(clone)
            if (nightscoutSealed != cloneSealed) {
                return if (nightscoutSealed) nightscout else clone
            }
        }
        val nightscoutPreferred = resolver.matches(nightscout.sensorSerial)
        val clonePreferred = resolver.matches(clone.sensorSerial)
        if (nightscoutPreferred != clonePreferred) {
            return if (nightscoutPreferred) nightscout else clone
        }
        if (resolver.hasPreferred) {
            val rank = coverage.compareOtherSensorRank(nightscout.sensorSerial, clone.sensorSerial)
            if (rank != 0) {
                return if (rank < 0) nightscout else clone
            }
        }
        return firstDelivery
    }

    private fun mergeReplicaDelivery(
        carrier: HistoryReading,
        firstDelivery: HistoryReading,
    ): HistoryReading =
        if (carrier.source == firstDelivery.source && carrier.firstStoredAt == firstDelivery.firstStoredAt) {
            carrier
        } else {
            carrier.copy(
                source = firstDelivery.source,
                firstStoredAt = firstDelivery.firstStoredAt,
            )
        }

    /**
     * Decides, per stretch of time, which single sensor draws the line.
     *
     * The rule used to have exactly two ranks: the preferred sensor won inside
     * its own coverage, and *everything else* passed through. That is fine while
     * the preferred sensor is the one producing readings, and wrong the moment it
     * is not — which happens whenever the user's selected main is a sensor that
     * has gone quiet while another streams. A trace with three sensors
     * (`liveMain=70D07…, selectedMain=BB368A3`) showed the failure: the preferred
     * sensor had no recent coverage, so it suppressed nothing, and two live
     * sensors' readings interleaved minute by minute. The chart starts a new
     * segment on every sensor change, so an unbroken stream drew as a row of
     * disconnected fragments — holes where there was no missing data at all.
     *
     * So the ranking is now the full list rather than a pair: preferred first,
     * then the remaining sensors by how recently each last read. A reading is
     * kept only where no higher-ranked sensor covers its moment, which means at
     * most one sensor contributes to any stretch and the line cannot alternate.
     * Where the preferred sensor does have coverage this is exactly the old
     * behaviour, since it outranks everything.
     *
     * Rows no sensor owns keep their own rule: they are not a sensor competing
     * for a stretch, they are filler, and they are dropped only where the
     * preferred sensor already has that minute.
     *
     * That fixed the case where two sensors alternate minute by minute. The case it left
     * is the one where they do not: a single sensor cleanly owns the middle of a short
     * hole in the higher-ranked sensor's stream. The result is not a row of fragments but
     * one of them — and it was still wrong, because a hole that narrow is not a hole at
     * all as far as the chart is concerned. See [OVERLAP_PADDING_MS]: ownership now
     * reaches exactly as far as the chart would bridge, so a lower-ranked sensor gets a
     * stretch only when leaving it empty would genuinely read as missing data.
     */
    private fun applyPreferredOverlapDominance(
        readings: List<HistoryReading>,
        resolver: PreferredMatchResolver,
        coverage: DominanceCoverage,
        stableReplicaWinners: Set<HistoryReading>,
        statsOwnership: MainSensorOwnership,
    ): List<HistoryReading> {
        // With no preferred sensor named there is nothing to rank against, and
        // the caller wants the richest reading per timestamp instead — that is
        // the final dedupe's job, so leave the list alone for it.
        if (!resolver.hasPreferred && !statsOwnership.hasRecordedOwnership) return readings

        val rankedOthers = coverage.rankedOthers
        val preferredSegments = coverage.preferredSegments

        val filtered = ArrayList<HistoryReading>(readings.size)
        for (reading in readings) {
            // Statistics consume one timeline. Decide before dropping rows so
            // a swap cannot discard the recorded sensor's own timestamps.
            // Charts keep separate series and resolve their looks later.
            if (statsOwnership.hasRecordedOwnership) {
                val main = statsOwnership.isMainAt(reading.sensorSerial, reading.timestamp)
                if (main != null) {
                    if (main) filtered.add(reading)
                    continue
                }
                // A sealed display record at this minute belonged to the
                // discarded replica (so mainSensorAt returned null to break
                // adjacent coverage). Keep the surviving replica here so
                // another sensor's preferred coverage does not swallow it.
                if (reading in stableReplicaWinners && statsOwnership.isUnresolvedAt(reading.timestamp)) {
                    filtered.add(reading)
                    continue
                }
            }
            if (!resolver.hasPreferred || resolver.matches(reading.sensorSerial)) {
                filtered.add(reading)
                continue
            }
            if (isImportedSerial(reading.sensorSerial)) {
                if (!coverage.preferredHasMinute(reading.timestamp / SENSOR_MINUTE_BUCKET_MS)) {
                    filtered.add(reading)
                }
                continue
            }
            if (covers(preferredSegments, reading.timestamp)) continue

            val sensorId = coverage.logicalIdOf(reading.sensorSerial)
            var outranked = false
            for ((otherId, otherSegments) in rankedOthers) {
                if (otherId == sensorId) break
                if (covers(otherSegments, reading.timestamp)) {
                    outranked = true
                    break
                }
            }
            if (!outranked) filtered.add(reading)
        }
        return filtered
    }

    /**
     * The whole-store facts dominance ranks by: the preferred sensor's coverage
     * and minutes, and every other sensor's coverage, most recently read first.
     */
    private interface DominanceCoverage {
        val preferredSegments: List<LongRange>
        /** Logical sensor id to its coverage, most recently read first. */
        val rankedOthers: List<Pair<String, List<LongRange>>>
        fun preferredHasMinute(minuteBucket: Long): Boolean
        fun logicalIdOf(sensorSerial: String?): String?
        /** Negative if [leftSerial] outranks [rightSerial] among non-preferred sensors, 0 if tied/unknown. */
        fun compareOtherSensorRank(leftSerial: String?, rightSerial: String?): Int
    }

    private fun isNightscoutFollowerSerial(sensorId: String): Boolean =
        sensorId.startsWith("NSF-", ignoreCase = true)

    private data class RankedOtherEntry(
        val sensorId: String,
        val segments: List<LongRange>,
        val firstTimestamp: Long,
        val lastTimestamp: Long,
    )

    /**
     * Complete, deterministic ranking of non-preferred sensors shared by both
     * [DominanceCoverage.rankedOthers] and [chooseReplicaCarrier]. Keeping one
     * total order guarantees that a replica carrier chosen on a span tie is
     * never outranked and dropped by its own discarded partner's coverage.
     */
    private val OTHER_SENSOR_ORDER: Comparator<RankedOtherEntry> =
        compareByDescending<RankedOtherEntry> { it.lastTimestamp }
            .thenBy { it.firstTimestamp }
            .thenBy { isNightscoutFollowerSerial(it.sensorId) }
            .thenBy { it.sensorId }

    private fun compareOtherRankIndex(
        leftId: String?,
        rightId: String?,
        rankIndexBySensor: Map<String, Int>,
    ): Int {
        if (leftId == null || rightId == null || leftId == rightId) return 0
        val leftRank = rankIndexBySensor[leftId] ?: return 0
        val rightRank = rankIndexBySensor[rightId] ?: return 0
        return leftRank.compareTo(rightRank)
    }

    /** Coverage read off the rows themselves — the whole timeline's rows, for [mergeReadings]. */
    private class RowCoverage(
        readings: List<HistoryReading>,
        private val resolver: PreferredMatchResolver,
        private val logicalResolver: LogicalSensorResolver,
    ) : DominanceCoverage {
        private val preferredReadings = readings.filter { resolver.matches(it.sensorSerial) }
        private val preferredMinuteBuckets = preferredReadings
            .mapTo(HashSet(preferredReadings.size)) { it.timestamp / SENSOR_MINUTE_BUCKET_MS }
        override val preferredSegments: List<LongRange> = buildCoverageSegments(preferredReadings)
        override val rankedOthers: List<Pair<String, List<LongRange>>>
        private val otherRankIndex: Map<String, Int>

        init {
            // Rank the sensors that are not the preferred one, most recently read
            // first: the sensor still streaming should own the recent stretch, and a
            // retired one should own only what predates it.
            val ownedBySensor = LinkedHashMap<String, MutableList<HistoryReading>>()
            for (reading in readings) {
                if (resolver.matches(reading.sensorSerial)) continue
                if (isImportedSerial(reading.sensorSerial)) continue
                val sensorId = logicalResolver.resolve(reading.sensorSerial) ?: continue
                ownedBySensor.getOrPut(sensorId) { ArrayList() }.add(reading)
            }
            val ordered = ownedBySensor.entries
                .map { (sensorId, list) ->
                    RankedOtherEntry(
                        sensorId = sensorId,
                        segments = buildCoverageSegments(list),
                        firstTimestamp = list.first().timestamp,
                        lastTimestamp = list.last().timestamp,
                    )
                }
                .sortedWith(OTHER_SENSOR_ORDER)
            rankedOthers = ordered.map { it.sensorId to it.segments }
            otherRankIndex = HashMap<String, Int>(ordered.size).apply {
                ordered.forEachIndexed { index, entry -> put(entry.sensorId, index) }
            }
        }

        override fun preferredHasMinute(minuteBucket: Long): Boolean = minuteBucket in preferredMinuteBuckets
        override fun logicalIdOf(sensorSerial: String?): String? = logicalResolver.resolve(sensorSerial)
        override fun compareOtherSensorRank(leftSerial: String?, rightSerial: String?): Int =
            compareOtherRankIndex(logicalIdOf(leftSerial), logicalIdOf(rightSerial), otherRankIndex)
    }

    /**
     * Coverage read off the store's timestamp index, for [mergeWindow]. The same
     * three facts as [RowCoverage], from every reading ever stored rather than
     * from the rows in the window.
     */
    private class StoreCoverage(
        private val coverage: HistoryCoverage,
        private val resolver: PreferredMatchResolver,
        private val logicalResolver: LogicalSensorResolver,
    ) : DominanceCoverage {
        private val preferredSerials: List<String>
        override val preferredSegments: List<LongRange>
        override val rankedOthers: List<Pair<String, List<LongRange>>>
        private val otherRankIndex: Map<String, Int>

        init {
            val serials = coverage.rawSerials
            preferredSerials = serials.filter { resolver.matches(it) }
            preferredSegments = coverage.segmentsOf(preferredSerials, COVERAGE_SEGMENT_GAP_MS)
            val othersByLogicalId = LinkedHashMap<String, MutableList<String>>()
            for (serial in serials) {
                if (resolver.matches(serial)) continue
                if (isImportedSerial(serial)) continue
                val sensorId = logicalResolver.resolve(serial) ?: continue
                othersByLogicalId.getOrPut(sensorId) { ArrayList() }.add(serial)
            }
            val ordered = othersByLogicalId.entries
                .mapNotNull { (sensorId, raws) ->
                    val segments = coverage.segmentsOf(raws, COVERAGE_SEGMENT_GAP_MS)
                    if (segments.isEmpty()) return@mapNotNull null
                    RankedOtherEntry(
                        sensorId = sensorId,
                        segments = segments,
                        firstTimestamp = segments.first().first,
                        lastTimestamp = coverage.lastTimestampOf(raws) ?: segments.last().last,
                    )
                }
                .sortedWith(OTHER_SENSOR_ORDER)
            rankedOthers = ordered.map { it.sensorId to it.segments }
            otherRankIndex = HashMap<String, Int>(ordered.size).apply {
                ordered.forEachIndexed { index, entry -> put(entry.sensorId, index) }
            }
        }

        override fun preferredHasMinute(minuteBucket: Long): Boolean =
            coverage.hasReadingInMinute(preferredSerials, minuteBucket)

        override fun logicalIdOf(sensorSerial: String?): String? = logicalResolver.resolve(sensorSerial)
        override fun compareOtherSensorRank(leftSerial: String?, rightSerial: String?): Int =
            compareOtherRankIndex(logicalIdOf(leftSerial), logicalIdOf(rightSerial), otherRankIndex)
    }

    /** Whether [segments] reach [timestamp], allowing the handover padding. */
    private fun covers(segments: List<LongRange>, timestamp: Long): Boolean {
        for (segment in segments) {
            if (timestamp < segment.first - OVERLAP_PADDING_MS) return false
            if (timestamp <= segment.last + OVERLAP_PADDING_MS) return true
        }
        return false
    }

    private fun isImportedSerial(sensorSerial: String?): Boolean {
        val raw = sensorSerial?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return raw == HistoryRepository.IMPORTED_SENSOR_SERIAL ||
            raw.equals("imported", ignoreCase = true) ||
            raw.equals("unknown", ignoreCase = true)
    }

    private fun buildCoverageSegments(readings: List<HistoryReading>): List<LongRange> {
        if (readings.isEmpty()) return emptyList()

        val segments = ArrayList<LongRange>()
        var segmentStart = readings.first().timestamp
        var segmentEnd = segmentStart

        for (index in 1 until readings.size) {
            val timestamp = readings[index].timestamp
            if ((timestamp - segmentEnd) > COVERAGE_SEGMENT_GAP_MS) {
                segments.add(segmentStart..segmentEnd)
                segmentStart = timestamp
            }
            segmentEnd = timestamp
        }

        segments.add(segmentStart..segmentEnd)
        return segments
    }

    private fun choosePreferred(
        current: HistoryReading,
        candidate: HistoryReading,
        resolver: PreferredMatchResolver
    ): HistoryReading {
        val currentScore = score(current, resolver)
        val candidateScore = score(candidate, resolver)
        if (candidateScore != currentScore) {
            return if (candidateScore > currentScore) candidate else current
        }
        return if (candidate.id > current.id) candidate else current
    }

    private fun score(reading: HistoryReading, resolver: PreferredMatchResolver): Int {
        var score = 0
        if (resolver.matches(reading.sensorSerial)) {
            score += 100
        }
        if (reading.value.isFinite() && reading.value > 0f) {
            score += 10
        }
        if (reading.rawValue.isFinite() && reading.rawValue > 0f) {
            score += 5
        }
        if (reading.rate != null && reading.rate.isFinite()) {
            score += 1
        }
        return score
    }
}
