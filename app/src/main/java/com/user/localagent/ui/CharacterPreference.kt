package com.user.localagent.ui

import android.content.SharedPreferences
import java.text.Normalizer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The same appearance and name are restored across the native host and offline chat page.
 * `name` is the owner's name for the character; older saved values have none and use [DEFAULT_NAME].
 */
internal data class CharacterPreference(val variant:String,val color:String,val expr:String,val name:String=DEFAULT_NAME) {
    fun toJson()=buildJsonObject {
        put("variant",variant)
        put("color",color)
        put("expr",expr)
        put("name",name)
    }

    fun update(field:String,value:String):CharacterPreference = when(field) {
        "variant"->copy(variant=value)
        "color"->copy(color=value)
        "expr"->copy(expr=value)
        "name"->normalizeName(value)?.let{copy(name=it)}?:this
        else->this
    }

    // Atlas rows are colors. Each variant occupies a consecutive group of expression columns.
    fun portraitCell(): Pair<Int, Int> {
        val variants = options.getValue("variant")
        val expressions = options.getValue("expr")
        val column = variants.indexOf(variant) * expressions.size + expressions.indexOf(expr)
        return column to options.getValue("color").indexOf(color)
    }

    fun save(prefs:SharedPreferences) {
        prefs.edit().putString("variant",variant).putString("color",color).putString("expr",expr).putString("name",name).apply()
    }

    companion object {
        /** SharedPreferences file shared by the chat host and the model persona. */
        const val PREFS="jipsooni-character"
        const val DEFAULT_NAME="집순이"
        const val NAME_MAX=12
        private val options=mapOf(
            "variant" to listOf("bear","cat","bunny"),
            "color" to listOf("butter","peach","strawberry","sky","matcha","grey","cocoa","snow"),
            "expr" to listOf("basic","smile","focus","surprise","sleepy","wink")
        )
        // Hangul syllables and compatibility jamo, Latin letters and digits; single spaces between words only.
        private const val NAME_WORD="[A-Za-z0-9ㄱ-ㆎ가-힣]+"
        private val namePattern=Regex("^$NAME_WORD(?: $NAME_WORD)*$")

        /** Trims and NFC-normalizes a name; null when empty, over 12 characters, or not Hangul, Latin, digits and single spaces. */
        fun normalizeName(raw:String):String? {
            val name=Normalizer.normalize(raw,Normalizer.Form.NFC).trim()
            if(name.isEmpty()||name.codePointCount(0,name.length)>NAME_MAX||!namePattern.matches(name))return null
            return name
        }

        fun accepts(field:String,value:String):Boolean =
            if(field=="name")normalizeName(value)!=null else options[field]?.contains(value)==true
        private val default=CharacterPreference("bear","butter","basic")

        fun parse(value:JsonObject):CharacterPreference? {
            if(value.keys!=options.keys&&value.keys!=options.keys+"name")return null
            fun text(key:String)= (value[key] as? JsonPrimitive)?.takeIf{it.isString}?.content.orEmpty()
            // An old value without a name, or an unreadable name, keeps the look and falls back to 집순이.
            val name=(value["name"] as? JsonPrimitive)?.takeIf{it.isString}?.content?.let(::normalizeName)?:DEFAULT_NAME
            val choice=CharacterPreference(text("variant"),text("color"),text("expr"),name)
            return choice.takeIf{accepts("variant",it.variant)&&accepts("color",it.color)&&accepts("expr",it.expr)}
        }

        fun load(prefs:SharedPreferences):CharacterPreference = parse(buildJsonObject {
            for(field in options.keys) put(field,prefs.getString(field,null))
            prefs.getString("name",null)?.let{put("name",it)}
        })?:default

        /** "<name>예요" or "<name>이에요" (final consonant) for the owner's name. */
        fun withCopula(name:String):String {
            val last=name.lastOrNull()?.code?:0
            val consonant=last in 0xAC00..0xD7A3&&(last-0xAC00)%28!=0
            return name+if(consonant)"이에요" else "예요"
        }

        /** The saved name for the model persona; 집순이 when none or unreadable. */
        fun savedName(context:android.content.Context):String =
            runCatching{load(context.getSharedPreferences(PREFS,android.content.Context.MODE_PRIVATE)).name}.getOrDefault(DEFAULT_NAME)
    }
}
