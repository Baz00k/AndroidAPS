package app.aaps.plugins.main.general.overview

import app.aaps.core.data.model.GV
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.source.XDripSource
import app.aaps.core.objects.ui.SensorGlucoseSnapshot
import app.aaps.plugins.main.general.overview.notifications.NotificationStore
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import io.reactivex.rxjava3.core.Single
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.whenever

class HomeStateBuilderTest : TestBaseWithProfile() {

    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var loop: Loop
    @Mock lateinit var commandQueue: CommandQueue
    @Mock lateinit var xDripSource: XDripSource
    @Mock lateinit var notificationStore: NotificationStore

    private lateinit var builder: HomeStateBuilder

    private fun reading(ageMs: Long, value: Double, id: Long, arrow: TrendArrow = TrendArrow.NONE) = GV(
        id = id, timestamp = now - ageMs, value = value, raw = value, noise = null,
        trendArrow = arrow, sourceSensor = SourceSensor.LIBRE_3
    )

    private fun sensorHistory(vararg readings: GV) {
        whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(now - SensorGlucoseSnapshot.LATEST_WINDOW_MS, now, true)).thenReturn(readings.toList())
        whenever(persistenceLayer.getLastGlucoseValue()).thenReturn(readings.maxByOrNull { it.timestamp })
    }

    @BeforeEach
    fun setup() {
        whenever(profileFunction.getUnits()).thenReturn(GlucoseUnit.MGDL)
        whenever(loop.runningMode).thenReturn(RM.Mode.CLOSED_LOOP)
        whenever(persistenceLayer.getBolusesFromTime(any(), any())).thenReturn(Single.just(emptyList()))
        whenever(persistenceLayer.getCarbsFromTimeNotExpanded(any(), any())).thenReturn(Single.just(emptyList()))
        whenever(notificationStore.snapshot()).thenReturn(emptyList())
        whenever(rh.gs(any<Int>())).thenReturn("")
        whenever(rh.gs(any<Int>(), anyOrNull())).thenReturn("")
        builder = HomeStateBuilder(
            rh, preferences, dateUtil, profileFunction, profileUtil, persistenceLayer, processedTbrEbData, iobCobCalculator,
            loop, activePlugin, commandQueue, xDripSource, notificationStore, decimalFormatter, config
        )
    }

    @Test fun `headline shows the newest sensor reading with its five-minute delta and trend`() {
        sensorHistory(reading(6 * 60_000L, 110.0, 1), reading(60_000L, 120.0, 2, TrendArrow.FORTY_FIVE_UP))

        val state = builder.build(now)

        assertThat(state.bg).isEqualTo("120")
        assertThat(state.bgStale).isFalse()
        assertThat(state.delta).isEqualTo("+10")
        assertThat(state.trendArrow).isEqualTo(TrendArrow.FORTY_FIVE_UP.symbol)
    }

    @Test fun `an old reading stays visible but reads stale, without delta or trend`() {
        sensorHistory()
        whenever(persistenceLayer.getLastGlucoseValue()).thenReturn(reading(20 * 60_000L, 120.0, 1, TrendArrow.FLAT))

        val state = builder.build(now)

        assertThat(state.bg).isEqualTo("120")
        assertThat(state.bgStale).isTrue()
        assertThat(state.delta).isEmpty()
        assertThat(state.trendArrow).isEmpty()
    }

    @Test fun `no reading at all shows no value`() {
        sensorHistory()

        val state = builder.build(now)

        assertThat(state.bg).isEqualTo("--")
        assertThat(state.bgStale).isTrue()
    }

    @Test fun `a shown reading that ages past freshness turns stale without a reload`() {
        sensorHistory(reading(6 * 60_000L, 110.0, 1), reading(60_000L, 120.0, 2, TrendArrow.FORTY_FIVE_UP))
        val shown = builder.build(now)

        val minutesLater = builder.aged(shown, now + 7 * 60_000L)
        assertThat(minutesLater.bgStale).isFalse()
        assertThat(minutesLater.delta).isEqualTo("+10")

        val muchLater = builder.aged(shown, now + 30 * 60_000L)
        assertThat(muchLater.bg).isEqualTo("120")
        assertThat(muchLater.bgStale).isTrue()
        assertThat(muchLater.delta).isEmpty()
        assertThat(muchLater.trendArrow).isEmpty()
    }

    @Test fun `freshness ends exactly nine minutes after the reading`() {
        sensorHistory(reading(6 * 60_000L, 110.0, 1), reading(60_000L, 120.0, 2, TrendArrow.FORTY_FIVE_UP))
        val shown = builder.build(now)
        val readingTime = now - 60_000L

        assertThat(builder.aged(shown, readingTime + 9 * 60_000L - 1).bgStale).isFalse()
        assertThat(builder.aged(shown, readingTime + 9 * 60_000L).bgStale).isTrue()
    }

    @Test fun `ageing never makes a stale or missing reading fresh`() {
        sensorHistory()
        whenever(persistenceLayer.getLastGlucoseValue()).thenReturn(reading(20 * 60_000L, 120.0, 1))
        val stale = builder.build(now)
        // Even with the clock moved back to when the reading was taken.
        assertThat(builder.aged(stale, now - 20 * 60_000L).bgStale).isTrue()

        whenever(persistenceLayer.getLastGlucoseValue()).thenReturn(null)
        val none = builder.build(now)
        assertThat(builder.aged(none, now)).isEqualTo(none)
    }
}
