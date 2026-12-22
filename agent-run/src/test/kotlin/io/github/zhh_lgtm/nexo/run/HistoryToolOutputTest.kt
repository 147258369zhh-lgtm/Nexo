package io.github.zhh_lgtm.nexo.run

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryToolOutputTest {
    @Test fun diffCountsExactChangesAndFoldsLockfileInsideTerminalJson() {
        val diff = "diff --git a/app/Main.kt b/app/Main.kt\n--- a/app/Main.kt\n+++ b/app/Main.kt\n" +
            "@@ -12 +12 @@ fun target()\n-old\n+new\n" + " context\n".repeat(700) +
            "diff --git a/package-lock.json b/package-lock.json\n@@ -1 +1 @@\n" +
            "-hiddenOld\n+hiddenNew\n" + "+hidden\n".repeat(900)
        val original = JSONObject().put("stdout", diff).put("stderr", "").put("exit_code", 0).toString()
        val result = HistoryToolOutput.preview(original, "receipt-1")
        assertTrue(result.contains("app/Main.kt +1 -1"))
        assertTrue(result.contains("@@ -12 +12 @@ fun target()"))
        assertTrue(result.contains("package-lock.json +901 -1"))
        assertFalse(result.contains("hidden"))
        assertTrue(result.contains("exit_code=0") && result.contains("receipt-1"))
        assertTrue(result.length < original.length * 0.4)
        assertEquals(result, HistoryToolOutput.preview(result, "receipt-1"))
    }

    @Test fun diffKeepsFileNumbersAndCountsHeaderLikeChangesInsideHunks() {
        val diff = "diff --git a/go.sum b/go.sum\n@@ -0,0 +1,800 @@\n" + "+locked\n".repeat(800) +
            "diff --git a/notes b/notes\n--- a/notes\n+++ b/notes\n@@ -5 +5 @@\n--- heading\n+++ heading\n"
        val preview = HistoryToolOutput.preview(diff, "receipt-3")
        assertTrue(preview.contains("notes +1 -1"))
        assertTrue(preview.contains("#2 @@ -5 +5 @@"))
        assertFalse(preview.contains("locked"))
    }

    @Test fun progressAndStackAreBoundedAndDeterministic() {
        val log = "Gradle\n" + "> Task :build 35%\n".repeat(700) +
            "e: src/Demo.kt:58: unresolved reference\n" + "  at runTask\n".repeat(50) +
            "Caused by: IOException\nBUILD FAILED"
        val result = HistoryToolOutput.preview(log, "receipt-2")
        assertTrue(result.contains("src/Demo.kt:58"))
        assertTrue(result.contains("Caused by: IOException") && result.contains("BUILD FAILED"))
        assertTrue(result.length < log.length * 0.4)
        assertEquals(result, HistoryToolOutput.preview(log, "receipt-2"))
    }

    @Test fun utf8ThresholdDirectoriesAndJsonSamplesRetainEndpoints() {
        val small = "a".repeat(4096)
        assertSame(small, HistoryToolOutput.preview(small, "short"))
        assertTrue(HistoryToolOutput.preview("中".repeat(1400), "utf").contains("4200 B"))
        val names = (1..500).map { "src/path-$it.kt" }
        for (input in listOf(names.joinToString("\n"), JSONArray(names).toString())) {
            val result = HistoryToolOutput.preview(input, "names")
            assertTrue(result.contains("path-1.kt") && result.contains("path-500.kt"))
            assertTrue(result.length < input.length * 0.4)
        }
    }
}
