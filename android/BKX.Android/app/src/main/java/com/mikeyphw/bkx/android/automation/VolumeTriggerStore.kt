package com.mikeyphw.bkx.android.automation

import android.content.Context
import com.mikeyphw.bkx.android.core.files.VolumeAttachment
import com.mikeyphw.bkx.android.core.files.VolumeBackupBinding
import com.mikeyphw.bkx.android.core.files.VolumeBackupTrigger
import com.mikeyphw.bkx.android.core.files.VolumeTriggerPhase
import com.mikeyphw.bkx.android.core.files.VolumeTriggerRule
import org.json.JSONArray
import org.json.JSONObject

/** Process-wide serialized, app-private state. A failed durable write never authorizes dispatch. */
internal class VolumeTriggerStore(context: Context) {
    private val prefs = (context.applicationContext ?: context).getSharedPreferences("bkx_volume_triggers_v1", Context.MODE_PRIVATE)
    private data class Document(val next: Int, val rules: List<VolumeTriggerRule>)

    fun list(): List<VolumeTriggerRule> = synchronized(lock) { read().rules }
    fun enable(binding: VolumeBackupBinding, attachment: VolumeAttachment): VolumeTriggerRule = synchronized(lock) {
        val doc = read()
        check(doc.rules.none { it.binding.jobId == binding.jobId }) { "Disable the previous volume rule first." }
        check(doc.rules.size < VolumeBackupTrigger.MAX_RULES && doc.next in VolumeBackupTrigger.ID_RANGE) { "Volume trigger capacity reached." }
        val rule = VolumeBackupTrigger.enable(binding, doc.next, attachment)
        write(Document(doc.next + 1, doc.rules + rule))
        rule
    }
    fun disable(jobId: String): VolumeTriggerRule? = synchronized(lock) {
        val doc = read()
        val current = doc.rules.singleOrNull { it.binding.jobId == jobId } ?: return null
        write(doc.copy(rules = doc.rules - current))
        current
    }
    fun transition(id: Int, change: (VolumeTriggerRule) -> VolumeTriggerRule?): VolumeTriggerRule? = synchronized(lock) {
        val doc = read()
        val previous = doc.rules.singleOrNull { it.schedulerId == id } ?: return null
        val next = change(previous) ?: return null
        check(next.schedulerId == id && next.binding == previous.binding)
        if (previous != next) write(doc.copy(rules = doc.rules.map { if (it.schedulerId == id) next else it }))
        next
    }

    private fun read(): Document {
        check(!writeFailed) { "Volume trigger persistence is uncertain; restart and review." }
        val raw = prefs.getString("document", null) ?: return Document(VolumeBackupTrigger.ID_RANGE.first, emptyList())
        check(raw.length <= 256 * 1024)
        val data = JSONObject(raw)
        check(data.getInt("schema") == 1)
        val next = data.getInt("next")
        val entries = data.getJSONArray("rules")
        check(entries.length() <= VolumeBackupTrigger.MAX_RULES && next in VolumeBackupTrigger.ID_RANGE.first..(VolumeBackupTrigger.ID_RANGE.last + 1))
        val rules = (0 until entries.length()).map { index ->
            val item = entries.getJSONObject(index)
            val binding = VolumeBackupBinding(item.getString("job"), item.getLong("revision"), item.getString("fingerprint"), item.getString("uuid"))
            val attachment = item.optJSONObject("mount")?.let { VolumeAttachment(binding.uuid, it.getString("root"), it.getLong("id"), it.getLong("device"), it.getLong("inode")) }
            VolumeTriggerRule(binding, item.getInt("scheduler"), VolumeTriggerPhase.valueOf(item.getString("phase")), attachment,
                if (item.isNull("token")) null else item.getString("token"), item.getLong("issued"))
        }
        check(rules.distinctBy { it.binding.jobId }.size == rules.size && rules.distinctBy { it.schedulerId }.size == rules.size && rules.all { it.schedulerId < next })
        return Document(next, rules)
    }

    private fun write(doc: Document) {
        val rows = JSONArray()
        doc.rules.forEach { rule ->
            rows.put(JSONObject().put("job", rule.binding.jobId).put("revision", rule.binding.revision).put("fingerprint", rule.binding.fingerprint).put("uuid", rule.binding.uuid)
                .put("scheduler", rule.schedulerId).put("phase", rule.phase.name).put("token", rule.token ?: JSONObject.NULL).put("issued", rule.issuedElapsedMs)
                .put("mount", rule.attachment?.let { JSONObject().put("root", it.root).put("id", it.mountId).put("device", it.device).put("inode", it.inode) } ?: JSONObject.NULL))
        }
        if (!prefs.edit().putString("document", JSONObject().put("schema", 1).put("next", doc.next).put("rules", rows).toString()).commit()) {
            writeFailed = true
            error("Could not persist the volume trigger. No job was authorized.")
        }
    }

    companion object { private val lock = Any(); private var writeFailed = false }
}
