package com.user.localagent.compute

import com.user.localagent.core.PcComputeContract
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun PcConnection.samePair(other:PcConnection)=serverId==other.serverId&&
    certificateSha256==other.certificateSha256&&token==other.token

internal fun verifiedPcHealthRoute(current:PcConnection?,currentRevision:Long,probed:PcConnection,
    expectedRevision:Long,body:JsonObject,requireComputeOwner:Boolean):PcConnection? {
    if(current==null||currentRevision!=expectedRevision||!current.samePair(probed))return null
    if(body["service"]!=JsonPrimitive("ZipHapCompute")||body["serverId"]!=JsonPrimitive(probed.serverId)||
        (requireComputeOwner&&body["compute_owner_binding"]!=JsonPrimitive(1)))return null
    val overlay=(body["overlayEndpoint"] as? JsonPrimitive)?.takeIf {it.isString}?.contentOrNull
        ?.takeIf {runCatching {PcComputeContract.endpoint(it)}.isSuccess}
    return current.copy(endpoint=probed.endpoint,overlayEndpoint=overlay?:current.overlayEndpoint)
}

/** Route changes do not grant access to another PC or replay a computation. */
internal fun originalPcRoutes(original:PcConnection,saved:PcConnection?,failedEndpoint:String):List<PcConnection> {
    val same=saved?.takeIf{original.samePair(it)}
    return listOfNotNull(same?.endpoint,original.endpoint,same?.overlayEndpoint,original.overlayEndpoint)
        .distinct().filter{it!=failedEndpoint}.map{original.copy(endpoint=it)}
}

internal suspend fun findOriginalPcRoute(original:PcConnection,saved:PcConnection?,failedEndpoint:String,
    probe:suspend(PcConnection)->Boolean):PcConnection? {
    for(candidate in originalPcRoutes(original,saved,failedEndpoint)) {
        currentCoroutineContext().ensureActive()
        val reached=try{probe(candidate)}catch(_:IOException){false}
        currentCoroutineContext().ensureActive()
        if(reached)return candidate
    }
    return null
}
