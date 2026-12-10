package app.aaps.core.compose.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.aaps.core.compose.theme.AapsTheme
import app.aaps.core.compose.theme.AapsUiMode
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test

class NumericInputTest {
    @get:Rule val compose = createComposeRule()

    @Test fun draftsSurviveRestorationAndReconcileWithBoundsAndExternalValues() {
        val restoration = StateRestorationTester(compose)
        var value by mutableStateOf(8.0)
        var max by mutableStateOf(100.0)
        var valid = false
        val commits = mutableListOf<Double>()
        restoration.setContent {
            AapsTheme { NumberField("Amount", value, { value = it; commits.add(it) }, 1.0, 5.0, max, 0, unit = "g", onValidityChange = { valid = it }) }
        }
        val field = compose.onNodeWithContentDescription("Amount")
        field.performTextReplacement("")
        field.performTextReplacement("1")
        compose.runOnIdle { assertThat(valid).isFalse(); assertThat(commits).isEmpty(); assertThat(value).isEqualTo(8.0) }
        field.assertTextEquals("1")
        restoration.emulateSavedInstanceStateRestore()
        field.assertTextEquals("1")
        compose.runOnIdle { assertThat(valid).isFalse(); assertThat(commits).isEmpty() }
        field.performTextReplacement("12")
        compose.runOnIdle { assertThat(valid).isTrue(); assertThat(commits).containsExactly(12.0) }
        field.assertTextEquals("12")
        compose.runOnIdle { max = 7.0 }
        compose.runOnIdle { assertThat(valid).isFalse(); assertThat(value).isEqualTo(12.0) }
        field.assertTextEquals("12")
        field.performTextReplacement("-")
        compose.runOnIdle { value = 6.0 }
        field.assertTextEquals("6")
        compose.runOnIdle { assertThat(valid).isTrue() }
        field.performTextReplacement("12")
        compose.runOnIdle { assertThat(valid).isFalse(); max = 20.0 }
        compose.runOnIdle { assertThat(value).isEqualTo(12.0); assertThat(valid).isTrue() }
        field.assertTextEquals("12")
    }

    @Test fun unitAndNamedBoundSurviveTwoHundredPercentFont() {
        var value by mutableStateOf(0.0)
        var precision = false
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                AapsTheme(mode = AapsUiMode.DARK) { Column(Modifier.width(280.dp)) {
                    NumericInput(value, { value = it }, NumericSpec(0.0, 0.063, 0.025, 2), "U", "Insulin", onPrecisionInsufficient = { precision = it })
                } }
            }
        }
        val plus = compose.onNodeWithContentDescription("Add 0.025 U Insulin")
        plus.performClick()
        compose.runOnIdle { assertThat(value).isEqualTo(0.025); assertThat(precision).isTrue() }
        val field = compose.onNodeWithContentDescription("Insulin")
        field.assertTextEquals("0.025")
        field.performTextReplacement("0.063")
        plus.assertIsNotEnabled()
        compose.onNodeWithText("Max 0.063 U").assertIsDisplayed()
        compose.onNodeWithText("U").assertIsDisplayed()
        val unit = compose.onNodeWithText("U").fetchSemanticsNode().boundsInRoot
        val entry = field.fetchSemanticsNode().boundsInRoot
        assertThat(entry.right).isAtMost(unit.left)
    }

    @Test fun outOfRangeDraftsRecoverAtTheBoundsWithoutMovingTheNextControl() {
        var value by mutableStateOf(2.0)
        compose.setContent {
            AapsTheme { Column(Modifier.width(360.dp)) {
                NumericInput(value, { value = it }, NumericSpec(1.0, 3.0, 0.5, 1), "U", "Insulin")
                Text("below", Modifier.testTag("below"))
            } }
        }
        fun belowTop() = compose.onNodeWithTag("below").fetchSemanticsNode().boundsInRoot.top
        val quiet = belowTop()
        val field = compose.onNodeWithContentDescription("Insulin")
        val minus = compose.onNodeWithContentDescription("Subtract 0.5 U Insulin")
        val plus = compose.onNodeWithContentDescription("Add 0.5 U Insulin")
        field.performTextReplacement("12")
        compose.onNodeWithText("Max 3.0 U").assertIsDisplayed()
        assertThat(belowTop()).isEqualTo(quiet)
        // Over the maximum: only the button that points back toward the range works, and it lands on the bound.
        plus.assertIsNotEnabled()
        minus.assertIsEnabled()
        minus.performClick()
        field.assertTextEquals("3.0")
        compose.runOnIdle { assertThat(value).isEqualTo(3.0) }
        field.performTextReplacement("0.5")
        minus.assertIsNotEnabled()
        plus.assertIsEnabled()
        plus.performClick()
        field.assertTextEquals("1.0")
        compose.onNodeWithText("Min 1.0 U").assertIsDisplayed()
        assertThat(belowTop()).isEqualTo(quiet)
        compose.runOnIdle { assertThat(value).isEqualTo(1.0) }
        // A draft that is not a number has nothing to step from.
        field.performTextReplacement("-")
        minus.assertIsNotEnabled()
        plus.assertIsNotEnabled()
    }

    @Test fun valueAndUnitReadAsOneCentredGroupAndTheWholeFieldTakesTheTap() {
        compose.setContent {
            AapsTheme { Column(Modifier.width(360.dp)) {
                NumericInput(2.5, {}, NumericSpec(0.0, 10.0, 0.5, 1), "U", "Insulin")
            } }
        }
        val minus = compose.onNodeWithContentDescription("Subtract 0.5 U Insulin").fetchSemanticsNode().boundsInRoot
        val plus = compose.onNodeWithContentDescription("Add 0.5 U Insulin").fetchSemanticsNode().boundsInRoot
        val field = compose.onNodeWithContentDescription("Insulin")
        val node = field.fetchSemanticsNode()
        val entry = node.boundsInRoot
        val unit = compose.onNodeWithText("U").fetchSemanticsNode().boundsInRoot
        val dp = compose.density.density
        // Where the digits are drawn, not the field's bounds: a field can span the gap with its
        // number pushed against one end.
        val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
        val digitsLeft = entry.left + layout.getLineLeft(0)
        val digitsRight = entry.left + layout.getLineRight(0)
        // The unit follows the number rather than sitting at the far end of the field...
        assertThat(unit.left - digitsRight).isAtMost(8 * dp)
        // ...and the two are centred together between − and +.
        val groupCentre = (digitsLeft + unit.right) / 2
        val gapCentre = (minus.right + plus.left) / 2
        assertThat(groupCentre).isWithin(4 * dp).of(gapCentre)
        // Tapping the fill beside the digits still lands in the field.
        compose.onRoot().performTouchInput { click(Offset(plus.left - 24 * dp, entry.center.y)) }
        field.assertIsFocused()
    }

    @Test fun focusingAPrefilledValuePutsTheCursorAfterIt() {
        var value by mutableStateOf(2.5)
        compose.setContent {
            AapsTheme { Column(Modifier.width(360.dp)) {
                NumericInput(value, { value = it }, NumericSpec(0.0, 100.0, 0.5, 1), "U", "Insulin")
            } }
        }
        val plus = compose.onNodeWithContentDescription("Add 0.5 U Insulin").fetchSemanticsNode().boundsInRoot
        val field = compose.onNodeWithContentDescription("Insulin")
        val entry = field.fetchSemanticsNode().boundsInRoot
        val dp = compose.density.density
        // Tap the fill beside the digits, not the digits.
        compose.onRoot().performTouchInput { click(Offset(plus.left - 24 * dp, entry.center.y)) }
        field.assertIsFocused()
        field.performTextInput("5")
        field.assertTextEquals("2.55")
        field.performTextReplacement("4")
        compose.onNodeWithContentDescription("Add 0.5 U Insulin").performClick()
        field.assertTextEquals("4.5")
        field.performTextInput("2")
        field.assertTextEquals("4.52")
        compose.runOnIdle { assertThat(value).isEqualTo(4.52) }
    }

    @Test fun anExternalValueReplacesTheDraftWithoutPublishingIt() {
        var value by mutableStateOf(2.0)
        val commits = mutableListOf<Double>()
        val validity = mutableListOf<Boolean>()
        compose.setContent {
            AapsTheme { NumericInput(value, { value = it; commits.add(it) }, NumericSpec(0.0, 20.0, 0.5, 1), "U", "Insulin", onValidityChange = { validity.add(it) }) }
        }
        val field = compose.onNodeWithContentDescription("Insulin")
        field.performTextReplacement("12.5")
        compose.runOnIdle { commits.clear(); validity.clear(); value = 3.0 }
        field.assertTextEquals("3.0")
        compose.runOnIdle { assertThat(commits).isEmpty(); assertThat(validity).doesNotContain(false); assertThat(value).isEqualTo(3.0) }
    }
}
