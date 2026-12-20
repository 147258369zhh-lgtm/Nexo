package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.core.TinkAliasStore
import java.security.SecureRandom
import java.util.Base64
import okhttp3.Interceptor

/** Only installed on the two authenticated loopback transports. */
object MagpiePrivacy {
    private const val SETTINGS = "nexo_magpie_privacy"
    private const val ENABLED = "redact_secrets"
    private const val KEY_ALIAS = "placeholder_hmac_v1"
    private const val HEADER = "X-Nexo-Redact-Secrets"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        setEnabled(context, enabled, EmbeddedMagpieDaemon::updatePrivacySetting)
    }

    internal fun setEnabled(context: Context, enabled: Boolean, updateDaemon: (() -> Boolean) -> Unit) {
        updateDaemon {
            val preferences = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            val wasEnabled = preferences.getBoolean(ENABLED, false)
            check(preferences.edit().putBoolean(ENABLED, enabled).commit())
            enabled && !wasEnabled
        }
    }

    internal val interceptor = Interceptor { chain ->
        val request = chain.request()
        val builder = request.newBuilder().removeHeader(HEADER)
        if (request.method == "POST" && enabled(EmbeddedMagpieDaemon.applicationContext())) {
            builder.header(HEADER, "1")
        }
        chain.proceed(builder.build())
    }

    internal fun startupKeyIfEnabled(
        context: Context,
        load: (Context) -> String = ::startupKey,
    ): String? = if (enabled(context)) load(context) else null

    // Shared across process restarts to keep identical prompts byte-stable.
    // Only the independent HMAC key is stored, never the replacement dictionary.
    @Synchronized
    internal fun startupKey(context: Context): String {
        val store = TinkAliasStore(context, "nexo_magpie_secrets")
        val key = store.load(KEY_ALIAS) ?: run {
            val generated = Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
            store.saveReplacing(KEY_ALIAS, generated, null)
            check(store.load(KEY_ALIAS) == generated)
            generated
        }
        require(Base64.getDecoder().decode(key).size == 32)
        return key
    }
}
