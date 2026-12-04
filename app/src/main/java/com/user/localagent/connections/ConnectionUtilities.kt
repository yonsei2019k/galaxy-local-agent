package com.user.localagent.connections

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.user.localagent.core.ToolCall
import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.runtime.R
import com.user.localagent.ui.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun readCapability(service:ConnectedService):String=when(service){
    ConnectedService.GMAIL,ConnectedService.NAVER_MAIL,ConnectedService.OUTLOOK_MAIL->"받은 메일 찾기"
    ConnectedService.CALENDAR,ConnectedService.OUTLOOK_CALENDAR->"일정과 시간 확인"
    ConnectedService.CONTACTS->"저장한 연락처 찾기"
    ConnectedService.TASKS,ConnectedService.TODOIST->"저장한 할 일 확인"
    ConnectedService.SLACK,ConnectedService.TELEGRAM->"허용한 대화 읽기"
    ConnectedService.GITHUB->"저장소의 열린 이슈 목록 확인"
    ConnectedService.X_BOOKMARKS->"저장한 글 확인"
    ConnectedService.PHOTOS->"직접 고른 사진 목록 확인"
    ConnectedService.YOUTUBE->"동영상과 재생목록 찾기"
    ConnectedService.FORMS->"설문 문항과 응답 보기"
    else->"허용한 문서와 자료 읽기"
}

internal fun writeCapability(service:ConnectedService):String=when(service){
    ConnectedService.GMAIL->"메일 초안 작성, 별도 확인 뒤 발송"
    ConnectedService.CALENDAR->"캘린더에 일정 추가"
    ConnectedService.TASKS->"할 일 추가와 완료"
    ConnectedService.FORMS->"비공개 설문 만들기"
    else->"서비스에서 허용한 범위의 자료 만들기"
}

@Composable
internal fun ConnectionSecurityCard(content:@Composable ColumnScope.()->Unit){
    Surface(color=ZipHapTokens.Night,contentColor=ZipHapTokens.NightText,shape=RoundedCornerShape(ZipHapTokens.RadiusCard)){
        Column(Modifier.fillMaxWidth().padding(ZipHapTokens.Space4),verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space3)){
            Row(horizontalArrangement=Arrangement.spacedBy(ZipHapTokens.Space3),verticalAlignment=Alignment.CenterVertically){
                ZipMetalLockTile(size=34.dp)
                Text("보안 입력",style=ZipType.Title)
            }
            content()
        }
    }
}

@Composable
internal fun ConnectionSecretHelp(service:ConnectedService){
    var expanded by remember {mutableStateOf(false)}
    ZipPill(if(expanded)"안내 접기" else "어디에서 받나요?",{expanded=!expanded},kind=ZipPillKind.Secondary,size=ZipPillSize.Small,onDark=true)
    if(expanded)Text(when(service){
        ConnectedService.NAVER_MAIL->"네이버 보안 설정에서 2단계 인증을 켜요. 메일 앱 전용 비밀번호를 발급받아 아래에 넣으세요."
        ConnectedService.TELEGRAM->"텔레그램에서 BotFather로 만든 봇의 열쇠 글자를 복사해요. 허용할 대화방 번호도 넣으세요."
        ConnectedService.SLACK->"Slack 앱 설정에서 채널 기록을 읽을 수 있는 열쇠를 만들어요. 봇을 쓰면 해당 채널에도 초대해 주세요."
        ConnectedService.GITHUB->"GitHub 개발자 설정에서 이슈를 읽을 수 있는 열쇠를 만들어요. 확인할 저장소만 선택해 주세요."
        ConnectedService.NOTION->"Notion 연결 설정에서 열쇠를 만들고, 읽을 페이지에 그 연결을 추가해 주세요."
        else->"서비스 계정 설정에서 연결 열쇠 글자를 복사해 아래에 넣으세요."
    },style=ZipType.Small)
}

@Composable
internal fun ConnectionFileTools(hub:ConnectionHub){
    val scope=rememberCoroutineScope()
    var fileAllowed by remember {mutableStateOf(hub.pc.enabled())}
    var result by remember {mutableStateOf("")}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)scope.launch{
            try {result=hub.pc.select(uri)}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){result="고른 파일 확인 필요"}
        }
    }
    ConnectionInfoCard {
        Text("내가 고른 파일 분석",style=ZipType.Title,color=ZipHapTokens.TextStrong)
        Row(verticalAlignment=Alignment.CenterVertically){
            Switch(fileAllowed,onCheckedChange={hub.pc.allow(it);fileAllowed=it},colors=zipSwitchColors())
            Text("선택한 파일을 내 컴퓨터에서 분석하도록 허용",Modifier.padding(start=ZipHapTokens.Space2),style=ZipType.Body,color=ZipHapTokens.TextStrong)
        }
        ZipPill("분석할 파일 고르기",{picker.launch(arrayOf("*/*"))},kind=ZipPillKind.Secondary,onGroup=true,enabled=fileAllowed,fullWidth=true)
        if(result.isNotBlank())Text(result,style=ZipType.Body,color=ZipHapTokens.TextStrong)
    }
}

@Composable
internal fun ConnectionPhotoPicker(hub:ConnectionHub){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var result by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    fun run(action:suspend ()->String){
        if(busy)return
        busy=true
        scope.launch{
            try{result=action()}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){result="Google Photos 선택 상태 확인 필요"}
            finally{busy=false}
        }
    }
    ConnectionInfoCard {
        ZipPill("Google Photos에서 사진 선택",{run{
            context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(hub.createPhotoSelection())))
            "사진 선택 대기"
        }},kind=ZipPillKind.Secondary,onGroup=true,enabled=!busy,fullWidth=true)
        ZipPill("고른 사진 확인",{run {hub.selectedPhotos()}},kind=ZipPillKind.Secondary,onGroup=true,enabled=!busy,fullWidth=true)
        if(result.isNotBlank())Text(result,style=ZipType.Body,color=ZipHapTokens.TextStrong)
    }
}

@Composable
internal fun ConnectionUtilities(hub:ConnectionHub){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val apps=remember(context){ConsumerApps(context)}
    var query by remember {mutableStateOf("")}
    var result by remember {mutableStateOf("")}
    val photo=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)scope.launch{
            try {result=LocalOcr.read(context,uri).text}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){result="사진 글자 읽기 확인 필요"}
        }
    }
    fun open(name:String,useQuery:Boolean=false){
        result=try {
            val args=buildJsonObject {if(useQuery){require(query.isNotBlank());put("query",query)}}
            context.startActivity(apps.prepare(ToolCall(java.util.UUID.randomUUID().toString(),name,args)))
            ""
        }catch(_:Exception){"앱 또는 검색어 확인 필요"}
    }
    Column(verticalArrangement=Arrangement.spacedBy(ZipListRowStyle.GroupGap)){
        ConnectionTitle("사진·파일과 휴대폰 앱",R.drawable.zi_clay_document)
        ZipPill("사진의 글자 읽기",{photo.launch(arrayOf("image/*"))},kind=ZipPillKind.Secondary,fullWidth=true)
        ConnectionFileTools(hub)
        ZipOutlinedTextField(query,{query=it.take(2048)},Modifier.fillMaxWidth(),singleLine=true,label={Text("장소, 작품, 상품이나 웹 주소")})
        ZipListGroup {
            for((label,tool) in listOf("티맵" to "open_tmap","넷플릭스" to "open_netflix","쿠팡" to "open_coupang","쿠팡이츠" to "open_coupang_eats"))
                ZipListRow(label+" 열기",onClick={open(tool)})
            ZipListRow("입력한 장소를 티맵에서 찾기",onClick={open("open_tmap",true)})
            ZipListRow("입력한 작품을 넷플릭스에서 찾기",onClick={open("search_netflix",true)})
            ZipListRow("입력한 상품을 쿠팡에서 찾기",onClick={open("search_coupang",true)})
            ZipListRow("쿠팡 구매후기 준비",onClick={context.startActivity(Intent(context,CoupangReviewActivity::class.java))})
            ZipListRow("입력한 주소를 다른 앱으로 공유",onClick={
                result=try {
                    val address=java.net.URI(query)
                    require(address.scheme=="https"&&!address.host.isNullOrBlank()&&address.userInfo==null)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT,query),"자료를 받을 앱 선택"))
                    ""
                }catch(_:Exception){"공유할 HTTPS 주소 확인 필요"}
            })
        }
        if(result.isNotBlank())androidx.compose.foundation.text.selection.SelectionContainer {Text(result,style=ZipType.Body,color=ZipHapTokens.TextStrong)}
    }
}
