package com.flowcut.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies the unified FlowCut UI design system tokens anchored to the
 * Export Screen's "Cancel Export" reference dialog.
 */
class FlowCutDesignSystemTest {

    @Test
    fun cornerTokensMatchReferenceSixDpSystem() {
        assertEquals(6.dp, FlowCutCorners.Dialog)
        assertEquals(6.dp, FlowCutCorners.SheetTop)
        assertEquals(6.dp, FlowCutCorners.Control)
        assertEquals(0.5.dp, FlowCutCorners.TimelineLayer)
        assertEquals(FlowCutCorners.SheetTop, EditorBottomSheetTokens.CornerRadius)
        assertEquals(FlowCutShapes.BottomSheet, EditorBottomSheetTokens.Shape)
    }

    @Test
    fun dialogTokensMatchCancelExportReferenceSpec() {
        assertEquals(6.dp, FlowCutDialogTokens.CornerRadius)
        assertEquals(FlowCutShapes.Dialog, FlowCutDialogTokens.Shape)
        assertEquals(Color(0xFF141720), FlowCutDialogTokens.ContainerColor)
        assertEquals(Color(0xFFF3F6FA), FlowCutDialogTokens.TitleColor)
        assertEquals(Color(0xFFB4BDCB), FlowCutDialogTokens.BodyColor)
        assertEquals(Color(0xFF9EA8B8), FlowCutDialogTokens.DismissTextColor)
        assertEquals(Color(0xFFEF5350), FlowCutDialogTokens.DestructiveTextColor)
        assertEquals(17.sp, FlowCutDialogTokens.TitleFontSize)
        assertEquals(13.5.sp, FlowCutDialogTokens.BodyFontSize)
    }
}
