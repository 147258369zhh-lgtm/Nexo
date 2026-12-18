package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationMessageOriginEntity

data class ConversationBranchDraft(
    val node: ConversationBranchEntity,
    val root: ConversationBranchEntity?,
    val origins: List<ConversationMessageOriginEntity>,
    val setup: io.github.mangi.nexo.data.db.ConversationBranchSetupEntity? = null,
)
