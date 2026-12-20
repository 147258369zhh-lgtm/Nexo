package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.agent.voice.SpeechSettingsEditor.Readiness
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.SpeechConnectionSource
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSettingsEditorTest {
    private val resolver = SpeechCredentialResolver { emptyList() }

    private fun editor(
        read: suspend () -> SpeechSettings = { error("unexpected settings read") },
        credentials: suspend () -> SpeechCredentials = { error("unexpected credentials read") },
        write: suspend (Map<SpeechCredentialField, String>) -> Unit = { error("unexpected credential change") },
        save: suspend (SpeechSettings) -> Unit = { error("unexpected settings change") },
        recognition: suspend (SpeechSettings) -> Unit = { error("unexpected recognition check") },
    ) = SpeechSettingsEditor(
        loadSettings = read,
        loadCredentials = credentials,
        updateCredentials = write,
        saveSettings = save,
        resolver = resolver,
        resolveCredentials = { settings, stored, synthesis -> resolver.resolve(settings, stored, synthesis) },
        checkRecognitionProfile = recognition,
    )

    @Test fun validationPrecedesWritesAndSharedSecretsAreNeverCopied() = runBlocking {
        val events = mutableListOf<String>()
        val editor = editor(
            write = {
                assertEquals(mapOf(SpeechCredentialField.QWEN_ASR to "recognition"), it)
                events += "credentials"
            },
            save = { events += "settings" },
        )
        val stored = editor.changeCredential(SpeechCredentials(), SpeechCredentialField.QWEN_ASR, "recognition")
        val settings = SpeechSettings(tts = TtsProvider.QWEN)
        val invalid = runCatching { editor.prepareSave(settings, stored, true)() }.exceptionOrNull()
        assertTrue(invalid is SpeechFailure)
        assertTrue(events.isEmpty())
        assertTrue(editor.hasCredentialChanges)
        val shared = settings.copy(ttsConnectionSource = SpeechConnectionSource.RECOGNITION)
        editor.prepareSave(shared, stored, true)()
        assertEquals(listOf("credentials", "settings"), events)
        assertFalse(editor.hasCredentialChanges)
        assertEquals("", stored.qwenTts)
    }

    @Test fun failedCredentialWriteRemainsPendingButSettingsRetryDoesNotReplayPersistedSecrets() = runBlocking {
        var writes = 0
        var saves = 0
        val editor = editor(
            write = { if (++writes == 1) error("write failed") },
            save = { if (++saves == 1) error("save failed") },
        )
        val credentials = editor.changeCredential(SpeechCredentials(), SpeechCredentialField.OSS_KEY_ID, "draft")
        suspend fun save() = editor.prepareSave(SpeechSettings(), credentials, null)()
        assertEquals("write failed", runCatching { save() }.exceptionOrNull()?.message)
        assertTrue(editor.hasCredentialChanges)
        assertEquals(0, saves)
        assertEquals("save failed", runCatching { save() }.exceptionOrNull()?.message)
        assertFalse(editor.hasCredentialChanges)
        save()
        assertEquals(2, writes)
        assertEquals(2, saves)
    }

    @Test fun earlierSnapshotCannotClearANewerEdit() = runBlocking {
        val writes = mutableListOf<Map<SpeechCredentialField, String>>()
        val editor = editor(write = { writes += it }, save = {})
        val field = SpeechCredentialField.OSS_KEY_ID
        val first = editor.changeCredential(SpeechCredentials(), field, "before")
        val save = editor.prepareSave(SpeechSettings(), first, true)
        val second = editor.changeCredential(first, field, "after")
        save()
        assertTrue(editor.hasCredentialChanges)
        editor.prepareSave(SpeechSettings(), second, true)()
        assertEquals(listOf(mapOf(field to "before"), mapOf(field to "after")), writes)
        assertFalse(editor.hasCredentialChanges)
    }

    @Test fun readinessSkipsDisabledChecksUsesRecognitionProfileAndRethrowsCancellation() = runBlocking {
        val settings = SpeechSettings()
        var checks = 0
        val editor = editor(
            recognition = { if (++checks == 2) throw CancellationException("cancelled") },
            credentials = { SpeechCredentials() },
        )
        assertSame(Readiness.Disabled, editor.readiness(settings, true))
        assertSame(Readiness.Disabled, editor.readiness(settings.copy(recognitionEnabled = false), false))
        assertSame(Readiness.Ready, editor.readiness(settings, false))
        assertTrue(runCatching { editor.readiness(settings, false) }.exceptionOrNull() is CancellationException)
        val result = editor.readiness(settings.copy(tts = TtsProvider.QWEN), true)
        assertEquals(SpeechErrorCode.CONFIGURATION, (result as Readiness.Failed).error.code)
    }

    @Test fun pageUpdatesReadTheLatestSettingsInsideTheLock() = runBlocking {
        var settings = SpeechSettings()
        var reads = 0
        val allowSave = CompletableDeferred<Unit>()
        val editor = editor(
            read = {
                reads++
                settings
            },
            save = {
                allowSave.await()
                settings = it
            },
        )
        val first = launch(start = CoroutineStart.UNDISPATCHED) { editor.update { it.copy(autoSpeak = true) } }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { editor.update { it.copy(chatAutoSpeak = true) } }
        val readsWhileSaving = reads
        allowSave.complete(Unit)
        first.join()
        second.join()
        assertEquals(1, readsWhileSaving)
        assertEquals(2, reads)
        assertTrue(settings.autoSpeak && settings.chatAutoSpeak)
    }

    @Test fun sourcesPreserveMissingSelectionsAndDoNotReplaceDedicatedKeys() {
        val editor = editor()
        val settings = SpeechSettings(asr = AsrProvider.BAIDU, tts = TtsProvider.BAIDU)
        assertEquals(SpeechConnectionSource.entries, editor.connectionSources(settings, true))
        val gemini = settings.copy(tts = TtsProvider.GEMINI)
        assertEquals(listOf(SpeechConnectionSource.DEFAULT), editor.connectionSources(gemini, true))
        val stale = gemini.copy(ttsConnectionSource = SpeechConnectionSource.RECOGNITION)
        assertTrue(SpeechConnectionSource.RECOGNITION in editor.connectionSources(stale, true))
        val account = GeminiProviderSetting(id = "g", name = "Gemini", apiKey = "test")
        val providers = listOf(account)
        val options = editor.accountOptions(gemini, SpeechCredentials(), true, providers)
        assertSame(account, options.autoSource)
        assertTrue(options.hidesDedicatedKey)
        val dedicated = editor.accountOptions(gemini, SpeechCredentials(geminiTts = "local"), true, providers)
        assertNull(dedicated.autoSource)
        assertFalse(dedicated.hidesDedicatedKey)
        val missing = editor.accountOptions(gemini.copy(ttsAccountId = "gone"), SpeechCredentials(), true, providers)
        assertTrue(missing.missing)
        assertTrue(missing.hidesDedicatedKey)
    }
}
