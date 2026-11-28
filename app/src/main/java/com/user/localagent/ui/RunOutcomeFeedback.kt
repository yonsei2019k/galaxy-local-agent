package com.user.localagent.ui

import android.view.HapticFeedbackConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal fun workOutcomeHaptic(previous: Map<String, String>, activities: Collection<UiRunActivity>): Int? {
    val newEnds = activities.filter { previous[it.runId] == "running" || previous[it.runId] == "waiting_approval" }
    return when {
        newEnds.any { it.status == "failed" } -> HapticFeedbackConstants.REJECT
        newEnds.any { activity ->
            activity.status == "completed" &&
                activity.progress?.let { progress ->
                    val done = (progress["done"] as? JsonPrimitive)?.intOrNull
                    val total = (progress["total"] as? JsonPrimitive)?.intOrNull
                    done != null && done == total
                } != false &&
                (activity.resultCards != null || activity.events.any { it.evidence == UiWorkEvidence.VERIFIED })
        } -> HapticFeedbackConstants.CONFIRM
        else -> null
    }
}

/** Only transitions seen in the open conversation vibrate. Historical work stays quiet. */
@Composable
internal fun RunOutcomeFeedback(threadId: String, activities: Collection<UiRunActivity>) {
    val view = LocalView.current
    val previous = remember { mutableMapOf<String, String>() }
    LaunchedEffect(activities, threadId) {
        val scoped = activities.filter { it.threadId == threadId }
        if (view.hasWindowFocus()) {
            workOutcomeHaptic(previous, scoped)?.let { view.performHapticFeedback(it) }
        }
        previous.clear()
        scoped.associateTo(previous) { it.runId to it.status }
    }
}
