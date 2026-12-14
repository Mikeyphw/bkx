package com.mikeyphw.bkx.android.core.files

import kotlinx.serialization.json.*

fun ProviderDocumentRef.payload(): JsonObject = buildJsonObject { put("id", id); put("name", name); put("size", size) }
private fun parseProviderDocument(value: JsonElement): ProviderDocumentRef {
    val obj = value.jsonObject
    require(obj.keys == setOf("id", "name", "size"))
    require(obj.getValue("id").jsonPrimitive.isString && obj.getValue("name").jsonPrimitive.isString && !obj.getValue("size").jsonPrimitive.isString)
    return ProviderDocumentRef(obj.getValue("id").jsonPrimitive.content, obj.getValue("name").jsonPrimitive.content, obj.getValue("size").jsonPrimitive.long)
}
/** Only typed operation operands participate in the descriptor route. */
fun providerDocumentRefs(operation: String, payload: JsonObject): List<ProviderDocumentRef> {
    val operands = when (operation) {
        "backup.plan", "backup.create", "backup.snapshot" -> listOfNotNull(payload["source"]) + ((payload["sources"] as? JsonArray)?.toList().orEmpty())
        "archive.info", "archive.browse", "archive.verify", "restore.preview", "restore.extract" -> listOfNotNull(payload["archive"])
        else -> emptyList()
    }
    val refs = operands.mapNotNull { (it as? JsonObject)?.get("provider_document")?.let(::parseProviderDocument) }
    require(refs.isEmpty() || operation in setOf("backup.plan", "backup.create", "archive.info", "archive.browse", "archive.verify")) { "This operation requires staged provider content." }
    require(refs.size <= 128 && refs.distinctBy { it.id }.size == refs.size && refs.sumOf { it.size } <= MAX_PROVIDER_STAGED_BYTES)
    return refs
}
