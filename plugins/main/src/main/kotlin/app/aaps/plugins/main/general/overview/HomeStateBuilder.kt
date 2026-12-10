package app.aaps.plugins.main.general.overview

import app.aaps.core.compose.theme.AapsTone
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TE
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.db.ProcessedTbrEbData
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.pump.Pump
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.source.XDripSource
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.interfaces.utils.formatBolus
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.extensions.toStringMedium
import app.aaps.core.objects.ui.BasalDisplay
import app.aaps.core.objects.ui.SensorGlucose
import app.aaps.core.objects.ui.SensorGlucoseSnapshot
import app.aaps.core.objects.ui.TherapyDisplay
import app.aaps.core.utils.compactDurationLabel
import app.aaps.plugins.main.R
import app.aaps.plugins.main.general.actions.TherapyActionAvailability
import app.aaps.plugins.main.general.overview.compose.HomeMenuItem
import app.aaps.plugins.main.general.overview.compose.HomeUiState
import app.aaps.plugins.main.general.overview.compose.basalDetail
import app.aaps.plugins.main.general.overview.compose.batterySupply
import app.aaps.plugins.main.general.overview.compose.homeActionLayout
import app.aaps.plugins.main.general.overview.compose.keyExpirySupply
import app.aaps.plugins.main.general.overview.compose.recentInsulinEntries
import app.aaps.plugins.main.general.overview.compose.reservoirSupply
import app.aaps.plugins.main.general.overview.notifications.NotificationStore
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Maps the Overview providers into [HomeUiState]: everything on Home except the charts. Reads the
 * database, so call it off the UI thread. Fast compared with [HomeChartLoader], which is why the two
 * are refreshed separately.
 */
class HomeStateBuilder @Inject constructor(
    private val rh: ResourceHelper,
    private val preferences: Preferences,
    private val dateUtil: DateUtil,
    private val profileFunction: ProfileFunction,
    private val profileUtil: ProfileUtil,
    private val persistenceLayer: PersistenceLayer,
    private val processedTbrEbData: ProcessedTbrEbData,
    private val iobCobCalculator: IobCobCalculator,
    private val loop: Loop,
    private val activePlugin: ActivePlugin,
    private val commandQueue: CommandQueue,
    private val xDripSource: XDripSource,
    private val notificationStore: NotificationStore,
    private val decimalFormatter: DecimalFormatter,
    private val config: Config
) {

    fun build(now: Long): HomeUiState {
        val units = profileFunction.getUnits()
        val profile = profileFunction.getProfile()
        val mode = loop.runningMode
        val pump = activePlugin.activePump

        // The newest sensor reading, not the loop's last five-minute bucket and not the chart's series.
        val glucose = SensorGlucoseSnapshot.latest(persistenceLayer, now)
        val isFresh = glucose.isFresh(now)
        val bgMgdl = glucose.reading?.value

        // Read once so the range, comparison and inline target status describe the same target.
        val target = TargetDisplay.at(
            now, persistenceLayer.getTemporaryTargetActiveAt(now),
            profile?.getTargetLowMgdl(), profile?.getTargetHighMgdl()
        )
        val targetRange = target.range(units, profileUtil)
        val tempTarget = target.temporaryTarget?.let { "$targetRange · ${dateUtil.untilString(it.end, rh)}" }

        // Basal is profile-derived, not a confirmed pump delivery rate. Missing is not zero. Without a
        // profile, empty calculator totals do not mean zero active insulin.
        val therapy = TherapyDisplay.load(profileFunction, iobCobCalculator, rh, decimalFormatter, "Overview COB") {
            BasalDisplay.from(iobCobCalculator.getBasalData(it, now), rh)
        }
        val iob = therapy.iob
        val cob = therapy.cob

        // Eventual BG = the algorithm's own output (APSResult.eventualBG via RT). The ONLY forward-
        // looking number on the hero. Hidden when null (open loop / no run yet).
        val rt = loop.lastRun?.constraintsProcessed?.rawData() as? RT
        val eventualMgdl = if (config.APS) rt?.eventualBG else null

        val loopActive = mode == RM.Mode.CLOSED_LOOP || mode == RM.Mode.CLOSED_LOOP_LGS || mode == RM.Mode.SUPER_BOLUS
        val targetEditable = TherapyActionAvailability.tempTarget(target.temporaryTarget != null, profile != null, mode)

        return HomeUiState(
            loopStateLabel = loopLabel(mode),
            loopSubLabel = loopSubLabel(mode, loopActive, now),
            loopTone = loopTone(mode, loopActive),
            looping = loopActive,
            bg = bgMgdl?.let { profileUtil.fromMgdlToStringInUnits(it) } ?: "--",
            bgTone = bgTone(bgMgdl, units),
            bgStale = !isFresh,
            units = if (units == GlucoseUnit.MMOL) "mmol/L" else "mg/dL",
            trendArrow = glucose.trendSymbol(now),
            delta = if (isFresh) glucose.deltaMgdl?.let { profileUtil.fromMgdlToSignedStringInUnits(it) }.orEmpty() else "",
            timeAgo = dateUtil.minOrSecAgo(rh, glucose.reading?.timestamp),
            bgTimestamp = glucose.reading?.timestamp,
            eventualBg = eventualMgdl?.let { profileUtil.fromMgdlToStringInUnits(it) } ?: "",
            stateLine = target.stateLine(bgMgdl, units, profileUtil),
            targetRange = targetRange,
            iob = iob.total,
            iobSub = iob.unavailableReason,
            cob = cob.value,
            cobSub = cob.unavailableReason,
            basal = therapy.basal.rate,
            basalSub = therapy.basal.detail,
            basalDetail = basalDetail(
                now, profile?.getBasal(now), processedTbrEbData.getTempBasalIncludingConvertedExtended(now),
                if (pump.isFakingTempsByExtendedBoluses) null else persistenceLayer.getExtendedBolusActiveAt(now),
                dateUtil::timeString
            ) { rh.gs(app.aaps.core.ui.R.string.pump_base_basal_rate, it) },
            supplies = supplies(pump, now),
            recentCarbs = recentCarbs(now),
            recentInsulin = recentInsulin(now),
            iobBolus = iob.bolus,
            iobBasal = iob.basal,
            tempTarget = tempTarget,
            ready = true,
            actions = actionLayout(pump, mode, targetEditable, tempTarget, now),
            calculatorEnabled = profile != null,
            targetEditable = targetEditable,
            notifications = notificationStore.snapshot().map {
                HomeUiState.Alert(
                    id = it.id,
                    text = it.text,
                    time = dateUtil.timeString(it.date),
                    level = it.level,
                    buttonText = rh.gs(if (it.buttonText != 0) it.buttonText else app.aaps.core.ui.R.string.snooze)
                )
            }
        )
    }

    /**
     * [state] as it reads at [now], without reloading anything: its age label moves on, and a reading
     * that has aged out turns stale and loses its delta and trend. Cheap enough for the UI thread, so a
     * screen coming back never shows an old reading as fresh while the reload is under way.
     */
    fun aged(state: HomeUiState, now: Long): HomeUiState {
        val timestamp = state.bgTimestamp ?: return state
        if (state.bgStale || SensorGlucose.isFresh(timestamp, now)) return state.copy(timeAgo = dateUtil.minOrSecAgo(rh, timestamp))
        return state.copy(timeAgo = dateUtil.minOrSecAgo(rh, timestamp), bgStale = true, delta = "", trendArrow = "")
    }

    /**
     * Colour the BG value against the display HYPO/HYPER thresholds (Overview Low/High marks), not the
     * tighter profile target band, so a BG just above target isn't alarmingly amber. The state line
     * still describes position against the target band.
     */
    private fun bgTone(bgMgdl: Double?, units: GlucoseUnit): AapsTone {
        bgMgdl ?: return AapsTone.Neutral
        val lowMarkMgdl = profileUtil.convertToMgdl(preferences.get(UnitDoubleKey.OverviewLowMark), units)
        val highMarkMgdl = profileUtil.convertToMgdl(preferences.get(UnitDoubleKey.OverviewHighMark), units)
        return when {
            bgMgdl > highMarkMgdl -> AapsTone.High
            bgMgdl < lowMarkMgdl  -> AapsTone.Low
            else                  -> AapsTone.InRange
        }
    }

    private fun loopTone(mode: RM.Mode, loopActive: Boolean): AapsTone = when {
        loopActive                                                       -> AapsTone.InRange
        mode == RM.Mode.OPEN_LOOP                                        -> AapsTone.High
        mode == RM.Mode.DISABLED_LOOP || mode == RM.Mode.DISCONNECTED_PUMP -> AapsTone.Low
        else                                                             -> AapsTone.High // suspended variants
    }

    private fun loopLabel(mode: RM.Mode): String = when (mode) {
        RM.Mode.CLOSED_LOOP       -> rh.gs(app.aaps.core.ui.R.string.closedloop)
        RM.Mode.CLOSED_LOOP_LGS   -> rh.gs(app.aaps.core.ui.R.string.uel_lgs_loop_mode)
        RM.Mode.OPEN_LOOP         -> rh.gs(app.aaps.core.ui.R.string.openloop)
        RM.Mode.DISABLED_LOOP     -> rh.gs(R.string.disabled_loop)
        RM.Mode.DISCONNECTED_PUMP -> rh.gs(app.aaps.core.ui.R.string.disconnected)
        RM.Mode.SUPER_BOLUS       -> rh.gs(app.aaps.core.ui.R.string.superbolus)
        else                      -> rh.gs(app.aaps.core.ui.R.string.pumpsuspended)
    }

    private fun loopSubLabel(mode: RM.Mode, loopActive: Boolean, now: Long): String = when {
        loopActive || mode == RM.Mode.OPEN_LOOP                                                                         ->
            loop.lastRun?.lastAPSRun?.takeIf { it in 1..now }?.let { "· ${dateUtil.minOrSecAgo(rh, it)}" }.orEmpty()

        mode == RM.Mode.SUSPENDED_BY_USER || mode == RM.Mode.DISCONNECTED_PUMP || mode == RM.Mode.SUSPENDED_BY_DST ->
            dateUtil.age(loop.minutesToEndOfSuspend() * 60000L, true, rh)

        else                                                                                                            -> ""
    }

    /**
     * Cannula and sensor age come from therapy events; reservoir and battery only once the pump has
     * reported them.
     */
    private fun supplies(pump: Pump, now: Long): List<HomeUiState.Supply> = buildList {
        persistenceLayer.getLastTherapyRecordUpToNow(TE.Type.CANNULA_CHANGE)?.let {
            add(HomeUiState.Supply(if (pump.pumpDescription.isPatchPump) "Patch" else "Cannula", compactDurationLabel(now - it.timestamp), AapsTone.InRange))
        }
        persistenceLayer.getLastTherapyRecordUpToNow(TE.Type.SENSOR_CHANGE)?.let { add(sensorSupply(now - it.timestamp)) }
        // Draw the reservoir whenever the pump has been read, so an empty cartridge reads "Empty" instead
        // of the pill vanishing. Thresholds are the reservoir preferences the driver alerts on.
        if (pump.isInitialized()) {
            add(
                reservoirSupply(
                    pump.lastKnownLevels.reservoir,
                    preferences.get(IntKey.OverviewResCritical).toDouble(), preferences.get(IntKey.OverviewResWarning).toDouble()
                ) { rh.gs(app.aaps.core.ui.R.string.format_insulin_units, it) }
            )
        }
        // Keep the battery pill stable rather than letting it vanish and reappear.
        pump.lastKnownLevels.battery?.let { add(batterySupply(it)) }
        pump.keyExpiryIndicator?.let { key ->
            val remainingMs = key.remainingMs
            val label = when {
                remainingMs == null -> rh.gs(app.aaps.core.ui.R.string.value_unavailable_short)
                key.due             -> rh.gs(R.string.pump_key_due)
                key.estimated       -> rh.gs(R.string.pump_key_estimated_remaining, compactDurationLabel(remainingMs))
                else                -> compactDurationLabel(remainingMs)
            }
            add(keyExpirySupply(key, rh.gs(R.string.pump_key), label))
        }
    }

    /**
     * A countdown to sensor expiry, or a filling ring during warm-up so an hour without readings reads as
     * "not ready yet" rather than "broken". Life and warm-up are per-sensor-family preferences because a
     * BG broadcast cannot tell them.
     */
    private fun sensorSupply(elapsed: Long): HomeUiState.Supply {
        val lifeMs = TimeUnit.DAYS.toMillis(preferences.get(IntKey.OverviewSensorLifeDays).toLong())
        val warmupMs = TimeUnit.MINUTES.toMillis(preferences.get(IntKey.OverviewSensorWarmupMinutes).toLong())
        if (warmupMs > 0 && elapsed >= 0 && elapsed < warmupMs) {
            val minsLeft = TimeUnit.MILLISECONDS.toMinutes(warmupMs - elapsed) + 1
            return HomeUiState.Supply("Sensor", "Warming up ${minsLeft}m", AapsTone.High, fraction = (elapsed.toFloat() / warmupMs).coerceIn(0f, 1f))
        }
        val remaining = lifeMs - elapsed
        val tone = when {
            remaining < TimeUnit.HOURS.toMillis(12) -> AapsTone.Low
            remaining < TimeUnit.HOURS.toMillis(48) -> AapsTone.High
            else                                    -> AapsTone.InRange
        }
        val label = if (remaining <= 0) "Expired" else compactDurationLabel(remaining)
        return HomeUiState.Supply("Sensor", label, tone, fraction = (remaining.toFloat() / lifeMs).coerceIn(0f, 1f))
    }

    private fun actionLayout(pump: Pump, mode: RM.Mode, targetEditable: Boolean, tempTarget: String?, now: Long) = run {
        val extendedBolusAvailable = TherapyActionAvailability.extendedBolus(
            pump.pumpDescription.isExtendedBolusCapable, pump.isInitialized(), pump.isSuspended(), mode,
            pump.isFakingTempsByExtendedBoluses, config.AAPSCLIENT
        )
        val runningExtendedBolus = if (extendedBolusAvailable) persistenceLayer.getExtendedBolusActiveAt(now) else null
        homeActionLayout(
            showCalculator = preferences.get(BooleanKey.OverviewShowWizardButton),
            showCarbs = preferences.get(BooleanKey.OverviewShowCarbsButton),
            showInsulin = preferences.get(BooleanKey.OverviewShowInsulinButton),
            tempTarget = if (targetEditable) HomeMenuItem.TempTarget(tempTarget) else null,
            extendedBolus = if (extendedBolusAvailable) HomeMenuItem.ExtendedBolus(
                status = runningExtendedBolus?.toStringMedium(dateUtil, rh),
                // A cancel already queued cannot be confirmed a second time.
                enabled = runningExtendedBolus == null || !commandQueue.extendedBolusInQueue()
            ) else null,
            calibration = xDripSource.isEnabled()
        )
    }

    /**
     * Boluses and extended boluses for the IOB-tap undo sheet, newest first. Six hours is longer than any
     * sane DIA, so every dose still contributing to the IOB on screen can be taken back out. Extended
     * boluses are looked up a day back so a long one that started earlier but delivered inside the window
     * is not missed.
     */
    private fun recentInsulin(now: Long): List<HomeUiState.InsulinEntry> {
        val windowStart = now - RECENT_WINDOW_MS
        return recentInsulinEntries(
            boluses = persistenceLayer.getBolusesFromTime(windowStart, false).blockingGet(),
            extendedBoluses = persistenceLayer.getExtendedBolusesStartingFromTimeToTime(now - TimeUnit.DAYS.toMillis(1), now, false),
            windowStart = windowStart,
            now = now,
            limit = RECENT_LIMIT,
            timeString = dateUtil::timeString,
            unitsString = { rh.gs(app.aaps.core.ui.R.string.format_insulin_units_label, formatBolus(it)) }
        )
    }

    /** Carb entries for the COB-tap undo sheet, newest first. */
    private fun recentCarbs(now: Long): List<HomeUiState.CarbEntry> =
        persistenceLayer.getCarbsFromTimeNotExpanded(now - RECENT_WINDOW_MS, false).blockingGet()
            .filter { it.amount > 0 }
            .take(RECENT_LIMIT)
            .map {
                HomeUiState.CarbEntry(
                    id = it.id,
                    time = dateUtil.timeString(it.timestamp),
                    grams = rh.gs(app.aaps.core.objects.R.string.format_carbs, it.amount.toInt()),
                    timestamp = it.timestamp,
                    amount = it.amount.toInt()
                )
            }

    private companion object {

        val RECENT_WINDOW_MS = TimeUnit.HOURS.toMillis(6)
        const val RECENT_LIMIT = 10
    }
}
