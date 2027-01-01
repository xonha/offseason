package app.offseason.stream

import app.offseason.model.StreamPick

data class StreamBuildResult(
    val picks: List<StreamPick>,
    val rawCount: Int,
    val strictCount: Int,
    val usedFallback: Boolean,
)
