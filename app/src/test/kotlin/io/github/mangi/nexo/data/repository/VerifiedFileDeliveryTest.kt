package io.github.mangi.nexo.data.repository

import android.app.Application
import android.provider.DocumentsContract
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalTaskOutput
import io.github.zhh_lgtm.nexo.kernel.api.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VerifiedFileDeliveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val root get() = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile.apply { mkdirs() }
    private fun owner(run: String = "run-01", chat: String = "chat-01") =
        VerifiedFileDelivery.Owner(run, null, "conversation", chat)
    private fun register(file: File, who: VerifiedFileDelivery.Owner = owner(), explicit: Boolean = false) =
        VerifiedFileDelivery.register(context, file, who, JSONObject().put("ok", true), automatic = false, explicit = explicit)
    private fun read(receipt: JSONObject): File {
        assertTrue(receipt.toString(), receipt.getBoolean("ok"))
        assertTrue(receipt.toString(), receipt.getBoolean("delivery_verified"))
        assertTrue(receipt.toString(), receipt.getBoolean("subject_verified"))
        val uri = NexoArtifactAccess(context).readableUri(receipt.getString("artifact_id"))
        val file = File(java.net.URI(requireNotNull(uri)))
        assertEquals(receipt.getLong("bytes"), file.length())
        assertEquals(receipt.getString("sha256"), VerifiedFileDelivery.digest(file.toPath()))
        return file
    }

    @Test fun verifiedOutputAppearsInAlreadyOpenSessionPanel() = runBlocking(Dispatchers.IO) {
        val chat = "live-output"
        val ready = CompletableDeferred<Unit>()
        val received = async {
            withTimeout(10_000) {
                SubjectFilesRepository.observeFiles(context, "conversation", chat)
                    .onEach { if (it.isEmpty()) ready.complete(Unit) }
                    .first { entries -> entries.any { !it.input && it.readable } }
            }
        }
        withTimeout(10_000) { ready.await() }
        val source = File(root, "visible.txt").apply { writeText("visible without relaunch") }
        val receipt = register(source, owner(chat = chat))
        assertEquals(source.readText(), read(receipt).readText())
        assertEquals(receipt.getString("artifact_id"), received.await().single().artifact.id)
        assertTrue(SubjectFilesRepository.files(context, "conversation", "unrelated").isEmpty())
    }

    @Test fun knownPathPastDepthLimitIsDeliveredAndSameVersionDeduplicatesEvenOnArchiveFailure() {
        val source = File(root, "1/2/3/4/5/6/7/8/9/mode_report.md").apply {
            parentFile!!.mkdirs()
            writeText("# 诊断报告\n\n实测目录读取，记录测试结果。")
        }
        val roots = listOf(RunArtifactCapture.TerminalScanRoot("android", root))
        assertTrue(RunArtifactCapture.snapshotTerminalRoots(roots).incomplete)
        assertTrue(RunArtifactCapture.recentTerminalFiles(roots, 0).isEmpty())
        GeneratedFilesArchiveSettingsStore.selectTree(context,
            DocumentsContract.buildTreeDocumentUri("missing.provider.nexo", "root"), "unavailable")
        val written = register(source)
        val delivered = register(source, explicit = true)
        assertEquals(written.getString("artifact_id"), delivered.getString("artifact_id"))
        assertEquals("failed", delivered.getString("publication"))
        assertEquals(source.readText(), read(delivered).readText())
        assertEquals(1, NexoArtifactLedger(context).forSubject("conversation", "chat-01").size)
        val original = source.readText()
        source.writeText("# 诊断报告\n\n第二版内容。")
        val replacement = register(source)
        assertNotEquals(written.getString("artifact_id"), replacement.getString("artifact_id"))
        assertEquals(original, read(written).readText())
        assertEquals(source.readText(), read(replacement).readText())
    }

    @Test fun concurrentSameNameWritesRemainBoundToTheirOwnChatAndHaveSeparateImmutableBytes() {
        val shared = File(root, "mode_report.md")
        val pool = Executors.newFixedThreadPool(2)
        val gate = CountDownLatch(1)
        try {
            val results = (1..2).map { index -> pool.submit<JSONObject> {
                gate.await(5, TimeUnit.SECONDS)
                VerifiedFileDelivery.locked(shared.name) {
                    shared.writeText("# 报告 $index\n仅属于本次会话 $index")
                    register(shared, owner("run-$index", "chat-$index"))
                }
            } }
            gate.countDown()
            results.forEachIndexed { i, future ->
                val receipt = future.get(10, TimeUnit.SECONDS)
                val record = NexoArtifactLedger(context).forSubject("conversation", "chat-" + (i + 1)).single()
                assertEquals(record.id, receipt.getString("artifact_id"))
                assertEquals("# 报告 " + (i + 1) + "\n仅属于本次会话 " + (i + 1), read(receipt).readText())
            }
            val wrong = register(shared, owner("other", "other"), explicit = true)
            assertFalse(wrong.getBoolean("ok"))
            assertEquals("DELIVERY_SUBJECT_MISMATCH", wrong.getString("code"))
        } finally { pool.shutdownNow() }
    }

    @Test fun onlyTheTrustedRunDirectoryIsAutoRegisteredAndAnExplicitRetryDeduplicates() {
        val run = "run-01"
        val task = File(root, TerminalTaskOutput.relative(run)).apply { mkdirs() }
        val roots = listOf(RunArtifactCapture.TerminalScanRoot("android", root),
            RunArtifactCapture.TerminalScanRoot("android", task, ownedByRun = run))
        val before = RunArtifactCapture.snapshotTerminalRoots(roots)
        File(root, "same.md").writeText("其他会话的同名文件")
        val actual = File(task, "same.md").apply { writeText("本任务的报告") }
        val raw = RunArtifactCapture.terminalResult("terminal", JSONObject(), """{"ok":true}""", 0L, roots, before)
        val controller = AgentRunController().apply {
            bindExecutionIdentity(RunRequest(RunId(run), RunSource.CHAT, RunMode.CHAT, HostId("android")))
        }
        val result = RuntimeInvocationScope.withController(controller) {
            JSONObject(RunArtifactCapture.autoRegisterTerminalFiles(context, AgentToolProtocol.ToolCall("c", "terminal", "{}"),
                raw, roots, "conversation", "chat-01"))
        }
        assertEquals("auto_registered", result.getString("artifact_registration"))
        assertEquals(1, result.getJSONArray("auto_registered_artifact_ids").length())
        assertEquals(actual.readText(), read(result).readText())
        assertEquals(result.getString("artifact_id"), register(actual, explicit = true).getString("artifact_id"))
        assertEquals(1, NexoArtifactLedger(context).forSubject("conversation", "chat-01").size)
        assertFalse(register(actual, owner("other", "other"), true).getBoolean("ok"))
    }

    @Test fun invalidAndEmptyFilesStayOnDiskWithoutAFalseDelivery() {
        for ((name, body) in listOf("mode_report.md" to "TODO", "empty.txt" to "", "bad.xlsx" to "plain text")) {
            val source = File(root, name).apply { writeText(body) }
            val result = register(source, explicit = true)
            assertFalse(result.getBoolean("ok"))
            assertFalse(result.getBoolean("delivery_verified"))
            assertFalse(result.has("artifact_id"))
            assertEquals(body, source.readText())
        }
        assertTrue(NexoArtifactLedger(context).list().isEmpty())
    }

    @Test fun deliveredXlsxCanBeReopenedWithTheSameDigestAndExpectedTicketSummary() {
        val tickets = listOf("A" to "125", "B" to "375", "A" to "125", "C" to "-20", "D" to "错误")
        val accepted = linkedMapOf<String, Int>()
        var duplicates = 0
        var invalid = 0
        for ((id, amount) in tickets) {
            val cents = amount.toIntOrNull()
            if (cents == null) invalid++ else if (accepted.putIfAbsent(id, cents) != null) duplicates++
        }
        val summary = listOf(accepted.size, duplicates, invalid, accepted.values.sum())
        val source = File(root, "tickets.xlsx")
        val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val pkg = "http://schemas.openxmlformats.org/package/2006/relationships"
        ZipOutputStream(source.outputStream()).use { zip ->
            fun part(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(xml.toByteArray())
                zip.closeEntry()
            }
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>""")
            part("_rels/.rels", """<Relationships xmlns="$pkg"><Relationship Id="rId1" Type="$rel/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            part("xl/workbook.xml", """<workbook xmlns="$ns" xmlns:r="$rel"><sheets><sheet name="工单" sheetId="1" r:id="rId1"/></sheets></workbook>""")
            part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="$pkg"><Relationship Id="rId1" Type="$rel/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
            val cells = summary.zip("ABCD".toList()).joinToString("") { (n, key) -> """<c r="$key""" + """1"><v>$n</v></c>""" }
            part("xl/worksheets/sheet1.xml", """<worksheet xmlns="$ns"><sheetData><row r="1">$cells</row></sheetData></worksheet>""")
        }
        val receipt = register(source, explicit = true)
        assertEquals(receipt.toString(), VerifiedFileDelivery.digest(source.toPath()), receipt.optString("sha256"))
        ZipFile(read(receipt)).use { zip ->
            val xml = zip.getInputStream(zip.getEntry("xl/worksheets/sheet1.xml")).bufferedReader().use { it.readText() }
            assertEquals(listOf(3, 1, 1, 480), Regex("<v>(-?[0-9]+)</v>").findAll(xml).map { it.groupValues[1].toInt() }.toList())
        }
    }
}
