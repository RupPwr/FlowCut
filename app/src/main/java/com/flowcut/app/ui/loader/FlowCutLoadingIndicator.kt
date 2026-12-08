package com.flowcut.app.ui.loader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compact, clean, non-intrusive progress indicator driven strictly by real background
 * processing / buffering / initialization state (never blocks UI or touch controls).
 */
@Composable
fun FlowCutLoadingIndicator(
    modifier: Modifier = Modifier,
    message: String? = "Processing...",
    isVisible: Boolean = true
) {
    if (!isVisible) return

    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = modifier
            .background(Color(0xBF0E0F13), shape)
            .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(15.dp),
            color = Color.White,
            strokeWidth = 2.dp
        )
        if (!message.isNullOrBlank()) {
            Text(
                text = message,
                color = Color.White.copy(alpha = 0.94f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}
