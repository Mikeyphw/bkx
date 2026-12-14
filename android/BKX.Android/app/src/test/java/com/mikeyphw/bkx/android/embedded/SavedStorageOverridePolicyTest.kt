package com.mikeyphw.bkx.android.embedded

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class SavedStorageOverridePolicyTest {
    @Test fun acceptsOnlyMissingOrEmptyOverrides() {
        check(permitsSavedStorageOverrides(JsonObject(emptyMap())))
        check(permitsSavedStorageOverrides(JsonObject(mapOf("overrides" to JsonArray(emptyList())))))
        check(permitsSavedStorageOverrides(JsonObject(mapOf("unrelated" to JsonPrimitive("value")))))
        val rejected = listOf<JsonElement>(
            JsonNull, JsonPrimitive(""), JsonPrimitive(false), JsonPrimitive(0),
            JsonObject(emptyMap()), JsonArray(listOf(JsonPrimitive("source"))),
            JsonArray(listOf(JsonNull)),
        )
        rejected.forEach { value ->
            check(!permitsSavedStorageOverrides(JsonObject(mapOf("overrides" to value))))
        }
    }
}
