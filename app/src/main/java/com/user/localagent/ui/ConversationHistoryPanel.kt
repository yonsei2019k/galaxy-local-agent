package com.user.localagent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.user.localagent.AppContainer
import com.user.localagent.data.MessageCursor
import com.user.localagent.data.MessageRecord
import com.user.localagent.diagnostics.ConversationDiagnostics
import com.user.localagent.diagnostics.ConversationExportFormat
import com.user.localagent.diagnostics.ConversationExportMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 보관함 (design 2.0): large title, one row of segment pills, then the saved items as clay-icon rows with
 * "날짜 · 출처". Search sits behind the top bar's search button ([searchOpen]); the 대화 검색 entry ([searchOnly])
 * opens straight into it. Opening a row shows its text in a sheet with copyable text and 삭제. Export is a row
 * at the end that opens a sheet. An explicit save first freezes its query and complete file locally.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ConversationHistoryPanel(app:AppContainer,searchOnly:Boolean=false,searchOpen:Boolean=false,assistantName:String="집순이",onStatus:(String)->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val diagnostics=remember(app){ConversationDiagnostics(app.repository)}
    val messages=remember{mutableStateListOf<MessageRecord>()}
    var queryDraft by rememberSaveable{mutableStateOf("")}
    val searchFocus=remember{FocusRequester()}
    val keyboard=LocalSoftwareKeyboardController.current
    LaunchedEffect(searchOnly,searchOpen){
        if(searchOnly||searchOpen){
            delay(150)
            searchFocus.requestFocus()
            keyboard?.show()
        }
    }
    var query by rememberSaveable{mutableStateOf("")}
    var revision by remember{mutableIntStateOf(0)}
    var pageLoaded by remember(query,revision) { mutableStateOf(false) }
    var loadFailed by remember(query,revision) { mutableStateOf(false) }
    var total by remember{mutableLongStateOf(0)}
    var cursor by remember{mutableStateOf<MessageCursor?>(null)}
    var busy by remember{mutableStateOf(false)}
    var deleteTarget by remember{mutableStateOf<MessageRecord?>(null)}
    var exportFormat by remember{mutableStateOf(ConversationExportFormat.JSON)}
    val exports=remember(context){PendingFileExports.get(context)}
    val exportOwner="conversation-history"
    var exportToken by rememberSaveable{mutableStateOf(exports.activeToken(exportOwner))}
    val formatter=remember{DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm").withZone(ZoneId.of("Asia/Seoul"))}
    var segment by rememberSaveable{mutableStateOf(ArchiveSegment.ALL)}
    var openMessage by remember{mutableStateOf<MessageRecord?>(null)}
    var exportOpen by rememberSaveable{mutableStateOf(false)}

    fun submitSearch() {
        if (busy) return
        query = queryDraft.trim()
        revision++
        keyboard?.hide()
    }

    fun finishExport(uri:android.net.Uri?,format:ConversationExportFormat){
        val token=exportToken;val extension=if(format==ConversationExportFormat.JSON)"json"else"txt"
        if(uri==null){exports.cancel(token);exportToken=null;return}
        busy=true
        scope.launch {
            try {
                val snapshot=exports.request(token,exportOwner,extension)
                val saved=savePendingExport(context,exports,token,exportOwner,extension,uri){/* Full snapshot SHA readback is performed by the shared writer. */}
                if(saved){
                    val details=checkNotNull(snapshot?.details)
                    val count=checkNotNull(details.messageCount);val partial=checkNotNull(details.truncated)
                    onStatus("선택 당시 검색 범위의 대화 ${count}개를 ${if(format==ConversationExportFormat.JSON)"JSON"else"텍스트"}로 저장하고 파일 SHA-256 일치를 확인했습니다.${if(partial)" 크기·개수 제한으로 일부만 포함됩니다."else""}")
                }
            }catch(cancel:CancellationException){onStatus("내보내기를 중단했습니다. 선택한 파일이 일부만 저장됐을 수 있습니다.");throw cancel}
            catch(error:Exception){onStatus(error.message?.take(200)?:"대화를 내보내지 못했습니다. 저장을 다시 눌러주세요.")}
            finally{exportToken=null;busy=false}
        }
    }
    val jsonDestination=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){finishExport(it,ConversationExportFormat.JSON)}
    val textDestination=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")){finishExport(it,ConversationExportFormat.TEXT)}
    fun prepareExport(){
        if(busy||exportToken!=null)return
        val sourceQuery=query;val format=exportFormat;val extension=if(format==ConversationExportFormat.JSON)"json"else"txt"
        busy=true
        scope.launch {
            try {
                var metadata:ConversationExportMetadata?=null
                val snapshot=exports.prepare(exportOwner,extension,details={
                    val record=checkNotNull(metadata)
                    PendingExportDetails(messageCount=record.messageCount,truncated=record.truncated,query=sourceQuery)
                }){file->metadata=file.outputStream().use{diagnostics.exportSnapshot(it,limit=10_000,query=sourceQuery,format=format)}}
                exportToken=snapshot.token
                onStatus("대화 ${metadata?.messageCount}개의 저장용 복사본을 준비했습니다.${if(metadata?.truncated==true)" 제한으로 일부만 포함됩니다."else""} 저장 위치를 선택해주세요.")
                try{if(format==ConversationExportFormat.JSON)jsonDestination.launch("ZipHap-conversations.json")else textDestination.launch("ZipHap-conversations.txt")}
                catch(failure:Exception){exports.cancel(snapshot.token);exportToken=null;throw failure}
            }catch(cancel:CancellationException){throw cancel}
            catch(error:Exception){onStatus(error.message?.take(200)?:"대화 저장용 복사본을 준비하지 못했습니다.")}
            finally{busy=false}
        }
    }
    LaunchedEffect(app,query,revision){
        busy=true
        try {
            val page=app.repository.messagePage(limit=50,query=query)
            total=app.repository.messageCount(query)
            messages.clear()
            messages.addAll(page.messages)
            cursor=page.nextCursor
            pageLoaded=true
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){loadFailed=true}
        finally{busy=false}
    }
    val shown=if(pageLoaded)messages.map{it to archiveItem(it.text)}.filter{it.second.kind in segment.kinds} else emptyList()
    LazyColumn(Modifier.fillMaxSize().imePadding().testTag("archive-page"),verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space3),
        contentPadding=PaddingValues(bottom=24.dp)) {
        if(!searchOnly)item{ZipLargeTitle("보관함")}
        if(searchOnly||searchOpen)item {Column(verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2)){
            ZipTextField(queryDraft,{if(it.length<=500)queryDraft=it},Modifier.focusRequester(searchFocus).testTag("archive-search"),
                placeholder="대화 내용 검색",singleLine=true,
                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),keyboardActions=KeyboardActions(onSearch={submitSearch()}))
            Row(horizontalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2)){
                ZipPill("검색",::submitSearch,Modifier.weight(1f),enabled=!busy,fullWidth=true)
                ZipPill("전체",{queryDraft="";query="";revision++},Modifier.weight(1f),ZipPillKind.Secondary,enabled=!busy,fullWidth=true)
            }
        }}
        item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("archive-segments"),
                horizontalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2)){
                ArchiveSegment.entries.forEach{entry->
                    ZipFilterChip(selected=segment==entry,onClick={segment=entry},label={Text(entry.label)})
                }
            }
        }
        if(pageLoaded&&shown.size<total&&(query.isNotBlank()||segment!=ArchiveSegment.ALL))item{ZipStatusChip("${total}개 중 ${shown.size}개 표시")}
        if(busy)item{LinearProgressIndicator(Modifier.fillMaxWidth(),color=ZipHapTokens.Primary,trackColor=ZipHapTokens.Group)}
        if(loadFailed)item {
            ZipEmptyState(com.user.localagent.runtime.R.drawable.zi_ill_error,"대화 기록을 불러오지 못했어요.","") {
                ZipSecondaryButton("다시 불러오기",{revision++},fullWidth=false)
            }
        }
        // One grey group holds the loaded rows (at most 400 are kept in the window).
        if(shown.isNotEmpty())item{
            ZipListGroup(Modifier.testTag("archive-items")){
                shown.forEach{(message,entry)->
                    key(message.id){
                        ZipListRow(entry.title,Modifier.testTag("archive-row"),clay=entry.kind.clay,
                            secondary=archiveSecondary(formatter.format(Instant.ofEpochMilli(message.createdAt)),message.role=="user",assistantName),
                            onClick={openMessage=message},onClickLabel="내용 보기")
                    }
                }
            }
        }
        if(pageLoaded && cursor!=null)item{ZipPill("이전 기록 더 보기",{if(!busy){val next=cursor;busy=true;scope.launch {
            try {
                val page=app.repository.messagePage(next,limit=50,query=query)
                val visibleIds=messages.mapTo(mutableSetOf()){it.id}
                messages.addAll(page.messages.filter {visibleIds.add(it.id)})
                // Retain a bounded browsing window while the cursor can continue through all history.
                if(messages.size>400)repeat(messages.size-400){messages.removeAt(0)}
                cursor=page.nextCursor
            }
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){onStatus("이전 기록을 불러오지 못했습니다.")}
            finally{busy=false}
        }}},kind=ZipPillKind.Secondary,enabled=!busy,fullWidth=true)}
        if(!busy&&!loadFailed&&shown.isEmpty())item{
            ZipEmptyState(com.user.localagent.runtime.R.drawable.zi_ill_archive,
                if(query.isNotBlank())"검색 결과가 없어요." else if(messages.isEmpty())"저장된 대화가 없어요." else "이 종류는 아직 없어요.","")
        }
        if(!searchOnly)item {
            ZipListGroup(Modifier.padding(top=ZipHapTokens.Space3)){
                ZipListRow("대화 파일로 저장",Modifier.testTag("archive-export"),clay=com.user.localagent.runtime.R.drawable.zi_clay_archive,
                    secondary="검색 범위의 기록을 파일로 저장해요.",onClick={exportOpen=true})
            }
        }
    }
    openMessage?.let {message->
        val entry=remember(message.id){archiveItem(message.text)}
        ZipSheet(onDismissRequest={openMessage=null},title=entry.kind.label,actions={
            ZipPill("이 기록 삭제",{openMessage=null;deleteTarget=message},Modifier.weight(1f),ZipPillKind.Secondary,enabled=!busy)
            ZipPill("닫기",{openMessage=null},Modifier.weight(1f),ZipPillKind.Secondary)
        }){
            Text(archiveSecondary(formatter.format(Instant.ofEpochMilli(message.createdAt)),message.role=="user",assistantName),
                style=ZipType.Small,color=ZipHapTokens.TextSecondary)
            SelectionContainer{Text(message.text,style=ZipType.Body,color=ZipHapTokens.TextStrong)}
        }
    }
    if(exportOpen)ZipSheet(onDismissRequest={exportOpen=false},title="대화 파일로 저장",actions={
        ZipPill("닫기",{exportOpen=false},Modifier.weight(1f),ZipPillKind.Secondary)
        ZipPill("대화 파일 저장",{prepareExport()},Modifier.weight(1f),enabled=pageLoaded&&!busy&&exportToken==null)
    }){
        Text("최대 10,000개·20MiB까지 선택한 위치에 저장해요. 일부만 저장되면 파일에 표시해요.",style=ZipType.Small,color=ZipHapTokens.TextSecondary)
        Row(horizontalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2)){
            ZipFilterChip(selected=exportFormat==ConversationExportFormat.JSON,onClick={exportFormat=ConversationExportFormat.JSON},label={Text("JSON")})
            ZipFilterChip(selected=exportFormat==ConversationExportFormat.TEXT,onClick={exportFormat=ConversationExportFormat.TEXT},label={Text("텍스트")})
        }
    }
    deleteTarget?.let {target->ZipSheet(onDismissRequest={deleteTarget=null},title="이 대화 기록을 삭제할까요?",actions={
        ZipPill("취소",{deleteTarget=null},Modifier.weight(1f),ZipPillKind.Secondary)
        ZipPill("삭제",{scope.launch {
            busy=true
            try{app.repository.deleteMessage(target.id);deleteTarget=null;revision++;onStatus("선택한 대화 기록을 삭제했습니다.")}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){onStatus("기록을 삭제하지 못했습니다.")}
            finally{busy=false}
        }},Modifier.weight(1f),enabled=!busy,destructive=true)
    }){
        Text("이 메시지와 연결된 기억을 삭제하고 대화 요약을 초기화합니다. 내보낸 파일은 별도로 관리해야 합니다.",style=ZipType.Body)
    }}
}
