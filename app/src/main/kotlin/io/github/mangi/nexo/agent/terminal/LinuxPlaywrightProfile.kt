package io.github.mangi.nexo.agent.terminal

/** Optional, isolated browser for the catalog's Playwright connector. Accounts stay in the system browser. */
internal object LinuxPlaywrightProfile {
    const val COMMAND = "nexo-playwright-mcp"
    const val PACKAGE = "@playwright/mcp@0.0.86"
    val profile by lazy {
        LinuxPackageProfile(
            id = "playwright_browser",
            markerName = ".nexo-profile-playwright-browser-ready",
            revision = 4,
            specs = run {
                val spec = LinuxPackageSpec(
                    packages = listOf(
                        "ca-certificates", "fonts-noto-core", "libnss3", "libnspr4",
                        "libatk1.0-0t64", "libatk-bridge2.0-0t64", "libcups2t64", "libdrm2",
                        "libxkbcommon0", "libxcomposite1", "libxdamage1", "libxfixes3",
                        "libxrandr2", "libgbm1", "libasound2t64", "libpango-1.0-0",
                        "libcairo2", "libatspi2.0-0t64", "libx11-6", "libxext6",
                        "libxcb1", "libxshmfence1", "libx11-xcb1", "libxcb-dri3-0",
                        "libglib2.0-0t64", "libexpat1",
                    ),
                    setupScript = """
                        set -e
                        install -d /opt/nexo/playwright /opt/nexo/playwright-browsers /usr/local/bin
                        export PLAYWRIGHT_BROWSERS_PATH=/opt/nexo/playwright-browsers
                        npm install --prefix /opt/nexo/playwright --ignore-scripts --no-audit --no-fund $PACKAGE
                        nexo_pw_bin=${'$'}(node -e "const fs=require('fs'),{chromium}=require('/opt/nexo/playwright/node_modules/playwright');const p=chromium.executablePath();if(p&&fs.existsSync(p))process.stdout.write(p);" 2>/dev/null || true)
                        if [ -z "${'$'}nexo_pw_bin" ] && [ "${'$'}{npm_config_offline:-false}" != "true" ]; then
                          PLAYWRIGHT_DOWNLOAD_HOST=https://registry.npmmirror.com/-/binary/playwright node /opt/nexo/playwright/node_modules/playwright/cli.js install chromium || \
                            node /opt/nexo/playwright/node_modules/playwright/cli.js install chromium
                          nexo_pw_bin=${'$'}(node -e "const fs=require('fs'),{chromium}=require('/opt/nexo/playwright/node_modules/playwright');const p=chromium.executablePath();if(p&&fs.existsSync(p))process.stdout.write(p);")
                        fi
                        [ -n "${'$'}nexo_pw_bin" ] && [ -x "${'$'}nexo_pw_bin" ] || { echo "Playwright Chromium binary not found" >&2; exit 71; }
                        cat > /usr/local/bin/chromium <<NEXO_CHROMIUM_WRAP
#!/bin/sh
export PLAYWRIGHT_BROWSERS_PATH=/opt/nexo/playwright-browsers
exec "${'$'}nexo_pw_bin" --no-sandbox --disable-dev-shm-usage --disable-gpu "${'$'}@"
NEXO_CHROMIUM_WRAP
                        chmod 0755 /usr/local/bin/chromium
                        cat > /opt/nexo/playwright/smoke.cjs <<'NEXO_PLAYWRIGHT_SMOKE'
const { chromium } = require('playwright');
(async () => {
  const browser = await chromium.launch({ executablePath: '/usr/local/bin/chromium', headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-gpu'], timeout: 45000 });
  try {
    const page = await browser.newPage();
    await page.goto('data:text/html,<title>Nexo</title>', { timeout: 15000 });
    if (await page.title() !== 'Nexo') throw new Error('Local browser probe failed');
  } finally { await browser.close(); }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
NEXO_PLAYWRIGHT_SMOKE
                        timeout 60 node /opt/nexo/playwright/smoke.cjs
                        cat > /usr/local/bin/$COMMAND <<'NEXO_PLAYWRIGHT'
#!/bin/sh
export PLAYWRIGHT_BROWSERS_PATH=/opt/nexo/playwright-browsers
if [ "${'$'}{1:-}" = --version ]; then
    exec node /opt/nexo/playwright/node_modules/@playwright/mcp/cli.js --version
fi
exec node /opt/nexo/playwright/node_modules/@playwright/mcp/cli.js --headless --isolated --no-sandbox --executable-path /usr/local/bin/chromium
NEXO_PLAYWRIGHT
                        chmod 0755 /usr/local/bin/$COMMAND
                    """.trimIndent(),
                    checks = listOf(
                        LinuxPackageCheck(COMMAND, "$COMMAND --version"),
                        LinuxPackageCheck("chromium", "chromium --version"),
                        LinuxPackageCheck("node", "node /opt/nexo/playwright/smoke.cjs"),
                    ),
                )
                @Suppress("DEPRECATION")
                mapOf(LinuxDistribution.UBUNTU to spec, LinuxDistribution.DEBIAN to spec)
            },
            dependsOn = LinuxPackageProfiles.NODE,
            displayName = "Playwright",
            isLargeDownload = true,
            isOptional = true,
        )
    }
}
