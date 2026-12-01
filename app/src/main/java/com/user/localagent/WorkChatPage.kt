package com.user.localagent

import androidx.compose.runtime.*
import com.user.localagent.data.LocalRepository
import com.user.localagent.ui.UiRunActivity

internal data class WorkChatPage(
    val messages:List<ChatLine>,
    val activities:Map<String,UiRunActivity>,
    val hasEarlier:Boolean,
    val hasNewer:Boolean,
    val earlier:()->Unit,
    val newer:()->Unit,
    val latest:()->Unit,
    val earlierSteps:(String)->Unit,
    val boundary:String?=null,
)

/** An old page has a fixed upper message ID. New replies cannot shift its boundaries. */
@Composable
internal fun rememberWorkChatPage(
    repository:LocalRepository, threadId:String, branchId:String, ready:Boolean,
    recent:List<ChatLine>, recentHasEarlier:Boolean, liveController:ChatWorkActivityController,
):WorkChatPage = key(threadId,branchId,ready) {
    val size=60
    var boundaries by remember { mutableStateOf(emptyList<String>()) }
    val boundary=boundaries.lastOrNull()
    val latestActivities by liveController.activities.collectAsState()
    val latest=if(ready)recent.takeLast(size) else emptyList()
    val archive=key(boundary) {
        if(boundary==null || !ready) null else {
            val records by remember(repository,threadId,branchId,boundary) {
                repository.chat.pagedMessages(threadId,branchId,size+1,beforeMessageId=boundary)
            }.collectAsState(initial=null)
            val page=records?.takeLast(size).orEmpty()
            val scope=rememberCoroutineScope()
            val controller=remember { ChatWorkActivityController(repository,scope).apply { select(threadId,branchId) } }
            LaunchedEffect(page) {controller.acceptMessages(threadId,branchId,page)}
            val activities by controller.activities.collectAsState()
            val messages=remember(page) {page.filter {it.role!="assistant"||it.text.isNotEmpty()||it.runId!=null}
                .map { ChatLine(it.id,it.role,it.text,createdAt=it.createdAt) }}
            val older=records!=null && records!!.size>size
            WorkChatPage(messages,activities,older,true,
                {if(older && boundaries.lastOrNull()==boundary)boundaries=boundaries+page.first().id},
                {if(boundaries.lastOrNull()==boundary)boundaries=boundaries.dropLast(1)},
                {boundaries=emptyList()},controller::loadOlder,boundary)
        }
    }
    archive ?: WorkChatPage(latest,latestActivities,ready&&(recentHasEarlier||recent.size>size),false,
        {if(boundaries.isEmpty())latest.firstOrNull()?.let {boundaries=listOf(it.id)}},{},{},liveController::loadOlder)
}
