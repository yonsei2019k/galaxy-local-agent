package com.user.localagent.connections

import android.content.Context
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import com.user.localagent.runtime.R
import com.user.localagent.ui.ZipHapTokens
import com.user.localagent.ui.ZipStatus
import com.user.localagent.ui.ZipStatusChip
import com.user.localagent.ui.ZipStatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val CONNECTIONS_TITLE = "앱과 서비스 연결"
internal const val NOL_CONNECTION_ID = "nol"

internal enum class ConnectionBadge(val label:String,val linked:Boolean=false) {
    CONNECTED("연결됨",linked=true),
    SAVED("연결됨",linked=true),
    DISCONNECTED("연결 안 됨"),
    RECONNECT("다시 연결 필요"),
    CHECK("확인 필요"),
    PERMISSION("권한 필요"),
}

internal fun connectionBadge(saved:Boolean?, verified:Boolean, configured:Boolean,reconnectRequired:Boolean=false):ConnectionBadge = when {
    !configured || saved==null -> ConnectionBadge.CHECK
    !saved -> ConnectionBadge.DISCONNECTED
    reconnectRequired -> ConnectionBadge.RECONNECT
    verified -> ConnectionBadge.CONNECTED
    else -> ConnectionBadge.SAVED
}

internal fun usesConnectionSecret(service:ConnectedService):Boolean =
    !service.google && !service.outlook && service!=X_BOOKMARKS

internal fun ConnectionHub.serviceConfigured(service:ConnectedService):Boolean =
    (!service.outlook || outlook.configured) && (service!=X_BOOKMARKS || privateReads.xConfigured)

internal data class ServiceConnectionState(
    val badge:ConnectionBadge,
    val connected:Boolean=false,
    val writeAllowed:Boolean=false,
    val configured:Boolean=false,
    val loaded:Boolean=false,
    val generation:Long?=null,
)

internal fun connectionSecretVisible(service:ConnectedService,state:ServiceConnectionState,reconnect:Boolean):Boolean =
    state.loaded && usesConnectionSecret(service) && (!state.connected || reconnect)

internal fun screenAccessCaption(systemEnabled:Boolean,agentEnabled:Boolean,connected:Boolean):String = when {
    !systemEnabled -> "Android에서 허용 필요"
    !agentEnabled -> "집순이에서 켜기 필요"
    !connected -> "서비스 다시 연결 필요"
    else -> "허용됨"
}

@Composable
internal fun ProtectConnectionWindow(window:Window) {
    val view=LocalView.current
    val target=generateSequence(view.parent) {it.parent}.filterIsInstance<DialogWindowProvider>().firstOrNull()?.window?:window
    DisposableEffect(target) {
        val flag=WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure=(target.attributes.flags and flag)!=0
        if(!alreadySecure)target.addFlags(flag)
        onDispose {if(!alreadySecure)target.clearFlags(flag)}
    }
}

@Composable
internal fun rememberConnectionStates(context:Context,revision:Int=0):Map<ConnectedService,ServiceConnectionState> {
    val hub=remember(context){ConnectionHub.get(context)}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    return produceState(emptyMap(),hub,lifecycle,revision) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            hub.store.connectionChanges().collect {
                value=withContext(Dispatchers.IO) {
                    ConnectedService.entries.associateWith {service->
                        val configured=hub.serviceConfigured(service)
                        val stored=runCatching {hub.store.connection(service)}
                        val connection=stored.getOrNull()
                        ServiceConnectionState(connectionBadge(stored.map {it!=null}.getOrNull(),
                            (connection?.verifiedAt?:0)>0,configured,connection?.reconnectRequired==true),
                            connection!=null,connection?.writeAllowed==true,configured,stored.isSuccess,connection?.generation)
                    }
                }
            }
        }
    }.value
}

/** Tone of a connection status: linked is green, "확인 필요" soft amber, the rest neutral grey. */
internal fun connectionStatusTone(badge:ConnectionBadge):ZipStatusTone = when(badge) {
    ConnectionBadge.CONNECTED,ConnectionBadge.SAVED -> ZipStatusTone.Ok
    ConnectionBadge.CHECK,ConnectionBadge.RECONNECT -> ZipStatusTone.Attention
    ConnectionBadge.DISCONNECTED,ConnectionBadge.PERMISSION -> ZipStatusTone.Neutral
}

internal fun ConnectionBadge.status():ZipStatus = ZipStatus(label,connectionStatusTone(this))

/** Android permission rows (캘린더, 연락처, 다른 앱 화면 접근). */
internal fun permissionStatus(allowed:Boolean):ZipStatus =
    if(allowed)ZipStatus("허용됨",ZipStatusTone.Ok) else ZipStatus("허용 필요",ZipStatusTone.Neutral)

/** Account groups shown as one card that opens in place. */
internal val collapsedServiceGroups = setOf("Google","Microsoft")

/**
 * One chip for a group card, read from the same per-service states as the rows: "N개 연결됨" when any service is
 * linked, otherwise "확인 필요" when one still needs a look, otherwise "연결 안 됨". Missing states read as 확인 필요,
 * like the rows.
 */
internal fun serviceGroupStatus(services:List<ConnectedService>,states:Map<ConnectedService,ServiceConnectionState>):ZipStatus {
    val badges=services.map { states[it]?.badge?:ConnectionBadge.CHECK }
    val linked=badges.count { it.linked }
    return when {
        ConnectionBadge.RECONNECT in badges -> ConnectionBadge.RECONNECT.status()
        linked>0 -> ZipStatus("${linked}개 연결됨",ZipStatusTone.Ok)
        badges.any { it==ConnectionBadge.CHECK } -> ConnectionBadge.CHECK.status()
        else -> ConnectionBadge.DISCONNECTED.status()
    }
}

/** Top summary of the connections home: only the linked count, so no large "확인 필요" number. */
internal fun connectionHomeSummary(states:Map<ConnectedService,ServiceConnectionState>):ZipStatus {
    val linked=states.values.count { it.badge.linked }
    return ZipStatus("연결됨 $linked",if(linked>0)ZipStatusTone.Ok else ZipStatusTone.Neutral)
}

@Composable
internal fun ConnectionStatusChip(badge:ConnectionBadge) {
    ZipStatusChip(badge.status())
}

internal fun serviceClayIcon(service:ConnectedService):Int=when(service){
    GMAIL,NAVER_MAIL,OUTLOOK_MAIL -> R.drawable.zi_clay_mail
    CALENDAR,OUTLOOK_CALENDAR -> R.drawable.zi_clay_cloud_calendar
    DRIVE -> R.drawable.zi_clay_drive
    DOCS,NOTION -> R.drawable.zi_clay_doc
    SHEETS -> R.drawable.zi_clay_sheet
    SLIDES -> R.drawable.zi_clay_slides
    FORMS -> R.drawable.zi_clay_form
    TASKS,TODOIST -> R.drawable.zi_clay_tasks
    SLACK,TELEGRAM -> R.drawable.zi_clay_chat
    GITHUB -> R.drawable.zi_clay_code
    PHOTOS -> R.drawable.zi_clay_photo
    YOUTUBE -> R.drawable.zi_clay_video
    CONTACTS -> R.drawable.zi_clay_contacts
    X_BOOKMARKS -> R.drawable.zi_clay_explore
}

/** Plain information panel on the light grey group color (no border): used for "what the assistant can do" text. */
@Composable
internal fun ConnectionInfoCard(content:@Composable ColumnScope.()->Unit){
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ZipHapTokens.RadiusCard)).background(ZipHapTokens.Group)
        .padding(ZipHapTokens.Space4),verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2),content=content)
}
