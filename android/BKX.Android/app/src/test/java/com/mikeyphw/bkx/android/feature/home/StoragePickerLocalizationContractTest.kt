package com.mikeyphw.bkx.android.feature.home

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.junit.Test

/** Resource contract; independent of Android resource compilation or device behavior. */
class StoragePickerLocalizationContractTest {
    private val app = generateSequence(File(".").canonicalFile) { it.parentFile }
        .map { File(it, "android/BKX.Android/app/src/main") }
        .first { File(it, "res/values/bkx_storage_picker.xml").isFile }
    private val placeholders = Regex("%\\d+\\$[a-zA-Z]|%[a-zA-Z]")
    private fun elements(file: File): Map<Pair<String, String>, Element> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val result = mutableMapOf<Pair<String, String>, Element>()
        for (i in 0 until root.childNodes.length) {
            val element = root.childNodes.item(i) as? Element ?: continue
            val key = element.tagName to element.getAttribute("name")
            check(key.second.isNotBlank() && result.put(key, element) == null) { "Duplicate/empty resource $key in $file" }
        }
        return result
    }
    private fun forms(e: Element): Map<String, String> = if (e.tagName != "plurals") mapOf("string" to e.textContent) else {
        val children = e.getElementsByTagName("item")
        (0 until children.length).associate { index ->
            val child = children.item(index) as Element
            child.getAttribute("quantity") to child.textContent
        }.also { check(it.size == children.length && "other" in it) }
    }
    @Test fun exactLocaleResourceAndFormatParity() {
        for (name in listOf("strings.xml", "bkx_product_copy.xml", "bkx_storage_picker.xml")) {
            val english = elements(File(app, "res/values/$name"))
            val portuguese = elements(File(app, "res/values-pt-rBR/$name"))
            check(english.keys == portuguese.keys) { "Locale resource mismatch: $name" }
            for ((key, source) in english) {
                val a = forms(source)
                val b = forms(portuguese.getValue(key))
                check(a.keys == b.keys) { "Plural mismatch: $key" }
                for ((form, text) in a) {
                    val translation = b.getValue(form)
                    check(translation.isNotBlank() && placeholders.findAll(text).map { it.value }.sorted().toList() ==
                        placeholders.findAll(translation).map { it.value }.sorted().toList()) { "Invalid localized format: $key/$form" }
                }
            }
        }
    }
    @Test fun everyPickerResourceReferenceHasMatchingTypeAndTranslation() {
        val resources = elements(File(app, "res/values/bkx_storage_picker.xml"))
        val refs = Regex("R\\.(string|plurals)\\.(bkx_picker_[a-z0-9_]+)")
        val used = File(app, "java").walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            refs.findAll(file.readText()).map { it.groupValues[1] to it.groupValues[2] }
        }.toSet()
        check(used == resources.keys) { "Missing=${used - resources.keys}; orphaned=${resources.keys - used}" }
    }
}
