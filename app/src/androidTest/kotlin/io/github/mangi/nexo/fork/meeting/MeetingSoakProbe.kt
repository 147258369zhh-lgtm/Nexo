package io.github.mangi.nexo.fork.meeting

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import io.github.mangi.nexo.agent.runtime.AgentEvent
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Real mailbox, stream reducers and disk writes. Synthetic content, no model, account or user database. */
class MeetingSoakProbe : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val report = Bundle()
        val files = List(6) { File.createTempFile("meeting-probe-", ".txt", targetContext.cacheDir) }
        val start = SystemClock.elapsedRealtime()
        val writes = IntArray(6)
        val toolWrites = IntArray(6)
        val members = files.mapIndexed { member, file ->
            MeetingRunEventRecorder("soak-$member", {}, { activity ->
                check(activity.runId == "soak-$member")
                toolWrites[member]++
            }, persistStream = { stream ->
                check(stream.runId == "soak-$member")
                check(stream.content.length <= MeetingStreamActivity.MAX_PREVIEW_CHARS)
                file.writeText(stream.content)
                writes[member]++
            })
        }
        var peak = Debug.getPss()
        report.putLong("initialPssKb", peak)
        val result = runCatching {
            runBlocking {
                val text = "长输出 • 测试段落 ".repeat(96)
                var tick = 0
                try {
                    do {
                        val round = tick / 100 + 1
                        members.forEachIndexed { index, recorder ->
                            if (tick % 100 == 0) recorder.accept(AgentEvent.RoundStarted(round, 1))
                            val chunk = "$index/$tick $text"
                            recorder.accept(AgentEvent.AssistantBlockDelta(round, AgentEvent.AssistantBlockKind.TEXT, 0, chunk.length, chunk))
                            if (tick % 100 == 99) {
                                recorder.accept(AgentEvent.ToolFinished(round, "fixture-$tick", "read_file",
                                    text.repeat(64), 0, 0, success = index != 2 || round % 5 != 0))
                            }
                        }
                        if (tick % 50 == 0) peak = maxOf(peak, Debug.getPss())
                        tick++
                        delay(100)
                    } while (SystemClock.elapsedRealtime() - start < 615_000L)
                    report.putInt("ticks", tick)
                } finally {
                    val closed = members.map { it.finish() }
                    check(closed.all { it })
                }
                check(writes.all { it > 100 } && toolWrites.all { it > 10 })
                files.forEachIndexed { index, file -> check(file.readText().startsWith("$index/")) }
                report.putString("writes", writes.joinToString())
                report.putString("tools", toolWrites.joinToString())
            }
        }
        report.putLong("elapsedMs", SystemClock.elapsedRealtime() - start)
        report.putLong("peakPssKb", peak)
        report.putLong("finalPssKb", Debug.getPss())
        result.exceptionOrNull()?.let { report.putString("error", it.javaClass.simpleName + " " + it.stackTrace.firstOrNull()) }
        files.forEach { it.delete() }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }
}
