package com.friday.node.ml

import kotlin.math.floor

/** Which score the dashboard shows: a fresh hub assessment, else the on-device one. */
object ScoreSource {
    const val HUB = "Hub"
    const val DEVICE = "On-device"
    const val HUB_FRESH_MS = 120_000L

    fun choose(device: Int, hub: Int?, hubTs: Long?, now: Long, previousShown: Int?, previousSource: String?): Pair<Int, String> {
        val (value, source) = if (hub != null && hubTs != null && now - hubTs < HUB_FRESH_MS) hub to HUB else device to DEVICE
        // One-window smoothing so a source switch does not jump the score.
        val shown = if (previousShown != null && previousSource != null && previousSource != source) {
            floor((previousShown + value) / 2.0 + 0.5).toInt()
        } else value
        return shown to source
    }
}
