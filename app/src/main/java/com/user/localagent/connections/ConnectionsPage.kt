package com.user.localagent.connections

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import com.user.localagent.integrations.MessengerPanel
import com.user.localagent.integrations.ScreenBridgeController
import com.user.localagent.integrations.ScreenControl
import com.user.localagent.integrations.ScreenBridgePanel
import com.user.localagent.runtime.R
import com.user.localagent.ui.*
import kotlinx.coroutines.*

private const val SCREEN_ACCESS = "phone-screen"
private const val COMPUTER = "computer"
private const val MESSENGER = "messenger"
private const val TOOLS = "tools"

internal val serviceGroups = listOf(
    "Google" to listOf(GMAIL,CALENDAR,DRIVE,DOCS,SHEETS,SLIDES,TASKS,CONTACTS,FORMS,YOUTUBE,PHOTOS),
    "Microsoft" to listOf(OUTLOOK_MAIL,OUTLOOK_CALENDAR),
    "네이버" to listOf(NAVER_MAIL),
    "메신저·업무" to listOf(SLACK,TELEGRAM),
    "메모·할 일" to listOf(NOTION,TODOIST),
    "개발" to listOf(GITHUB),
    "저장한 글" to listOf(X_BOOKMARKS),
)

internal fun connectionStartPage(id:String?):String? =
    id?.takeIf { it in setOf(NOL_CONNECTION_ID,SCREEN_ACCESS,COMPUTER,MESSENGER,TOOLS)||ConnectedService.entries.any { service->service.id==it } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectionsPage(window:Window, initialService:String?, sheet:Boolean, busy:Boolean,
    onClose:()->Unit,onConnectNol:suspend ()->Boolean,onMap:()->Unit,onAsk:(String)->Unit,
    onStatus:(String)->Unit,modifier:Modifier=Modifier) {
    val context=LocalContext.current
    var selected by rememberSaveable(initialService) {mutableStateOf(connectionStartPage(initialService))}
    var revision by remember {mutableIntStateOf(0)}
    val states=rememberConnectionStates(context,revision)
    val hub=remember(context){ConnectionHub.get(context)}
    val scope=rememberCoroutineScope()
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val screen=remember(context){ScreenBridgeController(context.applicationContext)}
    val screenControl=remember(context){ScreenControl(context.applicationContext)}
    fun screenCaption()=screen.state().let {screenAccessCaption(it.systemEnabled,screenControl.enabled(),it.connected)}
    fun allowed(permission:String)=ContextCompat.checkSelfPermission(context,permission)==PackageManager.PERMISSION_GRANTED
    var calendar by remember{mutableStateOf(allowed(Manifest.permission.READ_CALENDAR))}
    var contacts by remember{mutableStateOf(allowed(Manifest.permission.READ_CONTACTS))}
    var screenAccess by remember{mutableStateOf(screenCaption())}
    val pcSettings=remember(context){com.user.localagent.compute.PcComputeSettings.get(context)}
    val pcState by pcSettings.state.collectAsState()
    val pairedReachable by com.user.localagent.compute.PcTransport.pairedReachable.collectAsState()
    val pcBadge=when {
        pcState.paired&&pairedReachable->ConnectionBadge.CONNECTED
        pcState.paired->ConnectionBadge.CHECK
        else->ConnectionBadge.DISCONNECTED
    }
    val requestCalendar=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){calendar=it}
    val requestContacts=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){contacts=it}
    LaunchedEffect(lifecycle,selected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            calendar=allowed(Manifest.permission.READ_CALENDAR)
            contacts=allowed(Manifest.permission.READ_CONTACTS)
            if(selected!=null)awaitCancellation()
            while(isActive) {
                screenAccess=screenCaption()
                delay(2_000)
            }
        }
    }
    fun back(){if(sheet||selected==null||selected==connectionStartPage(initialService))onClose() else selected=null}
    val content:@Composable ()->Unit={
        Column(modifier.fillMaxWidth().imePadding().padding(horizontal=18.dp)) {
            TextButton(onClick=::back,modifier=Modifier.testTag("connections-back")) {
                ZipIcon(R.drawable.zi_back,null,size=19.dp)
                Spacer(Modifier.width(6.dp))
                Text(if(!sheet&&selected!=null)CONNECTIONS_TITLE else "뒤로")
            }
            key(selected) {
                Column(Modifier.fillMaxWidth().weight(1f,fill=!sheet).verticalScroll(rememberScrollState()).padding(bottom=24.dp),
                    verticalArrangement=Arrangement.spacedBy(13.dp)){
                    when(val target=selected){
                        null->{
                            ZipScreenTitle(CONNECTIONS_TITLE,Modifier.testTag("connections-home"))
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                val ready=states.values.count { it.badge.linked }
                                val check=states.values.count { it.badge==ConnectionBadge.CHECK||it.badge==ConnectionBadge.RECONNECT }
                                ZipHapStatusTag("연결됨 $ready",ZipHapColors.Mint,ZipHapColors.MintSoft)
                                ZipHapStatusTag("확인 필요 $check")
                            }
                            ZipSectionTitle("내 휴대폰")
                            ZipSection {
                                ConnectionRow("캘린더",R.drawable.zi_clay_calendar,null,caption=if(calendar)"허용됨" else "허용 필요",
                                    action=if(calendar)"설정" else "허용"){if(calendar)openAppPermissions(context) else requestCalendar.launch(Manifest.permission.READ_CALENDAR)}
                                ConnectionRow("연락처",R.drawable.zi_clay_contacts,null,caption=if(contacts)"허용됨" else "허용 필요",
                                    action=if(contacts)"설정" else "허용"){if(contacts)openAppPermissions(context) else requestContacts.launch(Manifest.permission.READ_CONTACTS)}
                                ConnectionRow("위치·지도",R.drawable.zi_clay_explore,ConnectionBadge.CHECK,action="지도 열기",onOpen=onMap)
                                ConnectionRow("다른 앱 화면 접근",R.drawable.zi_clay_phone,null,caption=screenAccess,
                                    action="설정"){selected=SCREEN_ACCESS}
                            }
                            ZipSectionTitle("계정 연결")
                            serviceGroups.forEach { (name,services)->
                                ZipSection {
                                    Text(name,Modifier.padding(horizontal=14.dp,vertical=10.dp),style=MaterialTheme.typography.titleMedium)
                                    services.forEach { service->
                                        ConnectionRow(service.label,serviceClayIcon(service),states[service]?.badge?:ConnectionBadge.CHECK,
                                            tag="connection-"+service.id){selected=service.id}
                                    }
                                    if(name=="Google")GoogleAccountOptions(hub){revision++}
                                }
                            }
                            ZipSection {
                                Text("여행·쇼핑",Modifier.padding(horizontal=14.dp,vertical=10.dp),style=MaterialTheme.typography.titleMedium)
                                ConnectionRow("야놀자(NOL)",R.drawable.zi_clay_travel,ConnectionBadge.CHECK,tag="connection-nol"){selected=NOL_CONNECTION_ID}
                                listOf("티맵","쿠팡","쿠팡이츠").forEach { label->
                                    ConnectionRow(label,R.drawable.zi_clay_travel,null,caption="휴대폰 앱") {selected=TOOLS}
                                }
                            }
                            ZipSection {ConnectionRow("내 컴퓨터",R.drawable.zi_clay_computer,pcBadge,tag="connection-computer"){selected=COMPUTER}}
                            ZipSection {ConnectionRow("메신저 알림 받기",R.drawable.zi_clay_chat,null,tag="connection-messenger"){selected=MESSENGER}}
                            ZipTextButton("사진·파일 도구",{selected=TOOLS})
                        }
                        NOL_CONNECTION_ID->{
                            ConnectionTitle("야놀자(NOL)",R.drawable.zi_clay_travel,ConnectionBadge.CHECK)
                            ZipHapCard {
                                Text("집순이가 할 수 있는 일",style=MaterialTheme.typography.titleMedium)
                                Text("숙소와 여행 상품을 찾고, 로그인하면 내 예약과 회원 혜택을 확인해요.")
                                Text("예약 전에는 날짜, 요금, 취소 조건을 보여 줘요.")
                            }
                            var opening by remember {mutableStateOf(false)}
                            var failed by remember {mutableStateOf(false)}
                            if(failed)ZipHapStatusTag("열려 있는 로그인 확인 필요")
                            ZipInkPillButton("공식 화면에서 연결",{
                                scope.launch {
                                    opening=true
                                    try {failed=!onConnectNol()}
                                    finally{opening=false}
                                }
                            },Modifier.fillMaxWidth(),enabled=!opening)
                        }
                        SCREEN_ACCESS->ScreenBridgePanel(context,{context.startActivity(it)},onStatus)
                        COMPUTER->{
                            ConnectionTitle("내 컴퓨터",R.drawable.zi_clay_computer,pcBadge)
                            PcComputePanel(busy,showDiagnostics=false,onStatus=onStatus)
                            ConnectionFileTools(hub)
                        }
                        MESSENGER->{
                            ConnectionTitle("메신저 알림 받기",R.drawable.zi_clay_chat)
                            MessengerPanel(context,onAsk=onAsk,report=onStatus)
                        }
                        TOOLS->ConnectionUtilities(hub)
                        else->{
                            val service=ConnectedService.from(target)
                            ConnectionServiceDetail(context,window,service,states[service]?:ServiceConnectionState(ConnectionBadge.CHECK)){revision++}
                            if(service==PHOTOS)ConnectionPhotoPicker(hub)
                        }
                    }
                }
            }
        }
    }
    if(sheet)ModalBottomSheet(onDismissRequest=onClose,containerColor=ZipHapColors.Surface){ content() }
    else {
        BackHandler(onBack=::back)
        Surface(color=ZipHapColors.Surface,modifier=Modifier.fillMaxSize()){content()}
    }
}

private fun openAppPermissions(context:android.content.Context) {
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",context.packageName,null)))
}

@Composable
internal fun ConnectionTitle(label:String,icon:Int,badge:ConnectionBadge?=null) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        ZipIllustration(icon,null,Modifier.size(48.dp))
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
            ZipScreenTitle(label,Modifier.testTag("connection-detail"))
            badge?.let {ConnectionStatusChip(it)}
        }
    }
}

@Composable
internal fun ConnectionRow(label:String,icon:Int,badge:ConnectionBadge?,tag:String?=null,
    caption:String?=null,action:String?=null,onOpen:()->Unit){
    Row(Modifier.fillMaxWidth().then(if(tag==null)Modifier else Modifier.testTag(tag))
        .clickable(role=Role.Button,onClickLabel=action,onClick=onOpen).heightIn(min=58.dp).padding(horizontal=14.dp,vertical=8.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
        ZipIllustration(icon,null,Modifier.size(32.dp))
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
        badge?.let {ConnectionStatusChip(it)}
        caption?.let {ZipHapStatusTag(it)}
        action?.let {Text(it,style=MaterialTheme.typography.labelMedium,color=ZipHapColors.TextSecondary)}
        if(action==null)ZipIcon(R.drawable.zi_chevron_right,null,size=15.dp,tint=ZipHapColors.TextSecondary)
    }
}

@Composable
private fun GoogleAccountOptions(hub:ConnectionHub,onChanged:()->Unit){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val batch=remember(hub){GoogleBatchAuthorization(hub)}
    var waiting by rememberSaveable {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var result by rememberSaveable {mutableStateOf("")}
    lateinit var launchConsent:(com.google.android.gms.auth.api.identity.AuthorizationResult)->Unit
    suspend fun advanceConsent(){
        val response=batch.authorize()
        if(response==null){result="연결 저장됨";onChanged()}
        else {launchConsent(response);result="Google에서 권한 확인"}
    }
    val launcher=rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()){reply->
        if(!waiting)return@rememberLauncherForActivityResult
        waiting=false
        busy=true
        scope.launch{
            try {
                val data=reply.data
                if(reply.resultCode!=Activity.RESULT_OK||data==null){
                    withContext(Dispatchers.IO){hub.store.write("google.batch.status","user_canceled")}
                    result="연결 취소"
                } else {
                    withContext(Dispatchers.IO){batch.accept(hub.google.fromIntent(data))}
                    onChanged()
                    advanceConsent()
                }
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){result="연결 확인 필요"}
            finally{busy=false}
        }
    }
    launchConsent={response->
        waiting=true
        try {launcher.launch(IntentSenderRequest.Builder(requireNotNull(response.pendingIntent)).build())}
        catch(error:Exception){waiting=false;throw error}
    }
    fun startBatch(){
        if(busy||waiting)return
        busy=true
        scope.launch{
            try{
                withContext(Dispatchers.IO){batch.begin()}
                advanceConsent()
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){waiting=false;result="연결 확인 필요"}
            finally{busy=false}
        }
    }
    Column(Modifier.padding(horizontal=14.dp)){
        if(result.isNotBlank())ZipHapStatusTag(result)
        ZipTextButton("Google 서비스별 권한 확인",::startBatch,enabled=!busy&&!waiting)
        ZipTextButton("Google 계정에서 권한 관리",{
            context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://myaccount.google.com/connections")))
        })
    }
}

