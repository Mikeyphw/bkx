package com.mikeyphw.bkx.android.files

import android.content.ContentResolver
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.mikeyphw.bkx.android.core.files.ProviderDescriptorOffer
import com.mikeyphw.bkx.android.core.files.ProviderDescriptorProtocol

/**
 * Direct read-only descriptor handoff to the app-owned Go process. The caller
 * owns the short-lived Go offer and may select the existing bounded staging
 * route only for Unsupported; permission, cancellation, transport, size and
 * authentication errors must not silently switch routes.
 *
 * Do not call on the UI thread. The offer is not valid for a root engine or a
 * later process session. URI grants continue to be governed by the picker.
 */
internal class AndroidProviderDescriptorSender(private val resolver: ContentResolver) {
    sealed interface Result {
        data class Transferred(val size: Long) : Result
        data object Unsupported : Result
    }

    fun sendDocument(uri: Uri, offer: ProviderDescriptorOffer, maxBytes: Long, cancellation: CancellationSignal): Result {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
        require(maxBytes >= 0)
        cancellation.throwIfCanceled()
        check(resolver.getType(uri) != DocumentsContract.Document.MIME_TYPE_DIR) { "Choose a document, not a directory." }
        val descriptor = resolver.openFileDescriptor(uri, "r", cancellation)
            ?: error("Provider did not expose a readable descriptor.")
        descriptor.use { pfd ->
            val fd = pfd.fileDescriptor
            val info = Os.fstat(fd)
            if (!OsConstants.S_ISREG(info.st_mode) || info.st_size < 0) return Result.Unsupported
            try {
                Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.ESPIPE || error.errno == OsConstants.EINVAL) return Result.Unsupported
                throw error
            }
            check(info.st_size <= maxBytes) { "Provider document exceeds the remaining read budget." }
            cancellation.throwIfCanceled()
            LocalSocket().use { socket ->
                cancellation.setOnCancelListener { runCatching { socket.close() } }
                try {
                    cancellation.throwIfCanceled()
                    socket.connect(LocalSocketAddress(offer.socketName, LocalSocketAddress.Namespace.ABSTRACT))
                    socket.soTimeout = ProviderDescriptorProtocol.HANDSHAKE_TIMEOUT_MS
                    check(socket.peerCredentials.uid == Process.myUid()) { "Provider descriptor peer UID mismatch." }
                    val output = socket.outputStream
                    socket.setFileDescriptorsForSend(arrayOf(fd))
                    try {
                        output.write(ProviderDescriptorProtocol.VERSION)
                    } finally {
                        socket.setFileDescriptorsForSend(null)
                    }
                    ProviderDescriptorProtocol.completeHandshake(offer, output, socket.inputStream)
                    cancellation.throwIfCanceled()
                } finally {
                    cancellation.setOnCancelListener(null)
                }
            }
            return Result.Transferred(info.st_size)
        }
    }
}
