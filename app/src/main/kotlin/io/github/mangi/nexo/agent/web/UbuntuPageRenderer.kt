package io.github.mangi.nexo.agent.web

import android.content.Context
import io.github.mangi.nexo.agent.terminal.DefaultUbuntuSubprocessRunner
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class UbuntuPageRenderer internal constructor(
    private val cacheDir: File,
    private val runner: UbuntuSubprocessRunner,
) : WebPageRenderer {
    constructor(context: Context) : this(context.cacheDir, DefaultUbuntuSubprocessRunner(context))

    override suspend fun render(bundle: WebPageBundle): String? = withContext(Dispatchers.IO) {
        var directory: File? = null
        try {
            if (!runner.isAvailable(requireRootless = true)) return@withContext null
            directory = Files.createTempDirectory(cacheDir.toPath(), "nexo-web-").toFile()
            val scripts = JSONObject()
            bundle.scripts.forEach { (url, script) -> scripts.put(url, script) }
            File(directory, "bundle.json").writeText(
                JSONObject().put("url", bundle.url).put("html", bundle.html).put("scripts", scripts).toString(),
            )
            File(directory, "render.cjs").writeText(RENDER_SCRIPT)
            val result = runner.run(
                UbuntuSubprocessRequest(
                    command = listOf("node", "/nexo-web-render/render.cjs"),
                    workDir = "/tmp",
                    env = mapOf("PLAYWRIGHT_BROWSERS_PATH" to "/opt/nexo/playwright-browsers"),
                    timeoutMs = 15_000,
                    maxOutputBytes = 512 * 1024,
                    requireRootless = true,
                    extraReadOnlyMounts = mapOf(directory.absolutePath to "/nexo-web-render"),
                    isolateFromHostStorage = true,
                    restrictDirectNetwork = true,
                ),
            )
            if (result.ok && !result.truncated) result.stdout.takeIf { it.isNotBlank() } else null
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
            null
        } finally {
            directory?.let { dir ->
                if (!Files.isSymbolicLink(dir.toPath())) {
                    File(dir, "bundle.json").delete()
                    File(dir, "render.cjs").delete()
                }
                dir.delete()
            }
        }
    }

    companion object {
        private val RENDER_SCRIPT = """
const fs = require('fs');
const { chromium } = require('/opt/nexo/playwright/node_modules/playwright');
const bundle = JSON.parse(fs.readFileSync('/nexo-web-render/bundle.json', 'utf8'));
const csp = "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'none'; img-src 'none'; font-src 'none'; frame-src 'none'; child-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'";
(async () => {
  const browser = await chromium.launch({ executablePath: '/usr/local/bin/chromium', headless: true, timeout: 7000,
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-gpu', '--disable-quic', '--disable-background-networking', '--disable-features=WebRtcHideLocalIpsWithMdns', '--force-webrtc-ip-handling-policy=disable_non_proxied_udp', '--proxy-server=http://127.0.0.1:9', '--proxy-bypass-list=<-loopback>'] });
  try {
    const context = await browser.newContext({ offline: true, serviceWorkers: 'block', acceptDownloads: false });
    if (typeof context.routeWebSocket !== 'function') throw new Error('WebSocket interception unavailable');
    await context.routeWebSocket('**/*', ws => ws.close());
    await context.addInitScript(() => {
      const blocked = () => { throw new Error('Network API disabled'); };
      for (const name of ['WebSocket', 'RTCPeerConnection', 'webkitRTCPeerConnection', 'EventSource', 'Worker', 'SharedWorker']) {
        Object.defineProperty(window, name, { value: blocked, writable: false, configurable: false });
      }
      window.open = () => null;
    });
    let mainServed = false;
    await context.route('**/*', async route => {
      const req = route.request();
      const url = req.url();
      if (!mainServed && req.isNavigationRequest() && req.resourceType() === 'document' && url === bundle.url) {
        mainServed = true;
        await route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: { 'content-security-policy': csp }, body: bundle.html });
      } else if (req.resourceType() === 'script' && Object.prototype.hasOwnProperty.call(bundle.scripts, url)) {
        await route.fulfill({ status: 200, contentType: 'application/javascript; charset=utf-8', body: bundle.scripts[url] });
      } else {
        await route.abort();
      }
    });
    const page = await context.newPage();
    page.on('dialog', dialog => dialog.dismiss().catch(() => { process.exitCode = 1; }));
    page.on('popup', popup => popup.close().catch(() => { process.exitCode = 1; }));
    await page.goto(bundle.url, { waitUntil: 'domcontentloaded', timeout: 5000 });
    await page.waitForTimeout(500);
    process.stdout.write(await page.content());
  } finally { await browser.close(); }
})().catch(() => { process.exitCode = 1; });
""".trimIndent()
    }
}
