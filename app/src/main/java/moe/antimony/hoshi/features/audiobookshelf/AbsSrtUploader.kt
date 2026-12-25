package moe.antimony.hoshi.features.audiobookshelf

import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.features.sasayaki.SasayakiSrt
import moe.antimony.hoshi.ui.UiText

/** Whether the current match can go to the server, and why not. */
internal data class AbsUploadCheck(
    val message: UiText,
    val allowed: Boolean,
    /** The server already has this file, so the user confirms first. */
    val replaces: String? = null,
    /** The check itself failed; tapping the button runs it again. */
    val failed: Boolean = false,
)

internal class AbsSrtUploader @Inject constructor(
    private val auth: AbsAuthRepository,
    private val books: AbsBooks,
    private val details: AbsItemDetailsStore,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    private class Prepared(val client: AbsClient, val item: AbsItemDetail, val path: AbsUploadPath.Components, val fileName: String)

    /** Null when the book isn't linked to a server item. */
    suspend fun check(root: File): AbsUploadCheck? {
        val link = link(root) ?: return null
        return try {
            val prepared = prepare(link)
            if (prepared.item.srtNamed(prepared.fileName) != null) {
                AbsUploadCheck(UiText.Resource(R.string.abs_upload_exists_format, prepared.fileName), true, prepared.fileName)
            } else {
                AbsUploadCheck(UiText.Resource(R.string.abs_upload_ready_format, prepared.fileName), true)
            }
        } catch (error: AbsException.Rule) {
            AbsUploadCheck(error.absMessage(), false)
        } catch (error: AbsException.NotSignedIn) {
            AbsUploadCheck(error.absMessage(), false)
        } catch (error: AbsException.SessionExpired) {
            AbsUploadCheck(error.absMessage(), false)
        } catch (error: AbsException) {
            AbsUploadCheck(error.absMessage(), allowed = true, failed = true)
        }
    }

    /** Uploads and says what became of the file. Everything is checked again right before. */
    suspend fun upload(root: File, match: SasayakiMatchData): UiText {
        val link = link(root) ?: throw AbsException.Rule(R.string.abs_upload_not_linked)
        val data = withContext(io) {
            try {
                SasayakiSrt.encode(match).toByteArray()
            } catch (_: IllegalArgumentException) {
                throw AbsException.Rule(R.string.abs_upload_no_subtitles)
            }
        }
        val prepared = prepare(link)
        val item = prepared.item
        prepared.client.upload(
            fields = AbsUploadPath.formFields(item.libraryId, item.folderId, prepared.path),
            fileName = prepared.fileName,
            mimeType = SasayakiSrt.mimeType,
            data = data,
        )
        details.invalidate(item.id)
        updateLink(root, link) {
            it.copy(
                libraryId = item.libraryId,
                folderId = item.folderId,
                relPath = item.relPath,
                srtUploadedAt = AbsLink.swiftDate(System.currentTimeMillis()),
            )
        }

        val pending = UiText.Resource(R.string.abs_upload_pending_scan)
        if (!auth.session.value.isAdmin) return pending
        val file = try {
            if (!prepared.client.scan(item.id)) return pending
            prepared.client.item(item.id).srtNamed(prepared.fileName)
        } catch (error: AbsException) {
            // The upload itself worked, so this must not read as a failed upload.
            return UiText.Joined(listOf(UiText.Resource(R.string.abs_upload_unconfirmed), error.absMessage()))
        } ?: return pending
        updateLink(root, link) { it.copy(srtIno = file.ino) }
        return UiText.Resource(R.string.abs_upload_listed)
    }

    private suspend fun prepare(link: AbsLink): Prepared {
        val client = auth.client()
        if (AbsServerUrl.normalize(link.serverURL) != AbsServerUrl.normalize(client.baseUrl.toString())) {
            throw AbsException.Rule(R.string.abs_error_other_server)
        }
        if (!auth.session.value.canUpload) throw AbsException.Rule(R.string.abs_error_upload_forbidden)
        val item = try {
            client.item(link.libraryItemId)
        } catch (error: AbsException.Http) {
            throw if (error.code == 404) AbsException.Rule(R.string.abs_upload_item_gone) else error
        }
        if (item.mediaType != "book") throw AbsException.Rule(R.string.abs_upload_not_book)
        return Prepared(
            client = client,
            item = item,
            path = AbsUploadPath.components(item.relPath, item.isFile),
            fileName = AbsEligibility.serverSrtName(item.title.orEmpty()),
        )
    }

    private suspend fun link(root: File): AbsLink? = withContext(io) { AbsLink.load(root) }

    /** Reads abs.json again, so a change made during the request isn't lost. */
    private suspend fun updateLink(root: File, fallback: AbsLink, change: (AbsLink) -> AbsLink) =
        books.saveLink(root, change(link(root) ?: fallback))
}
