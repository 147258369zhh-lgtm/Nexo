package io.github.mangi.nexo.agent.voice

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Process
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.voice.SpeechCrashGuard

internal class AndroidSpeechJournal(context: Context) : SpeechCrashGuard.Journal {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("nexo_local_speech_native_crash_guard", Context.MODE_PRIVATE)
    override val processName: String get() = Application.getProcessName()
    override val processId: Int get() = Process.myPid()
    override fun keys() = preferences.all.keys
    override fun read(key: String) = preferences.getString(key, null)
    override fun commit(key: String, value: String?) = preferences.edit().putString(key, value).commit()

    override fun hasNativeExit(processId: Int, processName: String, since: Long): Boolean = try {
        val manager = app.getSystemService(ActivityManager::class.java)
        manager.getHistoricalProcessExitReasons(app.packageName, processId, 24).any {
            it.timestamp >= since && (processName.isBlank() || it.processName == processName) &&
                it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
        }
    } catch (failure: Exception) {
        AndroidAgentLogger.warn("Speech exit history unavailable: ${failure.javaClass.simpleName}")
        false
    }
}

internal fun speechCrashGuard(context: Context) = SpeechCrashGuard(
    applicationVersion = "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}",
    journal = AndroidSpeechJournal(context),
)
