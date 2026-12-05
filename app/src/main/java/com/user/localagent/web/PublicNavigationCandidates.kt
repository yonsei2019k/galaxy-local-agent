package com.user.localagent.web

import com.user.localagent.core.ConversationPrivacy
import com.user.localagent.core.CredentialRedaction
import java.net.URI
import kotlinx.serialization.json.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** Candidate destinations from a public page. They are neither read receipts nor action instructions. */
internal object PublicNavigationCandidates {
    const val KEY = "navigationCandidates"
    private const val LIMIT = 20
    private val publicSections=setOf("overview","about","guide","visit","accessibility","hours","admission",
        "directions","facilities","help","support","faq","contact","map","services","policy","information")
    private val pageNumber=Regex("[0-9]{1,3}")
    private val tabNumber=Regex("[0-9]{1,2}")

    /** Retain only bounded navigation selectors. Unknown fields are never removed or forwarded. */
    fun acceptsSelector(query:String?):Boolean {
        if(query==null)return true
        if(query.length !in 3..96)return false
        val keys=mutableSetOf<String>()
        return query.split('&').all { field ->
            val (key,value)=field.split('=',limit=2).takeIf {it.size==2}?:return@all false
            keys.add(key)&&when(key){
                "page" -> pageNumber.matches(value)
                "tab" -> tabNumber.matches(value)||value in publicSections
                "section","menuId" -> value in publicSections
                else -> false
            }
        }
    }

    fun collect(page:URI, document:Document):JsonArray {
        fun candidates(anchors:Iterable<Element>) = anchors.asSequence().take(800).mapNotNull { anchor ->
            val target = anchor.attr("href").trim()
            if (target.isEmpty() || target.startsWith('#') || anchor.hasAttr("download")) return@mapNotNull null
            val absolute = if (target.startsWith('?')) page.toString().substringBefore('?')+target
                else runCatching { page.resolve(target).toString() }.getOrNull() ?: return@mapNotNull null
            row(page,absolute,anchor.text())
        }.distinctBy { it["url"] }
        val primary = candidates(document.select("main a[href], [role=main] a[href], #content a[href], #contents a[href], article a[href]"))
        val menu = candidates(document.select("nav a[href], [role=navigation] a[href]"))
        val named = primary.take(12) + menu.take(8) + candidates(document.select("a[href]"))
        val (plain,selected)=named.distinctBy { it["url"] }.take(120)
            .partition { '?' !in it.getValue("url").jsonPrimitive.content }
        return JsonArray((plain.take(12)+selected.take(8)+plain.drop(12)+selected.drop(8)).take(LIMIT))
    }

    fun project(pageUrl:String, entries:JsonArray?):JsonArray {
        val page = runCatching { PublicWebSafety.requireHttps(pageUrl) }.getOrNull() ?: return JsonArray(emptyList())
        return JsonArray(entries.orEmpty().take(LIMIT).mapNotNull { element ->
            val data = element as? JsonObject ?: return@mapNotNull null
            val url = (data["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
            val label = (data["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
            row(page,url,label)
        }.distinctBy { it["url"] })
    }

    private fun row(page:URI,raw:String,label:String):JsonObject? {
        if (raw.length !in 1..350 || label.length !in 2..100 || raw.any { it in "#%" }) return null
        val target = runCatching { PublicWebSafety.requireHttps(raw).normalize() }.getOrNull() ?: return null
        if (!page.host.equals(target.host,true)||!acceptsSelector(target.rawQuery)||
            (page.rawPath==target.rawPath&&page.rawQuery==target.rawQuery))return null
        if (listOf(label,raw).any { ConversationPrivacy.sensitiveText(it) || CredentialRedaction.redact(it).count != 0 }) return null
        return buildJsonObject { put("url",target.toString());put("label",label) }
    }
}
