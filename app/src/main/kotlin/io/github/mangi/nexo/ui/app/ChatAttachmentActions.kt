package io.github.mangi.nexo.ui.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.zhh_lgtm.nexo.ui.chat.ChatAttachmentIntake
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Resolves picker and share results for the conversation that requested them. */
internal class ChatAttachmentActions(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val attachmentIntake: ChatAttachmentIntake,
    private val currentSubject: () -> ConversationSubject,
    private val ensureAttachmentDraftLoaded: suspend (ConversationSubject) -> Unit,
    private val isDraftLoaded: (ConversationSubject) -> Boolean,
    private val readState: () -> AgentChatHomeUiState,
    private val writeState: (AgentChatHomeUiState, Boolean) -> Unit,
) {
    private val homeState: AgentChatHomeUiState get() = readState()

    private fun updateCurrentConversation(state: AgentChatHomeUiState, updateTimestamp: Boolean = true) =
        writeState(state, updateTimestamp)

    fun attachImage(uri: String) {
        val owner = attachmentIntake.capture()
        scope.launch(Dispatchers.IO) {
            try {
                val image = AgentImageCodec.fromReference(
                    context = appContext,
                    value = uri,
                    source = "user_attach",
                )
                if (image == null) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            appContext.getString(R.string.state_ui_unable_to_read_this_image_please_try_again_or_us_d94978),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    return@launch
                }
                val preview = AgentImageCodec.previewFromReference(appContext, image) ?: image
                val pending = PendingImageUi(
                    id = "img-${UUID.randomUUID()}",
                    // 后续发送使用首次读取后的稳定引用，不再依赖 ROM Photo Picker URI 的授权生命周期。
                    uri = image.reference,
                    dataUrl = preview.reference,
                    mimeType = image.mimeType,
                )
                withContext(Dispatchers.Main) {
                    if (!attachmentIntake.isCurrent(owner)) {
                        Toast.makeText(appContext, R.string.state_ui_conversation_switched_selected_path_not_added_5bf91e, Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    updateCurrentConversation(homeState.copy(pendingImages = homeState.pendingImages + pending))
                }
            } finally {
                val selectedUri = Uri.parse(uri)
                if (selectedUri.scheme == ContentResolver.SCHEME_CONTENT) {
                    runCatching {
                        appContext.contentResolver.releasePersistableUriPermission(
                            selectedUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
    }

    fun removePendingImage(id: String) {
        updateCurrentConversation(homeState.copy(pendingImages = homeState.pendingImages.filterNot { it.id == id }))
    }

    fun attachFiles(uris: List<String>) {
        if (uris.isEmpty()) return
        resolveAndAttachFileReferences {
            val gateway = AgentFileReferenceGateway(appContext, AndroidAgentLogger)
            uris.map { raw ->
                val parsed = Uri.parse(raw)
                when {
                    parsed.scheme == ContentResolver.SCHEME_FILE -> gateway.resolveAbsolutePath(
                        rawPath = parsed.path.orEmpty(),
                        expectedKind = AgentFileReferenceKind.File,
                    )
                    raw.startsWith('/') -> gateway.resolveAbsolutePath(
                        rawPath = raw,
                        expectedKind = AgentFileReferenceKind.File,
                    )
                    else -> gateway.resolveDocumentUri(
                        uri = parsed,
                        expectedKind = AgentFileReferenceKind.File,
                    )
                }
            }
        }
    }

    fun attachFolder(uri: String) {
        resolveAndAttachFileReferences {
            val gateway = AgentFileReferenceGateway(appContext, AndroidAgentLogger)
            listOf(
                gateway.resolveDocumentUri(
                    uri = Uri.parse(uri),
                    expectedKind = AgentFileReferenceKind.Directory,
                )
            )
        }
    }

    fun attachFilePath(path: String) {
        resolveAndAttachFileReferences {
            listOf(AgentFileReferenceGateway(AndroidAgentLogger).resolveAbsolutePath(path))
        }
    }

    fun removePendingFileReference(id: String) {
        updateCurrentConversation(
            homeState.copy(
                pendingFileReferences = homeState.pendingFileReferences.filterNot { it.id == id }
            )
        )
    }

    fun attachSharedUris(request: IncomingShareRequest) {
        if (request.uris.isEmpty()) return
        val owner = attachmentIntake.capture()
        scope.launch(Dispatchers.IO) {
            val gateway = AgentFileReferenceGateway(appContext, AndroidAgentLogger)
            val resolvedImages = mutableListOf<PendingImageUi>()
            val resolvedFileReferences = mutableListOf<AgentFileReference>()
            val failures = mutableListOf<AgentFileReferenceGateway.Error>()
            request.uris.forEach { rawUri ->
                val uri = Uri.parse(rawUri)
                if (isSharedImageCandidate(uri, request.mimeType, isSingleUri = request.uris.size == 1)) {
                    val image = AgentImageCodec.fromReference(
                        context = appContext,
                        value = rawUri,
                        source = "user_attach",
                    )
                    if (image != null) {
                        val preview = AgentImageCodec.previewFromReference(appContext, image) ?: image
                        resolvedImages += PendingImageUi(
                            id = "img-${UUID.randomUUID()}",
                            uri = image.reference,
                            dataUrl = preview.reference,
                            mimeType = image.mimeType,
                        )
                        return@forEach
                    }
                }
                when (val resolution = resolveSharedFileUri(gateway, uri)) {
                    is AgentFileReferenceGateway.Resolution.Success -> resolvedFileReferences += resolution.reference
                    is AgentFileReferenceGateway.Resolution.Failure -> failures += resolution.error
                }
            }
            withContext(Dispatchers.Main) {
                if (!attachmentIntake.isCurrent(owner)) {
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.state_ui_conversation_switched_selected_path_not_added_5bf91e),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@withContext
                }
                val batch = attachmentIntake.additions(ChatAttachmentIntake.Source.SHARE,
                    homeState.pendingFileReferences.mapTo(mutableSetOf()) { it.reference.absolutePath },
                    resolvedFileReferences, resolvedImages.size, failures.size) { it.absolutePath }
                val fileAdditions = batch.files
                    .map { reference ->
                        PendingFileReferenceUi(
                            id = "file-${UUID.randomUUID()}",
                            reference = reference,
                        )
                    }
                if (resolvedImages.isNotEmpty() || fileAdditions.isNotEmpty()) {
                    updateCurrentConversation(
                        homeState.copy(
                            pendingImages = homeState.pendingImages + resolvedImages,
                            pendingFileReferences = homeState.pendingFileReferences + fileAdditions,
                        ),
                        updateTimestamp = false,
                    )
                }
                val message = attachmentNotice(batch, failures)
                if (message != null) {
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun isSharedImageCandidate(
        uri: Uri,
        intentMimeType: String?,
        isSingleUri: Boolean,
    ): Boolean {
        val resolverType = if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
        } else {
            null
        }
        if (resolverType != null && resolverType != "*/*" && resolverType != "application/octet-stream") {
            return resolverType.startsWith("image/", ignoreCase = true)
        }
        val path = uri.lastPathSegment ?: uri.path.orEmpty()
        val extension = path.substringAfterLast('.', "").lowercase()
        if (extension in SHARED_IMAGE_EXTENSIONS) return true
        // Support multi-image shares (ACTION_SEND_MULTIPLE) when the sender specifies image/* MIME
        // even if the individual content URI omits an extension or returns octet-stream.
        return intentMimeType?.startsWith("image/", ignoreCase = true) == true && (isSingleUri || resolverType == null || resolverType == "application/octet-stream")
    }

    private fun resolveSharedFileUri(
        gateway: AgentFileReferenceGateway,
        uri: Uri,
    ): AgentFileReferenceGateway.Resolution = when (uri.scheme) {
        ContentResolver.SCHEME_FILE -> gateway.resolveAbsolutePath(
            rawPath = uri.path.orEmpty(),
            expectedKind = AgentFileReferenceKind.File,
        )
        else -> gateway.resolveDocumentUri(
            uri = uri,
            expectedKind = AgentFileReferenceKind.File,
        )
    }

    private fun resolveAndAttachFileReferences(
        resolver: () -> List<AgentFileReferenceGateway.Resolution>,
    ) {
        val owner = attachmentIntake.capture()
        val subject = currentSubject()
        scope.launch(Dispatchers.IO) {
            ensureAttachmentDraftLoaded(subject)
            if (withContext(Dispatchers.Main.immediate) { !isDraftLoaded(subject) || !attachmentIntake.isCurrent(owner) }) return@launch
            val resolutions = resolver()
            val references = resolutions.mapNotNull { resolution ->
                (resolution as? AgentFileReferenceGateway.Resolution.Success)?.reference
            }
            val failures = resolutions.mapNotNull { resolution ->
                (resolution as? AgentFileReferenceGateway.Resolution.Failure)?.error
            }
            withContext(Dispatchers.Main) {
                if (!attachmentIntake.isCurrent(owner)) {
                    Toast.makeText(appContext, appContext.getString(R.string.state_ui_conversation_switched_selected_path_not_added_5bf91e), Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val batch = attachmentIntake.additions(ChatAttachmentIntake.Source.PICKER,
                    homeState.pendingFileReferences.mapTo(mutableSetOf()) { it.reference.absolutePath },
                    references, 0, failures.size) { it.absolutePath }
                val additions = batch.files
                    .map { reference ->
                        PendingFileReferenceUi(
                            id = "file-${UUID.randomUUID()}",
                            reference = reference,
                        )
                    }
                if (additions.isNotEmpty()) {
                    updateCurrentConversation(
                        homeState.copy(
                            pendingFileReferences = homeState.pendingFileReferences + additions
                        )
                    )
                }
                val message = attachmentNotice(batch, failures)
                if (message != null) {
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun attachmentNotice(batch: ChatAttachmentIntake.Additions<*>, failures: List<AgentFileReferenceGateway.Error>): String? =
        when (batch.notice) {
            ChatAttachmentIntake.Notice.NONE -> null
            ChatAttachmentIntake.Notice.SINGLE_FAILURE -> failures.single().userMessage
            ChatAttachmentIntake.Notice.PARTIAL_FAILURE -> appContext.resources.getQuantityString(
                R.plurals.file_references_added_with_failures, failures.size, batch.addedCount, failures.size)
            ChatAttachmentIntake.Notice.ALREADY_ADDED -> appContext.getString(R.string.state_ui_the_selected_path_has_been_added_42b432)
        }

    private val AgentFileReferenceGateway.Error.userMessage: String
        get() = when (this) {
            AgentFileReferenceGateway.Error.UnsupportedDocumentProvider ->
                appContext.getString(R.string.capability_import_denied)
            AgentFileReferenceGateway.Error.InvalidPath -> appContext.getString(R.string.state_ui_please_enter_a_valid_absolute_path_6afeb4)
            AgentFileReferenceGateway.Error.PathNotFound -> appContext.getString(R.string.state_ui_the_path_does_not_exist_or_is_no_longer_accessib_a9776e)
            AgentFileReferenceGateway.Error.UnsupportedFileType -> appContext.getString(R.string.state_ui_only_supports_normal_files_and_folders_4adea0)
            AgentFileReferenceGateway.Error.TypeMismatch -> appContext.getString(R.string.state_ui_the_selected_project_type_does_not_match_3a5c49)
            AgentFileReferenceGateway.Error.RootUnavailable -> appContext.getString(R.string.state_ui_root_is_not_available_and_the_path_cannot_be_ver_fc4c81)
            AgentFileReferenceGateway.Error.AccessDenied -> appContext.getString(R.string.capability_import_denied)
            AgentFileReferenceGateway.Error.ImportFailed -> appContext.getString(R.string.capability_import_failed)
            AgentFileReferenceGateway.Error.ImportTooLarge -> appContext.getString(
                R.string.capability_import_too_large,
                io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current().fileAttachmentMaxMb,
            )
            AgentFileReferenceGateway.Error.ValidationTimedOut -> appContext.getString(R.string.state_ui_path_verification_timed_out_please_try_again_703687)
        }

    private companion object {
        private val SHARED_IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
        )
    }
}
