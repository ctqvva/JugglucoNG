package tk.glucodata.chart

import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.GlucosePoint

class ChartPresentationTests {
    private val minute = MainSensorOwnership.MINUTE_MS
    private fun point(t: Long, id: String, value: Float) = GlucosePoint(t, value, value).also { it.sensorSerial = id }
    private fun input(id: String, primary: Boolean, vararg points: GlucosePoint) =
        HistoryChartModelBuilder.SeriesInput(id, primary, 0, 0, points.toList())
    private val noCalibration = HistoryChartModelBuilder.Calibration { _, _, _, _ -> null }

    @Test fun recordsTheActualSensorOfMergedHistoryAndOnlyTheVisibleMinutes() {
        val model = HistoryChartModelBuilder.build(
            listOf(input("B", true, point(0, "A", 90f), point(minute, "A", 100f), point(2*minute, "B", 200f))),
            MainSensorOwnership.NONE, noCalibration,
        )
        assertEquals(listOf(PresentedChartValue(minute, 100f, "A", 0)), model.presentedMainValues(1L, minute))
    }

    @Test fun borrowedBoundaryDoesNotReplaceThePeerWhoWasActuallyMain() {
        val model = HistoryChartModelBuilder.build(
            listOf(
                input("A", true, point(minute, "A", 100f), point(2*minute, "A", 110f)),
                input("B", false, point(minute, "B", 200f), point(2*minute, "B", 210f)),
            ),
            MainSensorOwnership(mapOf(minute to "B"), 10*MainSensorOwnership.DEFAULT_SEAL_GRACE_MS), noCalibration,
        )
        assertEquals(
            listOf(PresentedChartValue(minute, 200f, "B", 0)),
            model.presentedMainValues(minute, minute),
        )
    }

    @Test fun aMinuteDrawnFromItsRecordIsNotPresentedAgain() {
        // The points can be older than a release: recording what they carry
        // would write the released value straight back.
        val model = HistoryChartModelBuilder.build(
            listOf(input("A", true,
                point(minute, "A", 100f).also { it.sealedDisplayValue = 138f },
                point(2*minute, "A", 110f),
            )),
            MainSensorOwnership.NONE, noCalibration,
        )
        assertEquals(138f, model.primary!!.runs.single().points.first().value, 0f)
        assertEquals(listOf(PresentedChartValue(2*minute, 110f, "A", 0, previousMainMinuteMs = minute)), model.presentedMainValues(0, 3*minute))
    }

    @Test fun multipleSamplesInOneMinuteProduceOneRecord() {
        val model = HistoryChartModelBuilder.build(
            listOf(input("A", true, point(minute+1, "A", 100f), point(minute+30_000, "A", 110f))),
            MainSensorOwnership.NONE, noCalibration,
        )
        assertEquals(listOf(PresentedChartValue(minute, 100f, "A", 0)), model.presentedMainValues(0, 2*minute))
    }
    @Test fun boundsIncludeCalibratedPeersAndPreviewButExcludeOffscreenPoints() {
        val model = HistoryChartModel(listOf(
            ChartSeriesModel("A", true, 0, 0,
                listOf(ChartRun(ChartLook.MAIN, listOf(ChartPointModel(minute, 100f)))),
                listOf(ChartLane(ChartLaneKind.CALIBRATION_PREVIEW,
                    listOf(ChartRun(ChartLook.SECONDARY, listOf(ChartPointModel(minute, 300f))))))),
            ChartSeriesModel("B", false, 0, 0,
                listOf(ChartRun(ChartLook.SECONDARY,
                    listOf(ChartPointModel(0, 450f), ChartPointModel(minute, 50f))))),
        ))
        assertEquals(50f to 300f, model.visibleValueRange(minute, minute))
        assertEquals(null to null, model.visibleValueRange(2*minute, 3*minute))
    }


    @Test fun sealedPeerKeepsItsStrokeAndPreviewAcrossACrossingAfterSwap() {
        val slow = (0..6 step 3).map { i ->
            point(i * minute, "slow", 100f + i).also { it.sealedDisplayValue = 103f }
        }
        val fast = (0..7).map { point(it * minute, "fast", 130f) }
        val model = HistoryChartModelBuilder.build(
            listOf(input("fast", true, *fast.toTypedArray()), input("slow", false, *slow.toTypedArray())),
            MainSensorOwnership(slow.associate { it.timestamp to "slow" }, 1000 * minute), noCalibration,
        )
        assertEquals(listOf(7 * minute), model.presentedMainValues(0, 7 * minute).map { it.minuteMs })
        val peer = model.peers.single()
        assertEquals(ChartLook.MAIN, peer.runs.single().look)
        assertEquals(listOf(100f, 103f, 106f), peer.secondaryLanes.single().runs.single().points.map { it.value })
    }

    @Test fun previewUsesTheSamePhysicalToleranceAndStopsAtUnrecordedSamples() {
        for (mmol in listOf(false, true)) {
            fun display(mg: Float) = tk.glucodata.ui.util.GlucoseFormatter.displayFromMgDl(mg, mmol)
            val points = listOf(100.5f, 104f, 100f, 104f, 100.5f).mapIndexed { i, value ->
                point(i * minute, "A", display(value)).also {
                    if (i != 2) it.sealedDisplayValue = display(100f)
                }
            }
            fun preview(values: List<GlucosePoint>) = HistoryChartModelBuilder.build(
                listOf(input("A", true, *values.toTypedArray())), MainSensorOwnership.NONE, noCalibration,
                isMmol = mmol,
            ).primary!!.secondaryLanes
            assertEquals(0, preview(points.take(1)).size)
            assertEquals(listOf(2, 2), preview(points).single().runs.map { it.points.size })
        }
    }

    @Test fun oneMinuteSourceShownEveryFiveMinutesStillCoversTheStrokeAfterASwap() {
        val measured = (0..14).map { point(it * minute, "A", 100f) }
        val thinned = tk.glucodata.NotificationChartModelSource.smoothPoints(measured, 0, 5)
        assertEquals(listOf(4, 9, 14), thinned.map { (it.timestamp / minute).toInt() })
        val shown = HistoryChartModelBuilder.build(
            listOf(input("A", true, *thinned.toTypedArray())), MainSensorOwnership.NONE, noCalibration,
        ).presentedMainValues(0, 14 * minute)
        val ownership = MainSensorOwnership(shown.associate { it.minuteMs to it.sensorId }, 1000 * minute)
        val dense = (4..14).map { point(it * minute, "B", 125f) }
        val revisited = HistoryChartModelBuilder.build(
            listOf(input("B", true, *dense.toTypedArray())), ownership, noCalibration,
        )
        assertEquals(ChartLook.SECONDARY, revisited.primary!!.runs.single().look)
        assertEquals(emptyList<PresentedChartValue>(), revisited.presentedMainValues(4 * minute, 14 * minute))
    }

    @Test fun fiveMinuteBucketsKeepCoverageAcrossAllTwoAndThreeMinuteSamplingPhases() {
        for (cadence in 2..3) for (phase in 0 until cadence) {
            val source = (phase until 60 step cadence).map { point(it * minute, "A", 100f) }
            val shown = tk.glucodata.NotificationChartModelSource.smoothPoints(source, 0, 5)
            val gaps = shown.zipWithNext { a, b -> b.timestamp - a.timestamp }
            assertEquals(6 * minute, gaps.maxOrNull())
            val recorded = MainSensorOwnership(shown.associate { it.timestamp to "A" }, 1000 * minute)
            val dense = (0 until 60).map { point(it * minute, "B", 125f) }
            val swapped = HistoryChartModelBuilder.build(
                listOf(input("B", true, *dense.toTypedArray())), recorded, noCalibration,
            )
            assertEquals(emptyList<PresentedChartValue>(),
                swapped.presentedMainValues(shown.first().timestamp, shown.last().timestamp))
        }
    }

    @Test fun minuteFloorDriftDoesNotCreateAHandoverButLongerGapsStayOpen() {
        val records = listOf(59_000L, 6 * minute + 1_000L, 13 * minute, 23 * minute)
        val ownership = MainSensorOwnership(records.associate { MainSensorOwnership.minuteOf(it) to "A" }, 1000 * minute)
        assertEquals("A", ownership.mainSensorAt(3 * minute))
        assertEquals(null, ownership.mainSensorAt(9 * minute))
        assertEquals(null, ownership.mainSensorAt(18 * minute))
    }
}
