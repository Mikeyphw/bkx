package com.mikeyphw.bkx.android.embedded

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/** Only an absent overrides field or an empty array is accepted.
 * Use explicit map entries to avoid Android Lint misresolving an indexed JSON
 * lookup as the API-26 named-regex-group extension (Matcher.start(String)).
 */
internal fun permitsSavedStorageOverrides(payload: Map<String, JsonElement>): Boolean {
    val overrides = payload.entries.firstOrNull { it.key == "overrides" }?.value
    return overrides == null || (overrides is JsonArray && overrides.isEmpty())
}
