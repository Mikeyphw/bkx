package com.mikeyphw.bkx.android.core.files

import com.mikeyphw.bkx.android.core.backup.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

object ProviderDescriptorBehaviorCases {
    private val name = "bkx-provider-${"1".repeat(32)}"
    private val nonce = "01".repeat(32)

    fun offerValidationAndRedaction() {
        val offer = ProviderDescriptorOffer(name, nonce)
        check(offer.nonce().contentEquals(ByteArray(32) { 1 }))
        check(!offer.toString().contains(nonce) && !offer.toString().contains(name))
        for (bad in listOf("/tmp/socket", "@${name}", "bkx-provider-123", "bkx-provider-${"G".repeat(32)}")) {
            check(runCatching { ProviderDescriptorOffer(bad, nonce) }.isFailure)
        }
        for (bad in listOf("", "0".repeat(64), "gg".repeat(32), nonce + "00")) {
            check(runCatching { ProviderDescriptorOffer(name, bad) }.isFailure)
        }
    }

    fun exactHandshakeAndRefusal() {
        val offer = ProviderDescriptorOffer(name, nonce)
        val output = ByteArrayOutputStream()
        ProviderDescriptorProtocol.completeHandshake(offer, output, ByteArrayInputStream(byteArrayOf(1)))
        check(output.toByteArray().contentEquals(offer.nonce()))
        for (bad in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(2))) {
            check(runCatching { ProviderDescriptorProtocol.completeHandshake(offer, ByteArrayOutputStream(), ByteArrayInputStream(bad)) }.isFailure)
        }
    }

    fun directSelectionAndDraftBinding() {
        val ref = ProviderDocumentRef("1".repeat(32), "document.txt", 5L)
        for (bad in listOf("../document", "/document", "a\\b", " ", ".", "..")) {
            check(runCatching { ref.copy(name = bad) }.isFailure)
        }
        val uri = "content://documents/document/one"
        val selection = ProviderStreamSelection(ref, uri, null, Long.MAX_VALUE)
        check(!selection.toString().contains(uri))
        val source = BackupSourceSelection.streaming(selection)
        check(source.filesystemPath == null && source.engineEndpoint == null && source.providerBytes == 5L)
        check(source.storageEndpoint is StorageEndpoint.SafDocument)
        val draft = BackupPlanDraft(source = source, destination = BackupDestinationSelection("out", "Output", "/tmp/output"))
        check(draft.validationIssues().isEmpty())
        check(draft.copy(engine = BackupEngineKind.Restic, repositoryId = "repo").validationIssues().contains(BackupPlanIssue.ProviderStreamRequiresBakery))
        val changed = BackupSourceSelection.streaming(selection.copy(ref = ref.copy(id = "2".repeat(32))))
        check(draft.fingerprint() != draft.copy(source = changed).fingerprint())
        check(runCatching { source.copy(providerBytes = 6L) }.isFailure)
    }

    @JvmStatic fun main(args: Array<String>) {
        offerValidationAndRedaction(); exactHandshakeAndRefusal(); directSelectionAndDraftBinding()
        println("STG09 provider descriptor protocol: 3 groups PASS")
    }
}
