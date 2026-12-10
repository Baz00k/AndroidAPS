package app.aaps.plugins.main.general.overview

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.nsclient.ProcessedDeviceStatusData
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.ui.SensorGlucose
import app.aaps.plugins.main.general.overview.compose.AdditionalGraphData
import app.aaps.plugins.main.general.overview.compose.AdditionalSeries
import app.aaps.plugins.main.general.overview.compose.BASAL_SAMPLE_MS
import app.aaps.plugins.main.general.overview.compose.BasalStep
import app.aaps.plugins.main.general.overview.compose.CHART_HISTORY_MS
import app.aaps.plugins.main.general.overview.compose.CHART_MAX_FUTURE_MS
import app.aaps.plugins.main.general.overview.compose.ChartTreatment
import app.aaps.plugins.main.general.overview.compose.GlucosePoint
import app.aaps.plugins.main.general.overview.compose.HomeChartData
import app.aaps.plugins.main.general.overview.compose.TreatmentKind
import app.aaps.plugins.main.general.overview.compose.buildHomePredictions
import javax.inject.Inject

/**
 * Loads the Home chart's full pan budget ([CHART_HISTORY_MS] of history). Slow: it replays basal and IOB
 * across the whole window, so it runs off the UI thread and never gates the glucose headline.
 */
class HomeChartLoader @Inject constructor(
    private val persistenceLayer: PersistenceLayer,
    private val profileFunction: ProfileFunction,
    private val profileUtil: ProfileUtil,
    private val iobCobCalculator: IobCobCalculator,
    private val loop: Loop,
    private val processedDeviceStatusData: ProcessedDeviceStatusData,
    private val preferences: Preferences,
    private val config: Config
) {

    fun load(now: Long): HomeChartData {
        val from = now - CHART_HISTORY_MS
        profileFunction.getProfile() ?: return HomeChartData()
        val units = profileFunction.getUnits()

        // Straight from the database rather than the loop's buckets. Invalidated and nonsensical values
        // are not drawn; a reading stamped in the future (phone/sensor clock skew) waits until its time.
        val readings = SensorGlucose.sensorReadings(persistenceLayer.getBgReadingsDataFromTimeToTime(from, now, true), now)
            .map { GlucosePoint(it.timestamp, profileUtil.fromMgdlToUnits(it.value, units)) }
        if (readings.isEmpty()) return HomeChartData()

        // Use loop-bucketed readings without interpolated gap fills.
        val bucketed = iobCobCalculator.ads.getBucketedDataTableCopy().orEmpty()
            .filter { !it.filledGap && it.timestamp in from..now && it.recalculated.isFinite() && it.recalculated > 0.0 }
            .sortedBy { it.timestamp }
            .map { GlucosePoint(it.timestamp, profileUtil.fromMgdlToUnits(it.recalculated, units)) }

        // Historical profiles, re-resolved only where the effective profile changed.
        val switches = persistenceLayer.getEffectiveProfileSwitchesFromTimeToTime(from, now, ascending = true)
            .filter { it.isValid && it.timestamp > from && it.timestamp <= now }
            .map { it.timestamp }.distinct().sorted()

        // Sample effective rates on an epoch-aligned grid to avoid overlapping records and refresh jitter.
        // No profile, no step: a gap, rather than today's schedule projected backwards.
        val basalProfiles = ProfileCursor(from, switches) { profileFunction.getProfile(it) }
        val basal = sampleTimes(from, now, BASAL_SAMPLE_MS).mapNotNull { time ->
            basalProfiles.at(time)?.let { profile ->
                val bd = iobCobCalculator.getBasalData(profile, time)
                BasalStep(time, if (bd.isTempBasalRunning) bd.tempBasalAbsolute else bd.basal, bd.basal)
            }
        }

        // Extend the planned profile target through forecasts, honoring temporary-target expiry.
        val targets = TargetChartData(persistenceLayer, profileFunction, profileUtil).build(from, now + CHART_MAX_FUTURE_MS, units)

        val treatments = ArrayList<ChartTreatment>()
        persistenceLayer.getBolusesFromTimeToTime(from, now, true).forEach { b ->
            if (b.isValid && b.type != BS.Type.PRIMING && b.amount > 0.0)
                treatments.add(ChartTreatment(b.timestamp, b.amount, if (b.type == BS.Type.SMB) TreatmentKind.SMB else TreatmentKind.BOLUS))
        }
        // Use unexpanded carbs so each meal has one marker.
        persistenceLayer.getCarbsFromTimeNotExpanded(from, true).blockingGet().forEach { c ->
            if (c.isValid && c.timestamp <= now && c.amount > 0.0)
                treatments.add(ChartTreatment(c.timestamp, c.amount, TreatmentKind.CARBS))
        }
        treatments.sortBy { it.time }

        val ads = iobCobCalculator.ads.clone()
        val autosensSamples = (0 until ads.autosensDataTable.size()).map { ads.autosensDataTable.valueAt(it) }
        val additional = AdditionalGraphData.fromAutosens(autosensSamples, from, now, now) { profileUtil.fromMgdlToUnits(it, units) }
        // Resolve historical profiles just as the original AAPS graph worker does.
        val iobProfiles = ProfileCursor(from, switches) { profileFunction.getProfile(it) }
        val iob = sampleTimes(from, now, IOB_SAMPLE_MS).mapNotNull { time ->
            iobProfiles.at(time)
                ?.let { iobCobCalculator.calculateFromTreatmentsAndTemps(time, it).iob }
                ?.takeIf { it.isFinite() }
                ?.let { GlucosePoint(time, it) }
        }

        return HomeChartData(
            additional = additional.copy(points = additional.points + (AdditionalSeries.IOB to iob)),
            from = from,
            now = now,
            predictions = buildHomePredictions(
                if (config.APS) loop.lastRun?.constraintsProcessed else processedDeviceStatusData.getAPSResult(),
                now,
                { profileUtil.fromMgdlToUnits(it) }
            ),
            readings = readings,
            bucketed = bucketed,
            basal = basal,
            treatments = treatments,
            targets = targets,
            // Overview thresholds are already in display units; do not convert them again.
            lowMark = preferences.get(UnitDoubleKey.OverviewLowMark),
            highMark = preferences.get(UnitDoubleKey.OverviewHighMark),
            decimals = if (units == GlucoseUnit.MGDL) 0 else 1,
            glucoseUnits = if (units == GlucoseUnit.MGDL) "mg/dL" else "mmol/L"
        )
    }

    private companion object {

        const val IOB_SAMPLE_MS = 5 * 60_000L

        /** Epoch-aligned times after [from], ending exactly at [now]. */
        fun sampleTimes(from: Long, now: Long, step: Long): List<Long> =
            generateSequence((from / step + 1) * step) { it + step }.takeWhile { it < now }.toList() + now
    }
}

/**
 * The effective profile for increasing sample times, re-resolved only at effective-profile-switch
 * boundaries (the same rule as [TargetChartData]) instead of once per graph sample.
 */
private class ProfileCursor(from: Long, private val switches: List<Long>, private val resolve: (Long) -> Profile?) {

    private var next = 0
    private var profile: Profile? = resolve(from)

    fun at(time: Long): Profile? {
        var latest: Long? = null
        while (next < switches.size && switches[next] <= time) latest = switches[next++]
        latest?.let { profile = resolve(it) }
        return profile
    }
}
