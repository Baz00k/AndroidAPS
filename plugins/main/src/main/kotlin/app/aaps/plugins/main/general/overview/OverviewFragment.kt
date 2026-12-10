package app.aaps.plugins.main.general.overview

import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import app.aaps.core.compose.theme.AapsTheme
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.data.ue.ValueWithUnit
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.overview.OverviewData
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.protection.ProtectionCheck
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.AapsSchedulers
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventAcceptOpenLoopChange
import app.aaps.core.interfaces.rx.events.EventBucketedDataCreated
import app.aaps.core.interfaces.rx.events.EventEffectiveProfileSwitchChanged
import app.aaps.core.interfaces.rx.events.EventExtendedBolusChange
import app.aaps.core.interfaces.rx.events.EventLoopUpdateGui
import app.aaps.core.interfaces.rx.events.EventNewBG
import app.aaps.core.interfaces.rx.events.EventNewOpenLoopNotification
import app.aaps.core.interfaces.rx.events.EventPreferenceChange
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.rx.events.EventRefreshOverview
import app.aaps.core.interfaces.rx.events.EventRunningModeChange
import app.aaps.core.interfaces.rx.events.EventScale
import app.aaps.core.interfaces.rx.events.EventTempBasalChange
import app.aaps.core.interfaces.rx.events.EventTempTargetChange
import app.aaps.core.interfaces.rx.events.EventUpdateOverviewCalcProgress
import app.aaps.core.interfaces.rx.events.EventUpdateOverviewGraph
import app.aaps.core.interfaces.rx.events.EventUpdateOverviewIobCob
import app.aaps.core.interfaces.rx.events.EventUpdateOverviewSensitivity
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.fabric.FabricPrivacy
import app.aaps.core.keys.BooleanNonKey
import app.aaps.core.keys.IntNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.ui.UIRunnable
import app.aaps.core.ui.activities.DrawsToBottomEdge
import app.aaps.core.ui.dialogs.OKDialog
import app.aaps.plugins.main.general.actions.ExtendedBolusActions
import app.aaps.plugins.main.general.overview.compose.AdditionalGraphSettings
import app.aaps.plugins.main.general.overview.compose.ChartPanState
import app.aaps.plugins.main.general.overview.compose.ChartWindow
import app.aaps.plugins.main.general.overview.compose.HomeActions
import app.aaps.plugins.main.general.overview.compose.HomeAdditionalGraphs
import app.aaps.plugins.main.general.overview.compose.HomeChartData
import app.aaps.plugins.main.general.overview.compose.HomeGlucoseChart
import app.aaps.plugins.main.general.overview.compose.HomeGraphSettings
import app.aaps.plugins.main.general.overview.compose.HomeScreen
import app.aaps.plugins.main.general.overview.compose.HomeUiState
import app.aaps.plugins.main.general.overview.compose.forDisplay
import app.aaps.plugins.main.general.overview.compose.rememberChartInsets
import app.aaps.plugins.main.general.overview.notifications.NotificationStore
import app.aaps.plugins.main.general.overview.notifications.events.EventUpdateOverviewNotification
import dagger.android.support.DaggerFragment
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.kotlin.plusAssign
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Home. Two independent refreshes feed the screen, each on its own background thread:
 * - the home state ([HomeStateBuilder]): glucose headline, loop, IOB/COB, supplies, actions. Fast.
 * - the charts ([HomeChartLoader]): a day of replayed basal and IOB. Slow.
 * They never wait on each other, so returning to Home shows the current glucose without waiting for
 * the charts to be rebuilt.
 */
class OverviewFragment : DaggerFragment(), DrawsToBottomEdge {

    @Inject lateinit var aapsSchedulers: AapsSchedulers
    @Inject lateinit var preferences: Preferences
    @Inject lateinit var rxBus: RxBus
    @Inject lateinit var rh: ResourceHelper
    @Inject lateinit var activePlugin: ActivePlugin
    @Inject lateinit var notificationStore: NotificationStore
    @Inject lateinit var config: Config
    @Inject lateinit var protectionCheck: ProtectionCheck
    @Inject lateinit var fabricPrivacy: FabricPrivacy
    @Inject lateinit var dateUtil: DateUtil
    @Inject lateinit var persistenceLayer: PersistenceLayer
    @Inject lateinit var overviewData: OverviewData
    @Inject lateinit var uiInteraction: UiInteraction
    @Inject lateinit var commandQueue: CommandQueue
    @Inject lateinit var extendedBolusActions: ExtendedBolusActions
    @Inject lateinit var homeStateBuilder: HomeStateBuilder
    @Inject lateinit var homeChartLoader: HomeChartLoader

    private val disposable = CompositeDisposable()
    private val extendedBolusCancelGuard = ExtendedBolusActions.CancelGuard()

    private val homeState = mutableStateOf(HomeUiState())
    private val chartData = mutableStateOf(HomeChartData())
    private val graphSettings = mutableStateOf(HomeGraphSettings())
    private val additionalGraphSettings = mutableStateOf(AdditionalGraphSettings.decode(""))
    // The visible range is UI state: switching it re-windows the loaded snapshot immediately, with
    // no rebuild. The horizontal position is shared by every graph panel and never read off-thread.
    private val chartRangeHours = mutableStateOf(6)
    private val chartPan = ChartPanState()

    private val main = Handler(Looper.getMainLooper())
    private val stateWorker = RefreshWorker("OverviewState") { refreshState() }
    private val chartWorker = RefreshWorker("OverviewChart") { refreshChart() }
    private val periodicRefresh = object : Runnable {
        override fun run() {
            refreshAll(0)
            main.postDelayed(this, PERIODIC_REFRESH_MS)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        ComposeView(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        chartRangeHours.value = overviewData.rangeToDisplay
        val actions = buildHomeActions()
        (view as ComposeView).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                AapsTheme {
                    val settings = graphSettings.value
                    val displayed = remember(chartData.value, settings) { chartData.value.forDisplay(settings) }
                    // Width depends on the chosen range and whether forecasts are switched on — never on
                    // whether a forecast is currently available.
                    val window = ChartWindow.of(chartRangeHours.value, settings.forecasts.isNotEmpty())
                    val insets = rememberChartInsets(displayed, additionalGraphSettings.value)
                    HomeScreen(
                        state = homeState.value,
                        actions = actions,
                        graph = { HomeGlucoseChart(displayed, window, chartPan, Modifier.fillMaxWidth(), settings, insets) },
                        additionalGraphs = { HomeAdditionalGraphs(displayed, additionalGraphSettings.value, window, chartPan, insets) }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Nothing refreshes Home while it is off screen, so the glucose it shows may be minutes old.
        // Until the reload lands, show it for what it is now; reload before subscribing, so the reload
        // is not queued behind events delivered on resume.
        homeState.value = homeStateBuilder.aged(homeState.value, dateUtil.now())
        refreshAll(0)
        // Preferences is a separate activity; this fragment can resume without recreating its view.
        graphSettings.value = HomeGraphSettings.decode(preferences.get(StringNonKey.OverviewGlucoseGraphSettings))
        additionalGraphSettings.value = AdditionalGraphSettings.decode(preferences.get(StringNonKey.OverviewAdditionalGraphs))
        // Coming back to Home shows the present, not wherever the graph was left paused.
        chartPan.returnToLive()
        main.postDelayed(periodicRefresh, PERIODIC_REFRESH_MS)

        val overviewBus = activePlugin.activeOverview.overviewBus
        // A recalculated IOB/COB or a changed notification affects the home state only.
        disposable += Observable.merge(
            overviewBus.toObservable(EventUpdateOverviewIobCob::class.java).debounce(1L, TimeUnit.SECONDS),
            overviewBus.toObservable(EventUpdateOverviewNotification::class.java)
        ).subscribe({ stateWorker.request(0) }, fabricPrivacy::logException)
        disposable += overviewBus.toObservable(EventUpdateOverviewGraph::class.java)
            .debounce(1L, TimeUnit.SECONDS)
            .subscribe({ refreshAll(0) }, fabricPrivacy::logException)
        disposable += Observable.merge(
            listOf(
                overviewBus.toObservable(EventUpdateOverviewCalcProgress::class.java),
                overviewBus.toObservable(EventUpdateOverviewSensitivity::class.java),
                rxBus.toObservable(EventNewBG::class.java),
                rxBus.toObservable(EventBucketedDataCreated::class.java),
                rxBus.toObservable(EventLoopUpdateGui::class.java),
                rxBus.toObservable(EventAcceptOpenLoopChange::class.java),
                rxBus.toObservable(EventNewOpenLoopNotification::class.java),
                rxBus.toObservable(EventPreferenceChange::class.java),
                rxBus.toObservable(EventEffectiveProfileSwitchChanged::class.java),
                rxBus.toObservable(EventTempTargetChange::class.java),
                rxBus.toObservable(EventExtendedBolusChange::class.java),
                rxBus.toObservable(EventTempBasalChange::class.java),
                rxBus.toObservable(EventRunningModeChange::class.java)
            )
        ).subscribe({ refreshAll(COALESCE_MS) }, fabricPrivacy::logException)
        disposable += rxBus.toObservable(EventRefreshOverview::class.java)
            .subscribe({ refreshAll(if (it.now) 0 else COALESCE_MS) }, fabricPrivacy::logException)
        disposable += rxBus.toObservable(EventScale::class.java)
            .observeOn(aapsSchedulers.main)
            .subscribe({ setRange(it.hours) }, fabricPrivacy::logException)
        disposable += rxBus.toObservable(EventPumpStatusChanged::class.java)
            .delay(30, TimeUnit.MILLISECONDS, aapsSchedulers.main)
            .subscribe({ overviewData.pumpStatus = it.getStatus(requireContext()) }, fabricPrivacy::logException)

        popupBolusDialogIfRunning()
    }

    override fun onPause() {
        super.onPause()
        disposable.clear()
        main.removeCallbacks(periodicRefresh)
        stateWorker.cancel()
        chartWorker.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        stateWorker.quit()
        chartWorker.quit()
    }

    /** Refresh everything after [delayMs]; requests inside the delay collapse into one refresh. */
    private fun refreshAll(delayMs: Long) {
        stateWorker.request(delayMs)
        chartWorker.request(delayMs)
    }

    /** Runs on [stateWorker]. */
    private fun refreshState() {
        if (!config.appInitialized) return
        val state = try {
            homeStateBuilder.build(dateUtil.now())
        } catch (e: Exception) {
            fabricPrivacy.logException(e)
            // Do not keep showing a seemingly fresh reading when the current one cannot be read.
            HomeUiState()
        }
        main.post {
            if (view == null) return@post
            // A refresh that started before the app went to the background can land after it returns;
            // age it so its reading cannot read as fresh. The range selector is UI state and may have
            // moved while this state was being built.
            homeState.value = homeStateBuilder.aged(state, dateUtil.now()).copy(graphRangeHours = chartRangeHours.value)
        }
    }

    /** Runs on [chartWorker]. */
    private fun refreshChart() {
        if (!config.appInitialized) return
        val chart = try {
            homeChartLoader.load(dateUtil.now())
        } catch (e: Exception) {
            fabricPrivacy.logException(e)
            HomeChartData()
        }
        main.post { if (view != null) chartData.value = chart }
    }

    /** Re-window now and move the selector with it, instead of waiting for the next refresh. */
    private fun setRange(hours: Int) {
        overviewData.rangeToDisplay = hours
        chartRangeHours.value = hours
        homeState.value = homeState.value.copy(graphRangeHours = hours)
        preferences.put(IntNonKey.RangeToDisplay, hours)
        rxBus.send(EventPreferenceChange(IntNonKey.RangeToDisplay.key))
        preferences.put(BooleanNonKey.ObjectivesScaleUsed, true)
    }

    /** Wire the Home actions to the protected dialog paths. */
    private fun buildHomeActions(): HomeActions {
        fun bolusProtected(run: () -> Unit) = activity?.let { act ->
            if (childFragmentManager.isStateSaved) return@let
            protectionCheck.queryProtection(act, ProtectionCheck.Protection.BOLUS, UIRunnable { if (isAdded) run() })
        }
        return HomeActions(
            onCalculator = { bolusProtected { uiInteraction.runWizardDialog(childFragmentManager) } },
            onCarbs = { bolusProtected { uiInteraction.runCarbsDialog(childFragmentManager) } },
            onInsulin = { bolusProtected { uiInteraction.runInsulinDialog(childFragmentManager) } },
            onTempTarget = { bolusProtected { uiInteraction.runTempTargetDialog(childFragmentManager) } },
            onExtendedBolus = { activity?.let { if (!childFragmentManager.isStateSaved) extendedBolusActions.start(it, childFragmentManager) } },
            onCancelExtendedBolus = { activity?.let { extendedBolusActions.confirmCancel(it, Sources.Overview, extendedBolusCancelGuard) { refreshAll(COALESCE_MS) } } },
            onCalibration = { bolusProtected { uiInteraction.runCalibrationDialog(childFragmentManager) } },
            onLoop = { bolusProtected { uiInteraction.runLoopDialog(childFragmentManager, 1) } },
            onDeleteCarb = { entry -> bolusProtected { removeCarbEntry(entry) } },
            onDeleteInsulin = { entry -> bolusProtected { removeInsulinEntry(entry) } },
            // Persists RangeToDisplay through the EventScale path.
            onRange = { hours -> rxBus.send(EventScale(hours)) },
            onDismissAlert = { alert ->
                context?.let { ctx ->
                    notificationStore.snapshot().firstOrNull { it.id == alert.id }?.let { notificationStore.dismiss(it, ctx) }
                }
                stateWorker.request(0)
            }
        )
    }

    /**
     * Undo a recent carb entry from the COB-tap sheet. Confirms first, then invalidates through the
     * persistence layer with a user-entry audit log. The IOB/COB recalculation that follows refreshes Home.
     */
    private fun removeCarbEntry(entry: HomeUiState.CarbEntry) {
        val activity = activity ?: return
        OKDialog.showConfirmation(
            activity,
            rh.gs(app.aaps.core.ui.R.string.removerecord),
            rh.gs(app.aaps.core.ui.R.string.carbs) + ": " + entry.grams + "\n" +
                rh.gs(app.aaps.core.ui.R.string.date) + ": " + dateUtil.dateAndTimeString(entry.timestamp),
            Runnable {
                disposable += persistenceLayer.invalidateCarbs(
                    entry.id,
                    action = Action.CARBS_REMOVED,
                    source = Sources.Overview,
                    listValues = listOf(
                        ValueWithUnit.Timestamp(entry.timestamp),
                        ValueWithUnit.Gram(entry.amount)
                    )
                ).subscribe()
            }
        )
    }

    /**
     * Undo a recent bolus or extended bolus from the IOB-tap sheet. Confirms first, then invalidates
     * through the persistence layer with a user-entry audit log.
     * This is the repair path for insulin the pump never delivered: an unconfirmed dose is recorded on
     * purpose so IOB is not under-counted, and when the pump turns out to have been stopped or empty that
     * record has to be removable. Removal never commands the pump, so a running extended bolus is refused
     * (here and again inside the database transaction) until it has been cancelled or has finished.
     */
    private fun removeInsulinEntry(entry: HomeUiState.InsulinEntry) {
        val activity = activity ?: return
        if (!entry.removable) return
        val extended = entry.type == HomeUiState.InsulinType.EXTENDED
        OKDialog.showConfirmation(
            activity,
            rh.gs(app.aaps.core.ui.R.string.removerecord),
            rh.gs(if (extended) app.aaps.core.ui.R.string.extended_bolus else app.aaps.core.ui.R.string.bolus) + ": " + entry.units + "\n" +
                rh.gs(app.aaps.core.ui.R.string.date) + ": " + dateUtil.dateAndTimeString(entry.timestamp) +
                if (extended) "\n\nThis removes the record only. It does not change anything on the pump." else "",
            Runnable {
                disposable += if (extended)
                    persistenceLayer.invalidateEndedExtendedBolus(
                        entry.id,
                        action = Action.EXTENDED_BOLUS_REMOVED,
                        source = Sources.Overview,
                        listValues = listOf(
                            ValueWithUnit.Timestamp(entry.timestamp),
                            ValueWithUnit.Insulin(entry.amount),
                            ValueWithUnit.UnitPerHour(entry.amount * 3_600_000.0 / entry.durationMs),
                            ValueWithUnit.Minute((entry.durationMs / 60_000).toInt())
                        )
                    ).observeOn(aapsSchedulers.main).subscribe({ result ->
                        if (result.refusedActive.isNotEmpty())
                            this.activity?.let {
                                OKDialog.show(it, rh.gs(app.aaps.core.ui.R.string.removerecord), "The extended bolus is still running. Cancel it before removing the record.")
                            }
                    }, fabricPrivacy::logException)
                else
                    persistenceLayer.invalidateBolus(
                        entry.id,
                        action = Action.BOLUS_REMOVED,
                        source = Sources.Overview,
                        listValues = listOf(
                            ValueWithUnit.Timestamp(entry.timestamp),
                            ValueWithUnit.Insulin(entry.amount)
                        )
                    ).subscribe()
            }
        )
    }

    /** Reopen the progress of a running manual bolus. */
    private fun popupBolusDialogIfRunning() {
        if (!commandQueue.bolusInQueue() || BolusProgressData.bolusEnded || BolusProgressData.isSMB) return
        activity?.let { activity ->
            protectionCheck.queryProtection(activity, ProtectionCheck.Protection.BOLUS, UIRunnable {
                if (isAdded) uiInteraction.runBolusProgressDialog(childFragmentManager)
            })
        }
    }

    private companion object {

        const val COALESCE_MS = 500L
        const val PERIODIC_REFRESH_MS = 60_000L
    }
}

/**
 * A background thread that runs one refresh at a time. Requests made while one is pending collapse
 * into it, keeping the earliest deadline, so a burst of events costs one refresh and never postpones
 * an immediate one. Called from the main thread and from event publishers' threads.
 */
private class RefreshWorker(name: String, private val refresh: () -> Unit) {

    private val thread = HandlerThread(name).also { it.start() }
    private val handler = Handler(thread.looper)
    private var due: Long? = null // uptime the pending refresh runs at; null when none is pending
    private val task = Runnable {
        synchronized(this) { due = null }
        refresh()
    }

    @Synchronized fun request(delayMs: Long) {
        val at = SystemClock.uptimeMillis() + delayMs
        if (due?.let { it <= at } == true) return
        handler.removeCallbacks(task)
        handler.postAtTime(task, at)
        due = at
    }

    @Synchronized fun cancel() {
        handler.removeCallbacks(task)
        due = null
    }

    fun quit() {
        cancel()
        thread.quitSafely()
    }
}
