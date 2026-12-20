package io.github.mangi.nexo.agent.approval

import android.content.Context
import android.content.SharedPreferences

object ApprovalPreferenceStorage {
    @Volatile var open: (Context) -> SharedPreferences = {
        it.getSharedPreferences("nexo_execution_approval_v1", Context.MODE_PRIVATE)
    }
}
