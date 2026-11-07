package com.twocents.player.data

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RadioPromptLogTest {
    @Test fun preservesLongPromptsAndRemovesExpiredFiles() {
        val directory = Files.createTempDirectory("radio-prompts").toFile()
        try {
            val now = System.currentTimeMillis()
            val old = java.io.File(directory, "old.jsonl").apply {
                writeText("old")
                setLastModified(now - 8L * 24 * 60 * 60 * 1000)
            }
            val prompt = "完整提示词\n".repeat(10000)
            RadioPromptLog(directory) { now }.append(JSONObject().put("requestId", "test-id")
                .put("phase", "request").put("prompt", prompt))
            assertFalse(old.exists())
            val saved = JSONObject(java.io.File(directory, "test-id.jsonl").readText())
            assertEquals(prompt, saved.getString("prompt"))
        } finally { directory.deleteRecursively() }
    }
}
