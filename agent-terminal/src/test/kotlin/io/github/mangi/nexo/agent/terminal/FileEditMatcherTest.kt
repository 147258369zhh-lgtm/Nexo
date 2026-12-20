package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import org.junit.Assert.*
import org.junit.Test

class FileEditMatcherTest {
    private fun edit(text: String, old: String, new: String, line: Int? = null, hash: String? = null) =
        FileEditMatcher.apply(text, TextEditSpec(old, new, lineNumber = line, lineHash = hash), false, false, 512 * 1024) {}.first

    @Test fun exactThenTrailingSpaceThenUniformOffset() {
        assertEquals("ab!d", edit("abcd", "c", "!"))
        assertEquals("X\r\nY\r\nz", edit("x  \r\ny\t\r\nz", "x\ny", "X\nY"))
        assertEquals("  X\r\n    Y\r\nz", edit("  x  \r\n    y\t\r\nz", "x\n  y", "X\n  Y"))
        assertEquals("x\n  b", edit("a\n  b", "    a\n      b", "    x\n      b"))
        assertEquals("MATCH_NOT_FOUND", assertThrows(FileToolException::class.java) {
            edit("  a\n   b", "a\n  b", "X")
        }.code)
    }

    @Test fun ambiguityAndStaleAnchorsNeverPickAnArbitraryLine() {
        val source = "x\nb\nx"
        val ambiguous = assertThrows(FileToolException::class.java) { edit(source, "x", "y") }
        assertEquals("AMBIGUOUS_MATCH", ambiguous.code)
        assertTrue(ambiguous.message!!.contains("1, 3"))
        assertEquals("x\nb\ny", edit(source, "x", "y", 3, "2d711642b726"))
        assertEquals("FILE_CHANGED", assertThrows(FileToolException::class.java) {
            edit(source, "x", "y", 3, "000000000000")
        }.code)
        assertEquals("AMBIGUOUS_MATCH", assertThrows(FileToolException::class.java) {
            edit("  a\n    a", " a  ", "y")
        }.code)
    }
    @Test fun readHashesDriveSingleAndBatchEditsWithoutHashingPartialLines() {
        val root = java.nio.file.Files.createTempDirectory("file-edit").toFile()
        try {
            val file = root.resolve("sample.txt").apply { writeText("same\r\nsame\r\nlast") }
            val backend = io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend(RuntimeFileTransferLimits, root)
            fun call(name: String, args: org.json.JSONObject) = org.json.JSONObject(FileToolDispatcher.execute(backend, name, args.put("path", file.name)))
            val read = call("read_file", org.json.JSONObject().put("include_line_hashes", true))
            val hashes = read.getJSONArray("line_hashes")
            assertEquals(3, hashes.length())
            assertEquals(FileEditMatcher.lineHash("same"), hashes.getJSONObject(1).getString("line_hash"))
            val single = call("edit_file", org.json.JSONObject().put("old_text", "same").put("new_text", "first")
                .put("line_number", 1).put("line_hash", hashes.getJSONObject(0).getString("line_hash")))
            assertTrue(single.toString(), single.getBoolean("ok"))
            val batch = call("edit_file", org.json.JSONObject().put("edits", org.json.JSONArray()
                .put(org.json.JSONObject().put("old_text", "same").put("new_text", "second")
                    .put("line_number", 2).put("line_hash", hashes.getJSONObject(1).getString("line_hash")))
                .put(org.json.JSONObject().put("old_text", "last").put("new_text", "end"))))
            assertTrue(batch.toString(), batch.getBoolean("ok"))
            assertEquals("first\r\nsecond\r\nend", file.readText())
            val partial = call("read_file", org.json.JSONObject().put("max_bytes", 4).put("include_line_hashes", true))
            assertEquals(0, partial.getJSONArray("line_hashes").length())
            val continuation = call("read_file", org.json.JSONObject().put("offset_bytes", 1).put("include_line_hashes", true))
            assertEquals(0, continuation.getJSONArray("line_hashes").length())
        } finally {
            root.deleteRecursively()
        }
    }
}
