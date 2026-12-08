package com.flowcut.app.core.timeline

import androidx.compose.runtime.Stable

@Stable
class SnapshotHolder(initial: TimelineSnapshot = TimelineSnapshot.EMPTY) {
    @Volatile
    var current: TimelineSnapshot = initial
}

