package io.github.mangi.nexo.agent.plugin2

import android.net.Uri
import io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.net.URI
import okhttp3.HttpUrl

data class Plugin2CookieIsolationSpec(
    val processSuffix: String,
    val isolatedOrigin: String,
    val acceptThirdPartyCookies: Boolean,
    val isolatedJarRequired: Boolean,
)

/**
 * Runtime fence enforcing Nexo's two-tier trust model:
 * - [PluginTrustTier.PERSONAL_TRUSTED]: fast-path unified bus bounded by Option B's 4 Hard Red Lines,
 *   Safe Mode, and Circuit Breaker (plus explicit `network.allowedDomains` when declared).
 * - [PluginTrustTier.THIRD_PARTY_IMPORTED]: strict declared `allowedDomains` whitelist (with SSRF
 *   private/loopback denial), per-capability toggle revocation, isolated `:plugin_login` Cookie jar,
 *   no 3P WebView cookies, and mandatory rootless PRoot execution.
 */
object Plugin2RuntimeFenceEnforcer {

    const val PLUGIN_LOGIN_DATA_SUFFIX: String = "nexo_plugin_login"
    val SAFE_MAP_SCHEMES: Set<String> = setOf("geo", "androidamap", "baidumap", "qqmap")
    private val LOOPBACK_HOSTS: Set<String> = setOf("127.0.0.1", "localhost", "::1")
    private val GEO_SSP_PATTERN = Regex("""^-?\d+(?:\.\d+)?,-?\d+(?:\.\d+)?(?:\?[^\r\n]*)?$""")
    private val SAFE_MAP_AUTHORITY_PATTERN = Regex("^[A-Za-z0-9._-]+$")

    fun buildFence(
        record: Plugin2Record,
        permissions: MiniAppPermissionStore,
    ): PluginRuntimeFence {
        val manifest = record.manifest
        val declaredCaps = buildSet {
            manifest.miniApp?.permissions?.let(::addAll)
            if (manifest.miniApp == null) {
                addAll(MiniAppPermissions.DEFAULT_GRANTED)
            }
            if (manifest.network.allowedDomains.isNotEmpty() || manifest.login != null) {
                add(MiniAppPermissions.NETWORK_FETCH)
            }
        }
        val grantedCaps = declaredCaps.filter { cap ->
            if (cap == MiniAppPermissions.NETWORK_FETCH) {
                isNetworkFetchGranted(record, permissions)
            } else {
                permissions.isGranted(record, cap)
            }
        }.toSet()
        val allowedDomains = buildSet {
            addAll(manifest.network.allowedDomains)
            manifest.login?.allowedOrigins?.forEach { origin ->
                runCatching { URI(origin).host }.getOrNull()?.let(::add)
            }
        }
        return PluginRuntimeFence(
            trustTier = record.trustTier,
            declaredCapabilities = declaredCaps,
            grantedCapabilities = grantedCaps,
            allowedDomains = allowedDomains,
            isolatedCookieJarRequired = record.trustTier.isThirdParty,
        )
    }

    fun isNetworkFetchGranted(
        record: Plugin2Record,
        permissions: MiniAppPermissionStore,
    ): Boolean {
        val explicitDeclared = record.manifest.miniApp?.permissions?.contains(MiniAppPermissions.NETWORK_FETCH) == true ||
            record.manifest.permissions.contains(MiniAppPermissions.NETWORK_FETCH)
        if (explicitDeclared) {
            return permissions.isGranted(record, MiniAppPermissions.NETWORK_FETCH)
        }
        // When network.allowedDomains is declared without an explicit miniApp permission override,
        // still respect an explicit revocation toggle stored under MiniAppPermissions.NETWORK_FETCH.
        return permissions.isToggleEnabledOrDefault(record.id, MiniAppPermissions.NETWORK_FETCH, defaultGranted = true)
    }

    fun isLoopbackHost(host: String?): Boolean {
        val normalized = host?.let(PluginRuntimeFence::normalizeHost) ?: return false
        return normalized in LOOPBACK_HOSTS
    }

    fun allowsLoopbackForPersonalTrusted(record: Plugin2Record): Boolean {
        if (record.trustTier != PluginTrustTier.PERSONAL_TRUSTED) return false
        val allowed = record.manifest.network.allowedDomains
        if (allowed.isEmpty()) return true
        return allowed.any { raw ->
            val pattern = PluginRuntimeFence.normalizeDomainPattern(raw)
            pattern != null && pattern in LOOPBACK_HOSTS
        }
    }

    fun isPersonalTrustedLoopbackAllowed(record: Plugin2Record, host: String?): Boolean =
        allowsLoopbackForPersonalTrusted(record) && isLoopbackHost(host)

    fun matchedDeclaredDomainPattern(record: Plugin2Record, host: String?): String? {
        val normalizedHost = host?.let(PluginRuntimeFence::normalizeHost) ?: return null
        if (PluginRuntimeFence.isPrivateOrLoopbackHost(normalizedHost)) {
            if (!isPersonalTrustedLoopbackAllowed(record, normalizedHost)) return null
            return record.manifest.network.allowedDomains.firstOrNull { rawPattern ->
                val pattern = PluginRuntimeFence.normalizeDomainPattern(rawPattern)
                pattern != null && pattern in LOOPBACK_HOSTS
            }
        }
        return record.manifest.network.allowedDomains.firstOrNull { rawPattern ->
            val pattern = PluginRuntimeFence.normalizeDomainPattern(rawPattern) ?: return@firstOrNull false
            if (pattern.startsWith("*.")) {
                val suffix = pattern.removePrefix("*.")
                suffix.contains('.') &&
                    normalizedHost.length > suffix.length + 1 &&
                    normalizedHost.endsWith(".$suffix")
            } else {
                normalizedHost == pattern
            }
        }
    }

    fun isSafeMapNavigationUri(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048 || trimmed.any(Char::isISOControl)) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme !in SAFE_MAP_SCHEMES) return false
        return if (scheme == "geo") {
            val ssp = uri.rawSchemeSpecificPart.orEmpty()
            ssp.isNotBlank() && GEO_SSP_PATTERN.matches(ssp)
        } else {
            val host = uri.host?.takeIf(String::isNotBlank) ?: return false
            SAFE_MAP_AUTHORITY_PATTERN.matches(host)
        }
    }

    fun enforceNetworkUrl(
        record: Plugin2Record,
        rawUrl: String,
        permissions: MiniAppPermissionStore,
    ): URI {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw Plugin2InvocationDenied("请求地址无效：$trimmed", "PLUGIN2_NETWORK_URL_INVALID")
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "https" && scheme != "http") {
            throw Plugin2InvocationDenied("仅支持 http/https 网络请求", "PLUGIN2_NETWORK_SCHEME_DENIED")
        }
        val host = uri.host?.takeIf(String::isNotBlank)
            ?: throw Plugin2InvocationDenied("请求地址缺少主机名", "PLUGIN2_NETWORK_URL_INVALID")
        if (record.trustTier.isThirdParty && scheme != "https") {
            throw Plugin2InvocationDenied("第三方插件仅允许通过 HTTPS 访问已声明域名", "PLUGIN2_HTTPS_REQUIRED")
        }
        if (!isNetworkFetchGranted(record, permissions)) {
            throw Plugin2InvocationDenied(
                "插件「${record.manifest.name.resolve()}」的网络访问权限已被撤回",
                "PLUGIN2_PERMISSION_NOT_GRANTED",
            )
        }
        val fence = buildFence(record, permissions)
        if (!fence.isDomainAllowed(host) && !isPersonalTrustedLoopbackAllowed(record, host)) {
            throw Plugin2InvocationDenied(
                "目标域名未在插件声明白名单中或属于受限内网地址：$host",
                "PLUGIN2_DOMAIN_NOT_DECLARED",
            )
        }
        return uri
    }

    fun enforceResourceUrl(
        record: Plugin2Record,
        url: HttpUrl,
        permissions: MiniAppPermissionStore,
    ) {
        if (!record.trustTier.isThirdParty && record.manifest.network.allowedDomains.isEmpty()) {
            return
        }
        enforceNetworkUrl(record, url.toString(), permissions)
    }

    fun enforceExternalOpenUrl(
        record: Plugin2Record,
        rawUrl: String,
        permissions: MiniAppPermissionStore,
    ): Uri {
        if (isSafeMapNavigationUri(rawUrl)) {
            return Uri.parse(rawUrl.trim())
        }
        val uri = enforceNetworkUrl(record, rawUrl, permissions)
        return Uri.parse(uri.toString())
    }

    fun enforceTrustTierNonPromotion(
        previous: Plugin2Record?,
        nextSourceKind: String,
    ): PluginTrustTier {
        val resolved = PluginTrustTier.resolveFromSourceKind(nextSourceKind)
        if (previous != null && !PluginTrustTier.canTransition(previous.trustTier, resolved)) {
            throw Plugin2InvocationDenied(
                "第三方导入插件 ${previous.id} 不可自动提权为自建可信插件",
                "PLUGIN2_TRUST_TIER_PROMOTION_DENIED",
            )
        }
        return resolved
    }

    fun describeCookieIsolation(record: Plugin2Record): Plugin2CookieIsolationSpec = Plugin2CookieIsolationSpec(
        processSuffix = PLUGIN_LOGIN_DATA_SUFFIX,
        isolatedOrigin = Plugin2PageBridgePolicy.originForApp(record.id),
        acceptThirdPartyCookies = false,
        isolatedJarRequired = record.trustTier.isThirdParty || record.manifest.login != null,
    )
}
