package com.user.localagent.connections

import android.app.Activity
import android.content.Context
import android.view.Window
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectionCatalog
import kotlinx.coroutines.*
import com.user.localagent.ui.ZipOutlinedTextField
import com.user.localagent.ui.ZipHapTokens
import com.user.localagent.ui.ZipMetalLockTile
import com.user.localagent.ui.ZipPill
import com.user.localagent.ui.ZipPillKind
import com.user.localagent.ui.ZipStatusChip
import com.user.localagent.ui.ZipType

@Composable
internal fun ConnectionServiceDetail(context:Context,window:Window,service:ConnectedService,
    state:ServiceConnectionState,onChanged:()->Unit){
    val hub=remember(context){ConnectionHub.get(context)}
    val scope=rememberCoroutineScope()
    var pendingToken by rememberSaveable {mutableStateOf<String?>(null)}
    var busy by remember {mutableStateOf(false)}
    var status by rememberSaveable {mutableStateOf("")}
    var xStartGeneration by rememberSaveable {mutableStateOf<Long?>(null)}
    var token by remember {mutableStateOf("")}
    var telegramChat by remember {mutableStateOf("")}
    var naverAccount by remember {mutableStateOf("")}
    var replaceConnection by rememberSaveable {mutableStateOf(false)}
    var disconnect by remember {mutableStateOf(false)}
    val naverMail=service==ConnectedService.NAVER_MAIL
    fun publish(message:String){status=message}
    LaunchedEffect(state.generation,xStartGeneration) {
        val start=xStartGeneration
        val saved=state.generation
        if(start!=null&&saved!=null&&saved>start){
            xStartGeneration=null
            replaceConnection=false
            publish("X 계정을 연결했어요.")
        }
    }
    fun run(progress:String,action:suspend ()->String){
        if(busy)return
        busy=true
        publish(progress)
        scope.launch {
            try{
                val message=action()
                replaceConnection=false
                onChanged()
                publish(message)
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){publish("연결 정보를 다시 확인해 주세요.")}
            finally{busy=false}
        }
    }
    val google=rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()){result->
        val saved=pendingToken
        pendingToken=null
        val data=result.data
        val request=if(result.resultCode==Activity.RESULT_OK&&data!=null)saved?.let{GoogleConsentRequests.store.claim(it)}
            else {GoogleConsentRequests.store.cancel(saved);null}
        val confirmedService=ConnectedService.entries.firstOrNull{it.id==request?.serviceId&&it.google}
        if(result.resultCode!=Activity.RESULT_OK||data==null)publish("연결 취소")
        else if(request==null||confirmedService==null)publish("권한 확인 시간 지남")
        else run("Google 권한 확인 중"){
            val authorization=hub.google.fromIntent(data)
            withContext(Dispatchers.IO){hub.google.accept(confirmedService,request.write,authorization,request.epoch);hub.clearCache()}
            "계정 연결 완료"
        }
    }
    fun authorize(newWriteScope:Boolean?=null)=run("Google 권한 확인 중"){
        val (epoch,saved)=withContext(Dispatchers.IO){hub.store.googleSnapshot(service)}
        val write=newWriteScope?:checkNotNull(saved).writeAllowed
        val result=hub.google.authorize(service,write)
        if(result.hasResolution()){
            val request=GoogleConsentRequests.store.begin(service.id,write,epoch)
            pendingToken=request.token
            try{google.launch(IntentSenderRequest.Builder(requireNotNull(result.pendingIntent)).build())}
            catch(error:Exception){GoogleConsentRequests.store.cancel(request.token);pendingToken=null;throw error}
            "Google에서 권한 고르기"
        }else{
            withContext(Dispatchers.IO){hub.google.accept(service,write,result,epoch);hub.clearCache()}
            "계정 연결 완료"
        }
    }
    val available=!busy&&pendingToken==null&&state.loaded&&state.configured
    val secretVisible=connectionSecretVisible(service,state,replaceConnection)
    if(secretVisible)ProtectConnectionWindow(window)
    val tools=ConnectionCatalog.tools.values.filter { it.service==service }
    Column(verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space3)){
        ConnectionTitle(service.label,serviceClayIcon(service),state.badge)
        ConnectionInfoCard {
            Text("집순이가 할 수 있는 일",style=ZipType.Title,color=ZipHapTokens.TextStrong)
            if(tools.any {!it.writes})Text(readCapability(service),style=ZipType.Body,color=ZipHapTokens.TextStrong)
            if(tools.any {it.writes})Text(writeCapability(service),style=ZipType.Body,color=ZipHapTokens.TextStrong)
        }
        if(state.connected)ZipStatusChip(if(state.writeAllowed)"읽기와 쓰기" else "읽기만")
        if(state.badge==ConnectionBadge.SAVED)ZipStatusChip("자료 조회 확인 전")
        if(status.isNotBlank())ZipStatusChip(status)
        if(!state.configured&&state.loaded)Text("이 휴대폰에서 이 서비스의 로그인을 열 수 없어요.",style=ZipType.Body,color=ZipHapTokens.TextStrong)
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(state.connected&&!replaceConnection){
            if(state.badge==ConnectionBadge.RECONNECT){
                Text("다시 연결하면 같은 계정과 허용 범위로 작업할 수 있어요.",style=ZipType.Body,color=ZipHapTokens.TextStrong)
            }else{
                Text("저장된 계정을 다음 작업에도 사용해요.",style=ZipType.Body,color=ZipHapTokens.TextStrong)
            }
            if(service.google&&!state.writeAllowed&&tools.any{it.writes}){
                ZipPill("쓰기 허용 추가",{authorize(true)},kind=ZipPillKind.Secondary,enabled=available,fullWidth=true)
            }
            ZipPill("다시 연결",{if(service.google)authorize() else replaceConnection=true},kind=ZipPillKind.Secondary,enabled=available,fullWidth=true)
            if(service.google&&state.writeAllowed){
                ZipPill("읽기만 허용으로 변경",{authorize(false)},kind=ZipPillKind.Secondary,enabled=available,fullWidth=true)
            }
        }else if(service.google){
            ZipPill("연결 · 읽기만",{authorize(false)},enabled=available,fullWidth=true)
            if(ConnectionCatalog.tools.values.any{it.service==service&&it.writes})
                ZipPill("연결 · 읽기와 쓰기",{authorize(true)},kind=ZipPillKind.Secondary,enabled=available,fullWidth=true)
        }else if(service.outlook){
            key(service){OutlookConnectCard(hub,service,protectedWindow=window){
                run("연결 확인 중"){"Microsoft 연결 완료"}
            }}
        }else if(service==ConnectedService.X_BOOKMARKS){
            ZipPill("X 계정으로 연결",{run("X 로그인 화면 여는 중"){
                val generation=withContext(Dispatchers.IO){hub.store.connection(service)?.generation ?: -1L}
                context.startActivity(hub.privateReads.startX())
                xStartGeneration=generation
                "X 로그인 화면을 열었어요."
            }},enabled=available,fullWidth=true)
        }else if(secretVisible)ConnectionSecurityCard {
            ConnectionSecretHelp(service)
            if(naverMail){
                Text("메일을 읽을 때만 연결해요. 네이버 검색은 연결 없이 쓸 수 있어요.",style=ZipType.Body)
                ZipOutlinedTextField(naverAccount,{if(it.length<=74)naverAccount=it},Modifier.fillMaxWidth(),singleLine=true,
                    enabled=available,label={Text("네이버 메일 아이디")},
                    keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=KeyboardType.Email))
                ZipOutlinedTextField(token,{if(it.length<=128)token=it},Modifier.fillMaxWidth(),singleLine=true,
                    enabled=available,label={Text("메일 앱 전용 비밀번호")},visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
                ZipPill("네이버 메일 연결",{
                    val account=naverAccount.trim()
                    val secret=token
                    token=""
                    run("네이버 메일 연결 확인 중"){
                        hub.privateReads.connectNaver(account,secret)
                        hub.clearCache()
                        "네이버 메일 연결 완료"
                    }
                },kind=ZipPillKind.Primary,onDark=true,fullWidth=true,enabled=available&&naverAccount.isNotBlank()&&token.isNotBlank())
            }else{
                ZipOutlinedTextField(token,{token=it.take(500)},Modifier.fillMaxWidth(),singleLine=true,enabled=available,
                    label={Text("연결 열쇠 글자")},visualTransformation=PasswordVisualTransformation(),
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
                if(service==ConnectedService.TELEGRAM)
                    ZipOutlinedTextField(telegramChat,{telegramChat=it.take(21)},Modifier.fillMaxWidth(),singleLine=true,
                        enabled=available,label={Text("허용할 대화방 번호")})
                ZipPill("연결 확인하고 저장",{
                    val secret=token
                    token=""
                    run("서비스 연결 확인 중"){
                        hub.configureToken(service,secret,telegramChat.takeIf{it.isNotBlank()})
                        "연결 확인 및 저장 완료"
                    }
                },kind=ZipPillKind.Primary,onDark=true,fullWidth=true,enabled=available&&token.isNotBlank())
            }
        }
        if(state.connected)ZipPill("연결 끊기",{disconnect=true},kind=ZipPillKind.Secondary,enabled=available,fullWidth=true)
    }
    if(disconnect)AlertDialog(
        onDismissRequest={disconnect=false},
        icon={ZipMetalLockTile(size=38.dp)},
        title={Text("연결을 끊을까요?",style=ZipType.Title)},
        text={Text("${service.label} 계정은 다시 연결할 수 있어요.",style=ZipType.Body)},
        confirmButton={ZipPill("연결 끊기",{
            disconnect=false
            run("연결을 끊는 중"){
                withContext(Dispatchers.IO){hub.disconnect(service)}
                "연결을 끊었어요."
            }
        },kind=ZipPillKind.Primary,onDark=true)},
        dismissButton={ZipPill("취소",{disconnect=false},kind=ZipPillKind.Secondary,onDark=true)},
        containerColor=ZipHapTokens.Night,titleContentColor=ZipHapTokens.NightText,textContentColor=ZipHapTokens.NightText,
        properties=androidx.compose.ui.window.DialogProperties(securePolicy=androidx.compose.ui.window.SecureFlagPolicy.SecureOn)
    )
}
