package com.mikeyphw.bkx.android.core.files

import org.junit.Test
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.file.Files

class DirectoryTextTest {
    @Test fun allUnicodeScalarDisplayPolicyFingerprint() {
        val hash=MessageDigest.getInstance("SHA-256"); val b=ByteBuffer.allocate(6)
        for(cp in 0..0x10ffff) {
            if(cp in 0xd800..0xdfff) continue
            val s=String(Character.toChars(cp)); val folded=DirectoryText.fold(s)
            check(folded.codePointCount(0,folded.length)==1)
            b.clear();b.putInt(folded.codePointAt(0));b.put(if(DirectoryText.alnum(s)) 1.toByte() else 0.toByte());b.put(if(DirectoryText.trim(s).isEmpty()) 1.toByte() else 0.toByte())
            hash.update(b.array())
        }
        val expected="2307c40f243013e68b77abe40406272ddcf543ecf315b736c8eebacf5e2305e5"
        check(hash.digest().joinToString(""){"%02x".format(it.toInt() and 255)}==expected)
    }
    @Test fun legacyIndexSharesGoExceptionalUnicodeOrderingAndLiteralMatching() {
        val names=listOf("𐀀","\ue000","ς","Σ","σ","İ","ı","I","K","K","k","𐐨","𐐀")
        val expected=listOf("I","İ","ı","K","k","K","Σ","ς","σ","\ue000","𐀀","𐐀","𐐨")
        val criteria=DirectoryProjectionCriteria("","All","Name",false,false,emptySet(),null,null,null,null)
        val directory=Files.createTempDirectory("bkx-unicode-legacy").toFile()
        try { LegacyDirectoryProjection(directory,criteria).use { index ->
            names.chunked(3).forEach{group->index.append(group.map{FilesystemBrowserEntry("/legacy/$it",it,FilesystemEntryKind.File)}){}}
            check(index.finish{}.entries.map{it.name}==expected)
        } }finally{directory.deleteRecursively()}
        for((name,query) in listOf("İ" to "ı","Σ" to "ς","K" to "k","ẞ" to "ß","𐐀" to "𐐨","Ა" to "ა")){
            check(criteria.copy(query=query).matches(FilesystemBrowserEntry("/legacy/$name",name,FilesystemEntryKind.File)))
        }
        check(criteria.copy(query="\ud800").wire()==null)
        check(criteria.copy(query="\u00a0𐐀\u0085").wire()?.contains("𐐀")==true)
        check(criteria.copy(extensions=setOf("𐐀")).matches(FilesystemBrowserEntry("/legacy/a.𐐨","a.𐐨",FilesystemEntryKind.File)))
    }
}
