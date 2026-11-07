package com.twocents.player.data

import java.io.File
import org.json.JSONObject

/** Full request/response records, independent from the short playback diagnostic ring. */
class RadioPromptLog(private val directory: File, private val clock: () -> Long = System::currentTimeMillis) {
    @Synchronized
    fun append(entry: JSONObject) {
        directory.mkdirs()
        val now = clock()
        directory.listFiles()?.filter { it.extension == "jsonl" && now - it.lastModified() > 7L * 24 * 60 * 60 * 1000 }
            ?.forEach { it.delete() }
        val id = entry.getString("requestId")
        require(id.matches(Regex("[a-zA-Z0-9-]+")))
        File(directory, "$id.jsonl").appendText(entry.toString() + "\n", Charsets.UTF_8)
        directory.listFiles()?.filter { it.extension == "jsonl" }?.sortedByDescending { it.lastModified() }
            ?.drop(500)?.forEach { it.delete() }
    }
}
