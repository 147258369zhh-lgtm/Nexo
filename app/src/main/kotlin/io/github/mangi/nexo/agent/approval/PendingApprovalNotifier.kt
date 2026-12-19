package io.github.mangi.nexo.agent.approval

import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.NexoNotificationPetBadge
import io.github.mangi.nexo.agent.runtime.PetNotificationPreferences

internal val PendingApprovalNotifier = PendingApprovalNotifications(
    smallIcon = R.drawable.ic_notification,
    largeBadge = { appContext, isRedLine ->
        if (PetNotificationPreferences.isEnabled()) {
            val mood = NexoNotificationPetBadge.moodForApproval(isRedLine)
            runCatching { NexoNotificationPetBadge.renderLargeBadge(appContext, mood) }
                .getOrNull()
        } else null
    },
)
