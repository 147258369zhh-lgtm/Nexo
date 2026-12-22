package io.github.mangi.nexo.application.conversation

import io.github.zhh_lgtm.nexo.voice.ChatAutoReadPolicy

internal val chatNarration = ChatAutoReadPolicy<AgentChatMessageUi, AgentMessageUi>(
    userMessage = { it is UserMessageUi },
    interrupted = { row ->
        row is SystemNoticeMessageUi && (row.code == SystemNoticeCode.Stopped ||
            row.code == SystemNoticeCode.RuntimeFailed || row.code == SystemNoticeCode.ApprovalWaiting ||
            row.code == SystemNoticeCode.Interrupted)
    },
    answer = { it as? AgentMessageUi },
    id = AgentMessageUi::id,
    streaming = AgentMessageUi::isStreaming,
    content = AgentMessageUi::content,
)
