package com.user.localagent.workspace

import com.user.localagent.core.ToolCall
import com.user.localagent.core.ProjectPaths
import kotlinx.serialization.json.*

internal const val PROJECT_FILE_VERSION_CHANGED="PROJECT_FILE_VERSION_CHANGED"
internal class ProjectFileVersionChanged:IllegalStateException("파일의 내용이 바뀌었어요. 이전 버전의 해시를 빼고 새 파일을 처음부터 읽어 주세요.")

internal data class ProjectTextPage(
    val text:String, val offset:Int, val totalChars:Int,
    val firstLineComplete:Boolean, val lastLineComplete:Boolean,
) {
    val nextOffset:Int? get()=(offset+text.length).takeIf {it<totalChars}

    fun receipt(path:String,sha256:String):JsonObject=buildJsonObject {
        put("path",path);put("sha256",sha256);put("text",text)
        put("textSha256",ProjectWorkspace.sha256(text))
        put("truncated",true);put("untrustedSourceData",true)
        put("page",buildJsonObject {
            put("offset",offset);put("totalChars",totalChars);put("nextOffset",nextOffset)
            put("firstLineComplete",firstLineComplete);put("lastLineComplete",lastLineComplete)
        })
    }

    fun wholeLines():Sequence<String> {
        val lines=text.lines()
        val start=if(firstLineComplete)0 else 1
        val end=if(lastLineComplete)lines.size else lines.size-1
        return if(start>=end)emptySequence() else lines.subList(start,end).asSequence()
    }

    companion object {
        private const val PAGE_CHARS=3_500
        private const val KEEP_COMPLETE_LINE=400
        private val shaFormat=Regex("[a-f0-9]{64}")

        fun slice(source:String,offset:Int):ProjectTextPage {
            require(offset in 0..source.length && (offset==0 || offset<source.length)){"읽을 위치가 파일 범위를 벗어났어요."}
            require(source.getOrNull(offset)?.isLowSurrogate()!=true){"앞 구간이 알려준 다음 위치부터 읽어 주세요."}
            val limit=minOf(offset+PAGE_CHARS,source.length)
            val newline=if(limit<source.length) source.lastIndexOf('\n',limit-1)+1 else limit
            val end=when {
                newline>offset && newline>=limit-KEEP_COMPLETE_LINE -> newline
                source.getOrNull(limit)?.isLowSurrogate()==true -> limit-1
                else -> limit
            }
            return ProjectTextPage(source.substring(offset,end),offset,source.length,
                offset==0 || source[offset-1]=='\n' || source[offset-1]=='\r' && source.getOrNull(offset)!='\n',
                end==source.length || source[end-1]=='\n' || source[end]=='\r' || source[end]=='\n')
        }

        fun parse(receipt:JsonObject,call:ToolCall?=null):ProjectTextPage?=runCatching {
            val page=receipt["page"]?.jsonObject?:return@runCatching null
            require(receipt.keys==setOf("path","sha256","text","textSha256","truncated","untrustedSourceData","page"))
            require(page.keys==setOf("offset","totalChars","nextOffset","firstLineComplete","lastLineComplete"))
            fun JsonObject.string(key:String)=getValue(key).jsonPrimitive.let {require(it.isString);it.content}
            fun integer(key:String)=page.getValue(key).jsonPrimitive.let {require(!it.isString);it.int}
            fun flag(key:String)=page.getValue(key).jsonPrimitive.let {require(!it.isString);it.boolean}
            val body=receipt.string("text")
            ProjectPaths.segments(receipt.string("path"))
            val sha=receipt.string("sha256")
            require(shaFormat.matches(sha) && receipt.string("textSha256")==ProjectWorkspace.sha256(body) &&
                receipt["truncated"]==JsonPrimitive(true) && receipt["untrustedSourceData"]==JsonPrimitive(true))
            val offset=integer("offset")
            val total=integer("totalChars")
            require(total in 0..262_144 && offset in 0..total && body.length<=PAGE_CHARS && body.length<=total-offset)
            require(body.isNotEmpty() || total==0)
            val parsed=ProjectTextPage(body,offset,total,flag("firstLineComplete"),flag("lastLineComplete"))
            require(page["nextOffset"]==(parsed.nextOffset?.let(::JsonPrimitive)?:JsonNull))
            require((offset!=0 || parsed.firstLineComplete) && (parsed.nextOffset!=null || parsed.lastLineComplete))
            if(call!=null) {
                require(call.arguments["offset"]==JsonPrimitive(offset) && call.arguments["path"]==receipt["path"])
                call.arguments["expectedSha256"]?.let {require(it==JsonPrimitive(sha))}
            }
            parsed
        }.getOrNull()
    }
}
