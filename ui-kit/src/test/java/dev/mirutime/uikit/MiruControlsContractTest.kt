package dev.mirutime.uikit

import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiruControlsContractTest {
    private fun source(name: String): String = sequenceOf(
        File("src/main/java/dev/mirutime/uikit/$name.kt"),
        File("ui-kit/src/main/java/dev/mirutime/uikit/$name.kt"),
    ).first { it.isFile }.readText()

    @Test
    fun `button and icon roles keep visual and minimum target sizes separate`() {
        assertEquals(48.dp, MiruButtonStyle.Primary.minVisualHeight())
        assertEquals(48.dp, MiruButtonStyle.InversePrimary.minVisualHeight())
        listOf(MiruButtonStyle.Secondary, MiruButtonStyle.Destructive, MiruButtonStyle.Text).forEach {
            assertEquals(40.dp, it.minVisualHeight())
        }
        assertEquals(40.dp, MiruSize.RowDense)
        assertEquals(20.dp, MiruSize.IconSlot)
        assertEquals(24.dp, MiruSize.Chip)
        assertEquals(48.dp, MiruSize.Touch)
        assertEquals(40.dp, MiruSize.Control)
        assertEquals(1.dp, MiruSize.Stroke)
        assertEquals(2.dp, MiruSize.StrokeFocus)
        assertEquals(22.dp, MiruSize.Icon)
        assertEquals(18.dp, MiruSize.IconCompact)
        assertEquals(listOf(MiruIconButtonStyle.Bare, MiruIconButtonStyle.Plate), MiruIconButtonStyle.entries.toList())
    }

    @Test
    fun `compact plate keeps a 32dp face on a 48dp slot and never derives enabled from busy`() {
        val compact = source("MiruCompactButton")
        assertEquals(32.dp, MiruSize.ButtonCompact)
        assertEquals(48.dp, MiruSize.Touch)
        assertTrue(compact.contains("heightIn(min = MiruSize.Touch)"))
        assertTrue(compact.contains("height(MiruSize.ButtonCompact)"))
        assertFalse(compact.contains("enabled && !busy"))
        assertTrue(compact.contains("ProgressBarRangeInfo.Indeterminate"))
    }

    @Test
    fun `whole sheet budget follows the bounded window including IME resized windows`() {
        for (windowHeight in listOf(1000.dp, 600.dp, 480.dp)) {
            for (handle in listOf(48.dp, 72.dp)) {
                for (fraction in listOf(0.55f, 0.7f, 1f)) {
                    val available = windowHeight - handle - MiruSpace.M
                    val body = sheetContentMaxHeight(available, handle, fraction)
                    val whole = body + handle + MiruSpace.M
                    assertEquals(windowHeight.value * fraction.coerceAtMost(0.7f), whole.value, 0.01f)
                    assertTrue(body >= 0.dp)
                }
            }
        }
    }

    @Test
    fun `sheet cap is a maximum and keeps native handle and scroll contracts`() {
        val sheet = source("AppBottomSheet")
        assertTrue(sheet.contains("heightIn(max = contentMaxHeight)"))
        assertFalse(sheet.contains("height(contentMaxHeight)"))
        assertTrue(sheet.contains("rememberModalBottomSheetState(skipPartiallyExpanded = true)"))
        assertTrue(sheet.contains("weight(1f, fill = false)"))
        assertTrue(sheet.contains("verticalScroll(scroll)"))
        assertTrue(sheet.contains("if (contentScrollable)"))
        assertTrue(sheet.contains("enabled = doneEnabled"))
        assertTrue(sheet.contains("busy = doneBusy"))
    }

    @Test
    fun `busy presentation never derives enabled and exposes native progress semantics`() {
        val buttons = source("MiruButtons")
        assertEquals(2, Regex("clickable\\(enabled = enabled, role = Role.Button").findAll(buttons).count())
        assertFalse(buttons.contains("enabled && !busy"))
        assertTrue(buttons.contains("ProgressBarRangeInfo.Indeterminate"))
        assertTrue(buttons.contains("LocalMinimumInteractiveComponentSize provides MiruSize.Touch"))
        assertTrue(buttons.contains("Color.Transparent"))
        assertTrue(buttons.contains("selected: Boolean? = null"))
        assertTrue(buttons.contains("selected?.let { this.selected = it }"))
        assertTrue(buttons.contains("compact: Boolean = false"))
        assertTrue(buttons.contains("compactTouchTarget(MiruSize.ControlCompact)"))
        assertTrue(buttons.contains("MiruSize.ControlCompact"))

        val roundButton = source("MiruRoundIconButton")
        assertFalse(roundButton.contains("enabled && !busy"))
        assertTrue(roundButton.contains("enabled = enabled"))
        assertTrue(roundButton.contains("busy = busy"))
        assertTrue(roundButton.contains("busyDescription = busyDescription"))
        assertTrue(roundButton.contains("selected: Boolean? = null"))
        assertTrue(roundButton.contains("selected = selected"))
    }

    @Test
    fun `picker trailing targets remain outside the disabled selectable main`() {
        val picker = source("MiruPickerRows").substringAfter("fun MiruPickerRow(")
        assertTrue(picker.contains("selectable(selected = selected, enabled = enabled, role = role, onClick = onClick)"))
        assertFalse(picker.contains(".alpha("))
        assertFalse(picker.contains("clickable(enabled = enabled"))
        assertTrue(picker.contains("trailing?.invoke()"))
        assertTrue(source("SettingsRows").contains("MiruPickerRow("))
        assertTrue(source("AppBottomSheet").contains("MiruPickerHeader("))
    }

    @Test
    fun `selected picker paints a mirrored start edge inside clip without layout or interaction changes`() {
        val picker = source("MiruPickerRows").substringAfter("fun MiruPickerRow(")
        val root = picker.substringAfter("modifier = modifier").substringBefore("verticalAlignment =")
        assertTrue("Selected marker must be wired on the common row", root.contains(".drawBehind {"))
        assertTrue(root.indexOf(".clip(") < root.indexOf(".drawBehind {"))
        val paint = root.substringAfter(".drawBehind {")
        assertTrue(paint.contains("if (selected)"))
        assertTrue(paint.contains("val edgeWidth = MiruSpace.Xxs.toPx()"))
        assertTrue(paint.contains("layoutDirection == LayoutDirection.Rtl"))
        assertTrue(paint.contains("size.width - edgeWidth else 0f"))
        assertTrue(paint.contains("color = extra.accent"))
        assertTrue(paint.contains("Size(edgeWidth, size.height)"))
        assertFalse(paint.contains(".padding("))
        assertFalse(paint.contains(".offset("))
        assertFalse(paint.contains(".clickable("))
        assertFalse(paint.contains(".semantics"))
    }

    @Test
    fun `search decoration accepts an inner field and leaves keyboard and query policy to callers`() {
        val search = source("MiruSearchField")
        assertTrue(search.contains("innerTextField: @Composable () -> Unit"))
        assertTrue(search.contains("keyboardOptions: KeyboardOptions = KeyboardOptions.Default"))
        assertTrue(search.contains("keyboardActions: KeyboardActions = KeyboardActions.Default"))
        assertFalse(search.contains("ImeAction.Search"))
        assertFalse(search.contains("delay("))
        assertFalse(search.contains("mutableStateOf"))
        assertTrue(search.contains("clearContentDescription: String"))
    }

    @Test
    fun `simple choices select immediately and keep the sheet open`() {
        val choice = source("SettingsRows").substringAfter("fun <T> ChoiceSheet(")
        assertTrue(choice.indexOf("onSelect(option.key)") >= 0)
        assertTrue(!choice.contains("onClose()"))
    }

    @Test
    fun `field frame keeps the 40dp row and token borders for focus and error`() {
        val frame = source("MiruFieldFrame")
        assertTrue(frame.contains("minHeight: Dp = MiruSize.Control"))
        assertTrue(frame.contains("MiruSize.StrokeFocus"))
        assertTrue(frame.contains("MiruSize.Stroke"))
        assertTrue(frame.contains("miruCardSurface()"))
        assertFalse(frame.contains("Color(0x"))
    }

    @Test
    fun `text field owns label semantics, error state and 40dp inner targets`() {
        val field = source("MiruTextField")
        assertTrue(field.contains("contentDescription = it"))
        assertTrue(field.contains("error(supportingText)"))
        assertTrue(field.contains("PasswordVisualTransformation"))
        assertTrue(field.contains("size(MiruSize.Control)"))
        assertTrue(field.contains("field_show_secret"))
        assertTrue(field.contains("field_hide_secret"))
        assertFalse(field.contains("Color(0x"))
    }

    @Test
    fun `search bar owns the IME policy while the stateless field keeps none`() {
        val bar = source("MiruSearchBar")
        assertTrue(bar.contains("ImeAction.Search"))
        assertTrue(bar.contains("clearFocus()"))
        assertTrue(bar.contains("onSearch"))
        val search = source("MiruSearchField")
        assertFalse(search.contains("ImeAction.Search"))
    }

    @Test
    fun `settings text field delegates to the shared text field`() {
        val rows = source("SettingsRows")
            .substringAfter("fun SettingsTextField(")
            .substringBefore("// Radio row")
        assertTrue(rows.contains("MiruTextField("))
        assertFalse(rows.contains("OutlinedTextField("))
    }

    @Test
    fun `compact touch modifier reserves a slot without stretching the visual surface`() {
        val modifier = source("MiruShapes").substringAfter("fun Modifier.compactTouchTarget(")
        // defaultMinSize/sizeIn would push the minimum into the child and
        // inflate a 40dp swatch to 48dp visually.
        assertFalse(modifier.contains("defaultMinSize("))
        assertTrue(modifier.contains("layout {"))
        assertTrue(modifier.contains("compactTouchTarget(surface)"))
        assertTrue(modifier.contains("placeable.place("))
        val swatch = source("SettingsRows").substringAfter("fun MiruSwatchDot(")
        assertTrue(
            swatch.indexOf(".compactTouchTarget(") in 0 until swatch.indexOf(".size(MiruSize.Control)"),
        )
    }
}
