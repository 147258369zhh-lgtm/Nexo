package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.repository.NexoPortableSecrets
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPortableSecretsTest {
    @Test fun eitherDeepSeekCredentialIsIncludedInPortableBackup() {
        assertTrue(NexoPortableSecrets(speechCredentials = SpeechCredentials(deepSeekAsr = "asr-only")).hasCredentials())
        assertTrue(NexoPortableSecrets(speechCredentials = SpeechCredentials(deepSeekTts = "tts-only")).hasCredentials())
    }
}
