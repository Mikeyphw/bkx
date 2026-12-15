package com.mikeyphw.bkx.android.core.files

import java.io.Closeable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.io.IOException
import java.util.PriorityQueue

/** Request-owned, anonymous, bounded external merge index for v0/v1 engines.
 * Only admitted rows may enter it; the caller must validate every original page
 * and maintain the raw duplicate ledger before filtering. Not an atomic filesystem
 * snapshot: old engines can re-enumerate between pages. No authority is persisted. */
class LegacyDirectoryProjection(private val directory: File, val criteria: DirectoryProjectionCriteria, private val clock: () -> Long = System::nanoTime) : Closeable {
    companion object {
        private const val MAX_BYTES = 128L * 1024 * 1024
        private const val MAX_RECORD_BYTES = 64 * 1024
        private const val FAN_IN = 16
        private const val PAGE_TEXT_CHARS = 128 * 1024
    }
    data class Page(val entries: List<FilesystemBrowserEntry>, val total: Int, val next: Int?)
    private data class Row(val entry: FilesystemBrowserEntry, val ordinal: Int)
    private data class Run(val start: Long, val end: Long)
    private data class Cursor(var position: Long, val end: Long, var row: Row)
    private val order = Comparator<Row> { a,b -> criteria.compare(a.entry,b.entry).takeIf { it != 0 } ?: a.ordinal.compareTo(b.ordinal) }
    private fun anonymous(): RandomAccessFile {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create private directory projection storage.")
        val file = File.createTempFile("bkx-directory-index-", ".tmp", directory)
        var handle: RandomAccessFile? = null
        try {
            handle = RandomAccessFile(file, "rw")
            if (!file.delete()) throw IOException("Cannot unlink private directory index.")
            return handle
        } catch (e: Exception) { handle?.close(); file.delete(); throw e }
    }
    private var data = anonymous()
    private var runs = mutableListOf<Run>()
    private var count = 0
    private var identities = LegacyProjectionIdentities()
    private var ordinal = 0
    private var finished = false
    private var createdNanos = 0L
    private var accessedNanos = 0L
    private var closed = false
    private var offsets = LongArray(0)
    private fun putString(file: DataOutputStream, value: String) {
        require(DirectoryText.valid(value)) { "Invalid directory Unicode" }
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_RECORD_BYTES) { "Directory record exceeds capacity" }
        file.writeInt(bytes.size); file.write(bytes)
    }
    private fun getString(file: DataInputStream): String {
        val size = file.readInt(); require(size in 0..MAX_RECORD_BYTES)
        return ByteArray(size).also { file.readFully(it) }.toString(Charsets.UTF_8)
    }
    private fun putLong(file: DataOutputStream, value: Long?) { file.writeBoolean(value != null); if (value != null) file.writeLong(value) }
    private fun getLong(file: DataInputStream): Long? = if (file.readBoolean()) file.readLong() else null
    private fun write(file: RandomAccessFile, row: Row) {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            putString(out, row.entry.path); putString(out,row.entry.name); out.writeInt(row.entry.kind.ordinal)
            putLong(out,row.entry.sizeBytes); putLong(out,row.entry.modifiedAtEpochMillis); out.writeInt(row.ordinal)
        }
        val bytes=buffer.toByteArray()
        if (bytes.size > MAX_RECORD_BYTES || file.filePointer + 4L + bytes.size > MAX_BYTES) throw IOException("Directory index exceeds bounded capacity.")
        file.writeInt(bytes.size); file.write(bytes)
    }
    private fun recordLength(file: RandomAccessFile): Int = file.readInt().also {
        require(it in 1..MAX_RECORD_BYTES && file.filePointer + it <= file.length())
    }
    private fun read(file: RandomAccessFile): Row {
        val bytes=ByteArray(recordLength(file)); file.readFully(bytes)
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            Row(FilesystemBrowserEntry(getString(input), getString(input), FilesystemEntryKind.entries[input.readInt()],
                getLong(input), getLong(input)), input.readInt()).also { check(input.available()==0) }
        }
    }
    @Synchronized fun append(entries: List<FilesystemBrowserEntry>, identityRows: List<FilesystemBrowserEntry> = entries, checkActive: () -> Unit) {
        check(!finished && !closed)
        require(identityRows.size <= FilesystemPaginationPolicy.PAGE_SIZE && entries.size <= identityRows.size && ordinal <= FilesystemPaginationPolicy.MAX_INDEXED_ENTRIES - entries.size)
        identities.append(identityRows,checkActive)
        val rows = entries.mapNotNull { entry ->
            checkActive(); val n=ordinal++; if (criteria.matches(entry)) Row(entry,n) else null
        }.sortedWith { a,b -> checkActive(); order.compare(a,b) }
        if (rows.isEmpty()) return
        data.seek(data.length()); val start = data.filePointer
        for(row in rows) { checkActive(); write(data,row) }
        runs.add(Run(start,data.filePointer)); count+=rows.size
    }
    private fun merge(input: RandomAccessFile, output: RandomAccessFile, group: List<Run>, checkActive: () -> Unit): Run {
        val heap = PriorityQueue<Cursor> { a,b -> order.compare(a.row,b.row) }
        for (run in group) {
            checkActive(); input.seek(run.start); val row=read(input); heap.add(Cursor(input.filePointer,run.end,row))
        }
        val start=output.filePointer
        while(heap.isNotEmpty()) {
            checkActive(); val cursor=heap.remove(); write(output,cursor.row)
            if(cursor.position<cursor.end) { input.seek(cursor.position); cursor.row=read(input); cursor.position=input.filePointer; check(cursor.position<=cursor.end); heap.add(cursor) }
        }
        return Run(start,output.filePointer)
    }
    @Synchronized fun finish(checkActive: () -> Unit): Page {
        check(!closed && !finished)
        while(runs.size>1) {
            checkActive(); val output=anonymous()
            try {
                val merged=runs.chunked(FAN_IN).map { merge(data,output,it,checkActive) }.toMutableList()
                data.close(); data=output; runs=merged
            } catch(e: Throwable) { output.close(); throw e }
        }
        data.seek(0); offsets=LongArray(count)
        for(i in 0 until count) { checkActive(); offsets[i]=data.filePointer; val length=recordLength(data); data.seek(data.filePointer+length) }
        check(data.filePointer==data.length()); checkActive(); finished=true; createdNanos=clock(); accessedNanos=createdNanos; identities=LegacyProjectionIdentities()
        return page(0,checkActive)
    }
    @Synchronized fun page(offset: Int, checkActive: () -> Unit): Page {
        check(finished && !closed)
        val now=clock()
        check(now-accessedNanos < 300_000_000_000L && now-createdNanos < 7_200_000_000_000L) { "Directory projection expired" }
        require(offset in 0..count && (offset<count || offset==0))
        val rows=ArrayList<FilesystemBrowserEntry>(); var chars=0L
        for(i in offset until minOf(count,offset+FilesystemPaginationPolicy.PAGE_SIZE)) {
            checkActive(); data.seek(offsets[i]); val entry=read(data).entry
            val next=chars+entry.path.length+entry.name.length
            if(rows.isNotEmpty() && next>PAGE_TEXT_CHARS) break
            rows.add(entry); chars=next
        }
        checkActive(); accessedNanos=clock(); return Page(rows,count,(offset+rows.size).takeIf { it<count })
    }
    @Synchronized override fun close() { if(!closed) { closed=true; data.close(); offsets=LongArray(0); runs.clear(); identities=LegacyProjectionIdentities() } }
}

/** Bounded capture-owned digest table: amortized constant-time insertion, not a
 * repeated copy of the entire accumulated legacy ledger for every raw page.
 * Collisions fail closed; this comparison never grants storage access. */
private class LegacyProjectionIdentities {
    private var words = LongArray(2048)
    private var used = BooleanArray(1024)
    private var count = 0
    private fun slot(a: Long, b: Long): Int = ((a xor (a ushr 32) xor b xor (b ushr 32)).toInt()) and (used.size-1)
    private fun insert(a: Long,b: Long): Boolean {
        var i=slot(a,b)
        while(used[i]) {
            if(words[2*i]==a && words[2*i+1]==b) return false
            i=(i+1) and (used.size-1)
        }
        used[i]=true; words[2*i]=a; words[2*i+1]=b; return true
    }
    private fun grow(checkActive: () -> Unit) {
        check(used.size < (1 shl 20))
        val oldWords=words; val oldUsed=used
        used=BooleanArray(oldUsed.size*2); words=LongArray(used.size*2)
        for(i in oldUsed.indices) { if(i%256==0) checkActive(); if(oldUsed[i]) check(insert(oldWords[2*i],oldWords[2*i+1])) }
    }
    fun append(rows: List<FilesystemBrowserEntry>, checkActive: () -> Unit) {
        require(rows.size <= FilesystemPaginationPolicy.MAX_INDEXED_ENTRIES-count)
        val sha=java.security.MessageDigest.getInstance("SHA-256")
        for(row in rows) {
            checkActive(); require(DirectoryText.valid(row.path) && DirectoryText.valid(row.name))
            if(count>=used.size/2) grow(checkActive)
            val digest=java.nio.ByteBuffer.wrap(sha.digest(StoragePathIdentity.key(row.path).toByteArray(Charsets.UTF_8)))
            require(insert(digest.long,digest.long)) { "Duplicate directory identity" }; count++
        }
    }
}
