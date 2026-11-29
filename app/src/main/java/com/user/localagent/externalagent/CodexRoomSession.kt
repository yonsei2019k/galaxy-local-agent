package com.user.localagent.externalagent

import com.user.localagent.QueuedChatRequest
import com.user.localagent.data.ChatAccessScope
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

/** An opaque thread selector. The live capture and current phone grant still authorize every tool. */
internal fun codexRoomSessionKey(
    request:QueuedChatRequest,
    scope:ChatAccessScope,
    projectRevision:Long,
    allowCloudPersonalData:Boolean,
):String {
    check(request.threadId==scope.threadId&&request.projectId==scope.projectId)
    return ExternalAgentContract.sha(buildJsonArray {
        add("ziphap-codex-room-v1")
        add(request.threadId)
        add(request.branchId)
        add(request.projectId.orEmpty())
        add(scope.scopeKey)
        add(scope.threadRevision)
        add(projectRevision)
        add(scope.useOwnerMemory)
        add(scope.memoryEnabled)
        add(request.workspaceBinding.orEmpty())
        add(request.pcDataBinding.orEmpty())
        add(request.kakaoReadBinding.orEmpty())
        add(request.screenVisualBinding.orEmpty())
        add(checkNotNull(request.capturedPcRevision))
        add(checkNotNull(request.externalAgentRevision))
        add(allowCloudPersonalData)
    }.toString())
}
