package com.user.localagent.connections

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import com.user.localagent.runtime.R
import com.user.localagent.ui.ZipStatus
import com.user.localagent.ui.ZipStatusChip
import com.user.localagent.ui.ZipStatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

internal const val CONNECTIONS_TITLE = "앱과 서비스 연결"
internal const val NOL_CONNECTION_ID = "nol"

internal enum class ConnectionBadge(val label:String,val linked:Boolean=false) {
    CONNECTED("연결됨",linked=true),
    SAVED("연결됨",linked=true),
    DISCONNECTED("연결 안 됨"),
    CHECK("확인 필요"),
    PERMISSION("권한 필요"),
}

internal fun connectionBadge(saved:Boolean?, verified:Boolean, configured:Boolean):ConnectionBadge = when {
    !configured || saved==null -> ConnectionBadge.CHECK
    !saved -> ConnectionBadge.DISCONNECTED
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
)

internal fun connectionSecretVisible(service:ConnectedService,state:ServiceConnectionState,reconnect:Boolean):Boolean =
    state.loaded && usesConnectionSecret(service) && (!state.connected || reconnect)

@Composable
internal fun rememberConnectionStates(context:Context,revision:Int=0):Map<ConnectedService,ServiceConnectionState> {
    val hub=remember(context){ConnectionHub.get(context)}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    return produceState(emptyMap(),hub,lifecycle,revision) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value=withContext(Dispatchers.IO) {
                ConnectedService.entries.associateWith {service->
                    val configured=hub.serviceConfigured(service)
                    val stored=runCatching {hub.store.connection(service)}
                    val connection=stored.getOrNull()
                    ServiceConnectionState(connectionBadge(stored.map {it!=null}.getOrNull(),(connection?.verifiedAt?:0)>0,configured),
                        connection!=null,connection?.writeAllowed==true,configured,stored.isSuccess)
                }
            }
            awaitCancellation()
        }
    }.value
}

/** Tone of a connection status: linked is green, "확인 필요" soft amber, the rest neutral grey. */
internal fun connectionStatusTone(badge:ConnectionBadge):ZipStatusTone = when(badge) {
    ConnectionBadge.CONNECTED,ConnectionBadge.SAVED -> ZipStatusTone.Positive
    ConnectionBadge.CHECK -> ZipStatusTone.Attention
    ConnectionBadge.DISCONNECTED,ConnectionBadge.PERMISSION -> ZipStatusTone.Neutral
}

internal fun ConnectionBadge.status():ZipStatus = ZipStatus(label,connectionStatusTone(this))

/** Android permission rows (캘린더, 연락처, 다른 앱 화면 접근). */
internal fun permissionStatus(allowed:Boolean):ZipStatus =
    if(allowed)ZipStatus("허용됨",ZipStatusTone.Positive) else ZipStatus("허용 필요",ZipStatusTone.Neutral)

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
        linked>0 -> ZipStatus("${linked}개 연결됨",ZipStatusTone.Positive)
        badges.any { it==ConnectionBadge.CHECK } -> ConnectionBadge.CHECK.status()
        else -> ConnectionBadge.DISCONNECTED.status()
    }
}

/** Top summary of the connections home: only the linked count, so no large "확인 필요" number. */
internal fun connectionHomeSummary(states:Map<ConnectedService,ServiceConnectionState>):ZipStatus {
    val linked=states.values.count { it.badge.linked }
    return ZipStatus("연결됨 $linked",if(linked>0)ZipStatusTone.Positive else ZipStatusTone.Neutral)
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
