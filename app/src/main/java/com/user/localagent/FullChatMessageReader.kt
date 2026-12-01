package com.user.localagent

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.user.localagent.externalagent.CloudAgentFinals
import com.user.localagent.ui.ZipSheet

internal const val CHAT_PREVIEW_LENGTH=32_000

internal fun publicChatBody(text:String,assistant:Boolean,files:List<String>):String {
    val body=(if(assistant)CloudAgentFinals.visibleAnswer(text) else text).replace(GoalPdfEmail.MARKER,"")
    return files.fold(body){value,name->value.replace("[[file:$name]]","")}.trimEnd()
}

private fun safeEnd(text:String,offset:Int):Int {
    if(offset in 1 until text.length && text[offset-1].isHighSurrogate() && text[offset].isLowSurrogate())return offset-1
    return offset
}

internal fun chatPreview(body:String):String=if(body.length<=CHAT_PREVIEW_LENGTH)body else body.substring(0,safeEnd(body,CHAT_PREVIEW_LENGTH))

/** Offsets into the displayed original: joining all pages reproduces the full visible body. */
internal fun fullChatPageOffsets(body:String):List<Int> = buildList {
    add(0)
    var start=0
    while(start<body.length){
        val cap=safeEnd(body,(start.toLong()+4000).coerceAtMost(body.length.toLong()).toInt())
        var end=cap
        if(cap<body.length) {
            for(index in cap-1 downTo start+2000)if(body[index]=='\n'){end=index+1;break}
        }
        add(end);start=end
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FullChatMessageReader(body:String,onClose:()->Unit) {
    val offsets=remember(body){fullChatPageOffsets(body)}
    var selected by remember {mutableIntStateOf(0)}
    val count=offsets.lastIndex
    if(count<1)return
    val page=selected.coerceIn(0,count-1)
    ZipSheet(onDismissRequest=onClose,title="전체 글",scrollable=false) {
        key(page) {
            SelectionContainer(Modifier.fillMaxWidth().heightIn(max=360.dp).verticalScroll(rememberScrollState())) {
                Text(body.substring(offsets[page],offsets[page+1]),style=MaterialTheme.typography.bodyLarge)
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            TextButton(enabled=page>0,onClick={selected=page-1}){Text("이전 쪽")}
            Text("${page+1} / $count",modifier=Modifier.align(androidx.compose.ui.Alignment.CenterVertically))
            TextButton(enabled=page+1<count,onClick={selected=page+1}){Text("다음 쪽")}
            TextButton(onClick=onClose){Text("닫기")}
        }
    }
}
