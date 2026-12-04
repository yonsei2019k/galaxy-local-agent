package com.user.localagent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.user.localagent.AppContainer
import com.user.localagent.core.CapabilityAvailability
import com.user.localagent.core.ToolCapability
import com.user.localagent.core.connections.ConsumerApp
import com.user.localagent.core.connections.ConsumerAppCatalog
import com.user.localagent.core.connections.GovernmentService
import com.user.localagent.core.connections.LifeServiceCatalog
import com.user.localagent.connections.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation

private data class Example(val title:String,val request:String)

private val examples=mapOf(
    "list_calendar_events" to Example("휴대폰 일정 확인","내일 일정 보여줘."),
    "prepare_calendar_event" to Example("캘린더에 일정 추가 준비","모레 오후 3시 일정 추가를 준비해 줘."),
    "find_free_time" to Example("빈 시간 계산","내일 오후 2시부터 5시 사이에 한 시간 비는 때를 찾아 줘. 바쁜 시간은 오후 3시부터 4시야."),
    "search_contacts" to Example("연락처 찾기","연락처에서 이름으로 사람을 찾고 싶어."),
    "search_web" to Example("웹에서 자료 찾기","관심 있는 주제의 공식 자료를 찾아서 출처와 함께 정리해 줘."),
    "search_shopping" to Example("상품과 가격 비교","구매 후보 세 개의 가격과 조건을 출처와 함께 비교해 줘."),
    "open_map" to Example("지도에서 장소 찾기","지도에서 서울역을 열어 줘."),
    "calculate" to Example("계산","3만 원의 15%가 얼마인지 계산해 줘."),
    "save_note" to Example("메모 저장","내일 확인할 일을 메모로 남기고 싶어."),
    "generate_image" to Example("이미지 만들기","햇빛이 들어오는 작은 작업실 이미지를 만들고 싶어."),
    "transcribe_recording" to Example("녹음을 글로 바꾸기","내가 고른 녹음 파일을 글로 바꿔 줘.")
)

/**
 * Quick jobs (moved from the drawer, design 2.0 phase 3). A tap puts the request into the chat composer like the other
 * examples here; the owner sends it. Keep these in step with web-ui/src/QuickJobs.tsx.
 */
internal data class QuickJob(val title:String,val request:String,val clay:Int)

internal val quickJobs=listOf(
    QuickJob("안 쓴 구매후기 챙기기","아직 후기를 쓰지 않은 구매 내역을 찾아 줘. 내가 알려 주는 사용 경험으로 후기 초안을 만들고, 올리기 전에 보여 줘.",
        com.user.localagent.runtime.R.drawable.zi_clay_memo),
    QuickJob("오늘 출석 체크 챙기기","오늘 확인할 출석 체크가 있는지 봐 줘. 어느 서비스인지 모르면 먼저 물어봐 줘. 서비스에서 허용하는 간단한 체크인만 처리하고, 직접 참여하거나 인증해야 하는 출석은 따로 알려 줘.",
        com.user.localagent.runtime.R.drawable.zi_clay_tasks),
    QuickJob("안 쓰는 사이트 탈퇴 정리","안 쓰는 사이트를 정리하고 싶어. 탈퇴할 사이트를 고를 수 있게 도와줘. 탈퇴 전에 계정과 사라질 자료를 알려 주고, 내가 확인한 뒤에 탈퇴해 줘.",
        com.user.localagent.runtime.R.drawable.zi_clay_archive),
)

/** Clay icon for a capability row (visual only; one per kind). */
internal fun capabilityClay(id:String):Int = when(id){
    "list_calendar_events","prepare_calendar_event","find_free_time"->com.user.localagent.runtime.R.drawable.zi_clay_calendar
    "search_contacts"->com.user.localagent.runtime.R.drawable.zi_clay_contacts
    "search_web"->com.user.localagent.runtime.R.drawable.zi_clay_explore
    "search_shopping"->com.user.localagent.runtime.R.drawable.zi_clay_sheet
    "open_map"->com.user.localagent.runtime.R.drawable.zi_clay_travel
    "calculate"->com.user.localagent.runtime.R.drawable.zi_clay_code
    "save_note"->com.user.localagent.runtime.R.drawable.zi_clay_memo
    "generate_image"->com.user.localagent.runtime.R.drawable.zi_clay_image
    "transcribe_recording"->com.user.localagent.runtime.R.drawable.zi_clay_mic
    else->com.user.localagent.runtime.R.drawable.zi_clay_sparkle
}

/**
 * 할 수 있는 일 (design 2.0): large title, search, then grouped rows only. The old "해볼 일 / 앱과 서비스" chip toggle
 * is gone; connections (calendar, contacts, maps, accounts) live only in 앱과 서비스 연결, reached from the last row.
 */
@Composable internal fun OfficeCapabilityShelf(
    app:AppContainer,onConnections:()->Unit,onImages:()->Unit,onDraft:(String)->Boolean,modifier:Modifier=Modifier
){
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var capabilities by remember{mutableStateOf<List<ToolCapability>?>(null)}
    var query by rememberSaveable{mutableStateOf("")}
    var failure by remember{mutableStateOf(false)}
    var draftPreserved by remember{mutableStateOf(false)}
    LaunchedEffect(app,lifecycle){
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            try{
                capabilities=app.capabilitySnapshot()
                failure=false
            }
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){failure=true}
            awaitCancellation()
        }
    }
    val detected=capabilities.orEmpty()
    val byId=detected.associateBy{it.id}
    val consumerTools=ConsumerAppCatalog.appForTool
    val text=query.trim()
    fun matches(vararg fields:String)=text.isEmpty()||fields.any{it.contains(text,ignoreCase=true)}
    fun draft(request:String){draftPreserved=!onDraft(request)}
    val jobs=quickJobs.filter{matches(it.title)}
    val examplesShown=examples.entries.filter{(id,example)->
        byId[id]?.availability!=CapabilityAvailability.NOT_IMPLEMENTED&&matches(example.title)
    }
    val phoneApps=ConsumerApp.entries.filter{matches(it.label)}
    val publicSites=(GovernmentService.entries.map{it.label}+LifeServiceCatalog.serviceLabels).filter{matches(it)}
    val showConnections=matches(CONNECTIONS_TITLE,"메일","캘린더","연락처","지도","계정")
    LazyColumn(modifier.fillMaxWidth().imePadding().testTag("capabilities-page"),
        verticalArrangement=Arrangement.spacedBy(ZipListRowStyle.GroupGap),contentPadding=PaddingValues(bottom=24.dp)){
        item{
            Column(verticalArrangement=Arrangement.spacedBy(ZipHapTokens.Space2)){
                ZipLargeTitle("할 수 있는 일")
                ZipTextField(query,{query=it.take(100)},Modifier.testTag("capabilities-search"),
                    placeholder="이름이나 하고 싶은 일 검색",singleLine=true)
                if(failure)ZipStatusChip("기능 목록을 확인하지 못했어요.",ZipStatusTone.Attention)
                else if(capabilities==null)LinearProgressIndicator(Modifier.fillMaxWidth(),color=ZipHapTokens.Primary,trackColor=ZipHapTokens.Group)
                if(draftPreserved)ZipStatusChip("입력 중인 메시지를 그대로 두었어요.")
            }
        }
        if(jobs.isNotEmpty())item{
            ZipListGroup(label="자주 맡는 알바"){
                jobs.forEach{job->ZipListRow(job.title,Modifier.testTag("quick-job"),clay=job.clay,onClick={draft(job.request)})}
            }
        }
        if(examplesShown.isNotEmpty())item{
            ZipListGroup(label="해볼 일"){
                examplesShown.forEach{(id,example)->
                    if(id=="generate_image")ZipListRow(example.title,clay=capabilityClay(id),secondary="이미지 작업실 열기",onClick=onImages)
                    else ZipListRow(example.title,clay=capabilityClay(id),secondary="채팅에 예시 넣기",onClick={draft(example.request)})
                }
            }
        }
        if(phoneApps.isNotEmpty())item{
            ZipListGroup(label="휴대폰 앱"){
                phoneApps.forEach{item->
                    val verified=consumerTools.filterValues{it==item}.keys.mapNotNull(byId::get).any{it.availability==CapabilityAvailability.INSTALLED}
                    ZipListRow(item.label,clay=com.user.localagent.runtime.R.drawable.zi_clay_phone,secondary="채팅에서 요청하기",
                        onClick={draft("${item.label} 앱에서 할 일을 도와줘.")},
                        trailing=ZipListRowTrailing.Chip(if(verified)ZipStatus("휴대폰에서 이용 가능",ZipStatusTone.Ok)
                            else ZipStatus("휴대폰 앱 확인 필요",ZipStatusTone.Attention)))
                }
            }
        }
        if(publicSites.isNotEmpty())item{
            ZipListGroup(label="공공·생활 서비스"){
                publicSites.forEach{service->
                    ZipListRow(service,clay=com.user.localagent.runtime.R.drawable.zi_clay_explore,secondary="공식 서비스 이용 방법을 채팅에서 확인해요.",
                        onClick={draft("${service}에서 필요한 일을 처리할 수 있게 안내해 줘.")})
                }
            }
        }
        if(showConnections)item{
            ZipListGroup{
                ZipListRow(CONNECTIONS_TITLE,Modifier.testTag("capabilities-connections"),clay=com.user.localagent.runtime.R.drawable.zi_clay_connections,
                    secondary="휴대폰, 계정, 컴퓨터의 연결을 확인해요.",onClick=onConnections)
            }
        }
        if(capabilities!=null&&jobs.isEmpty()&&examplesShown.isEmpty()&&phoneApps.isEmpty()&&publicSites.isEmpty()&&!showConnections)item{
            ZipEmptyState(com.user.localagent.runtime.R.drawable.zi_ill_web,"검색 결과가 없어요.","")
        }
    }
}
