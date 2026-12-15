package com.mikeyphw.bkx.android.core.files

/** Pinned Unicode 15 scalar comparison. Display only: never rewrite path identities. */
object DirectoryText {
    fun valid(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (Character.isHighSurrogate(c)) {
                if (i == s.length || !Character.isLowSurrogate(s[i++])) return false
            } else if (Character.isLowSurrogate(c)) return false
        }
        return true
    }
    private fun mapped(r: Int): Int {
        val table = DirectoryTextTables.foldTable
        var lo = 0; var hi = table.size / 2
        while (lo < hi) { val m = (lo + hi) / 2; if (table[2*m] < r) lo = m+1 else hi = m }
        return if (lo < table.size/2 && table[2*lo] == r) table[2*lo+1] else r
    }
    private fun inRanges(r: Int, table: IntArray): Boolean {
        var lo = 0; var hi = table.size/2
        while (lo < hi) { val m = (lo+hi)/2; if (table[2*m+1] < r) lo = m+1 else hi = m }
        return lo < table.size/2 && table[2*lo] <= r
    }
    fun fold(s: String): String = buildString(s.length) {
        var i=0; while (i<s.length) { val cp=s.codePointAt(i); appendCodePoint(mapped(cp)); i+=Character.charCount(cp) }
    }
    fun trim(s: String): String = s.trim { inRanges(it.code, DirectoryTextTables.spaceTable) }
    fun alnum(s: String): Boolean {
        var i=0; while (i<s.length) { val cp=s.codePointAt(i); if (!inRanges(cp,DirectoryTextTables.alnumTable) && cp != 95 && cp != 45) return false; i+=Character.charCount(cp) }; return true
    }
    /** UTF-8 lexicographic order for valid scalars, unlike JVM UTF-16 ordering. */
    fun compare(a: String, b: String): Int {
        var i=0; var j=0
        while (i<a.length && j<b.length) { val x=a.codePointAt(i); val y=b.codePointAt(j); if(x!=y) return x.compareTo(y);i+=Character.charCount(x);j+=Character.charCount(y) }
        return (a.length-i).compareTo(b.length-j)
    }
}
