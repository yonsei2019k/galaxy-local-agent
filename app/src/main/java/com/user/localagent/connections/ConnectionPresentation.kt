package com.user.localagent.connections

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import com.user.localagent.runtime.R
import com.user.localagent.ui.ZipHapColors
import com.user.localagent.ui.ZipHapStatusTag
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

@Composable
internal fun ConnectionStatusChip(badge:ConnectionBadge) {
    if(badge.linked)ZipHapStatusTag(badge.label,ZipHapColors.Mint,ZipHapColors.MintSoft)
    else ZipHapStatusTag(badge.label)
}

internal fun serviceClayIcon(service:ConnectedService):Int=when(service){
    GMAIL,NAVER_MAIL,OUTLOOK_MAIL -> R.drawable.zi_clay_mail
    CALENDAR,OUTLOOK_CALENDAR -> R.drawable.zi_clay_calendar
    DOCS,SHEETS,SLIDES,FORMS,DRIVE -> R.drawable.zi_clay_document
    SLACK,TELEGRAM -> R.drawable.zi_clay_chat
    NOTION,TODOIST,TASKS -> R.drawable.zi_clay_archive
    GITHUB -> R.drawable.zi_clay_code
    PHOTOS,YOUTUBE -> R.drawable.zi_clay_image
    CONTACTS -> R.drawable.zi_clay_contacts
    X_BOOKMARKS -> R.drawable.zi_clay_explore
}

