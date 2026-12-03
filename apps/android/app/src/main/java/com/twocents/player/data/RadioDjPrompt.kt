package com.twocents.player.data

import org.json.JSONObject

/** 模型（DJ）的一次挑选结果：对用户此刻诉求的概括 + 按播放顺序排列的歌曲。 */
data class RadioDjResult(
    val intent: String,
    val picks: List<RadioDjPick>,
)

data class RadioDjPick(
    val candidateId: String = "",
    val title: String = "",
    val artist: String = "",
    val reason: String = "",
) {
    val isOutOfPool: Boolean get() = candidateId.isBlank()
}

fun interface RadioDj {
    suspend fun pick(settings: AiServiceConfig, systemPrompt: String, userPrompt: String): RadioDjResult
}

/**
 * v3 提示词：一次调用同时完成「理解诉求」与「挑歌排序」。
 *
 * 效率：只给模型 ~40 首本地预排序后的候选，每首一行短格式；长期画像不带相对时间，
 * 稳定内容放在前面以命中 DeepSeek 前缀缓存。典型输入约 2–3k tokens（v2 约 16k）。
 */
object RadioDjPrompt {
    const val MAX_OUT_OF_POOL = 3
    /** 用户明确说了想听什么时，候选池往往不够贴切，允许模型多补几首它确定存在的歌。 */
    const val MAX_OUT_OF_POOL_WITH_STEER = 5

    fun maxOutOfPool(request: RadioRecommendationRequest): Int =
        if (request.context.steer != null) MAX_OUT_OF_POOL_WITH_STEER else MAX_OUT_OF_POOL

    fun system(batchSize: Int, maxOutOfPool: Int = MAX_OUT_OF_POOL): String = """
        你是一位懂用户的私人电台 DJ。任务：先判断用户此刻想听什么，再从候选中挑出接下来最可能被完整听完的 $batchSize 首歌，按播放顺序排列。
        判断依据优先级：用户明确诉求 > 最近 3 小时的完整听完与早跳 > 最近搜索 > 长期口味 > 新鲜感。
        规则：
        1. 早跳（不到 30 秒就切）表示方向不对：避开同歌手、同风格，换一个用户长期口味内的方向。
        2. 完整听完、收藏、重播表示方向正确：延续风格与情绪，但不要只放同一位歌手；同一歌手最多 2 首且不相邻。
        3. 歌曲之间情绪和能量要顺滑衔接，不要从安静钢琴突然跳到劲爆舞曲。
        4. 在不偏离诉求的前提下，约三分之一给用户没听过的歌手（候选标注「新歌手」），用户要求熟悉时除外。
        5. 候选已排除近期听过、跳过和放不了的歌，优先从候选里选。最多补充 $maxOutOfPool 首候选外你确定真实存在的歌（准确歌名 + 主唱），不确定就不补。
        6. 不选翻唱、DJ 版、伴奏、片段，除非用户诉求就是这些。
        只输出 JSON，不要 Markdown：
        {"intent":"不超过14个字，概括用户此刻想听的","picks":[{"id":"c3","r":"不超过12个字的理由"},{"t":"歌名","a":"歌手","r":"理由"}]}
    """.trimIndent()

    fun user(request: RadioRecommendationRequest, shortlist: List<RadioCandidate>): String {
        val context = request.context
        val now = request.nowMs
        return buildString {
            // —— 稳定部分（命中前缀缓存）——
            appendLine("【长期口味】")
            val liked = request.tasteProfile.artists
                .filter { it.name.isNotBlank() && it.positiveScore > it.negativeScore }
                .sortedByDescending { it.positiveScore - it.negativeScore }
                .take(14)
                .joinToString("、") { it.name.split(',', '，').first().trim() }
            appendLine("常听：${liked.ifBlank { "样本不足" }}")
            val disliked = request.tasteProfile.artists
                .filter { it.name.isNotBlank() && it.negativeScore > it.positiveScore + 1 }
                .take(6)
                .joinToString("、") { it.name }
            if (disliked.isNotBlank()) appendLine("不太接受：$disliked")
            if (request.favoriteSample.isNotEmpty()) {
                appendLine("收藏样本：" + request.favoriteSample.take(12).joinToString("；") { "${it.title}-${it.artist.take(24)}" })
            }
            appendLine()
            // —— 动态部分 ——
            appendLine("【用户明确诉求】")
            val steer = context.steer
            appendLine(if (steer != null) "${steer.prompt}（${ago(steer.setAtMs, now)}设置，最高优先级）" else "无，请根据最近收听判断")
            appendLine()
            appendLine("【最近 3 小时】")
            appendLine("完整听完：" + context.recentCompletions.joinToString("；") { "${it.title}-${it.artist.take(24)}(${ago(it.timestampMs, now)})" }.ifBlank { "无" })
            appendLine("早跳：" + context.recentEarlySkips.joinToString("；") { "${it.title}-${it.artist.take(24)}" }.ifBlank { "无" })
            if (context.recentSearches.isNotEmpty()) {
                appendLine("最近搜索：" + context.recentSearches.joinToString("、") { query ->
                    context.searchTimes[query]?.let { "$query(${ago(it, now)})" } ?: query
                })
            }
            val rejected = request.rejectedArtistKeys
            if (rejected.isNotEmpty()) appendLine("当前排斥的歌手：" + rejected.joinToString("、"))
            appendLine(
                "本次电台：已播 ${request.sessionPlayedCount} 首" +
                    if (request.consecutiveEarlySkips >= 2) "，刚刚连续早跳 ${request.consecutiveEarlySkips} 首，必须换方向" else "",
            )
            appendLine()
            appendLine("【候选】编号 歌名 - 歌手 | 来源 | 熟悉度")
            shortlist.forEachIndexed { index, candidate ->
                append("c").append(index + 1).append(' ')
                append(candidate.track.title.take(40)).append(" - ").append(candidate.track.artist.take(30))
                append(" | ").append(candidate.sources.joinToString("/") { RadioSources.label(it) })
                if (candidate.seedTitle.isNotBlank()) append(":").append(candidate.seedTitle.take(16))
                append(" | ").append(candidate.familiarity)
                appendLine()
            }
        }.trim()
    }

    fun parse(content: String): RadioDjResult {
        val normalized = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = normalized.indexOf('{')
        val end = normalized.lastIndexOf('}')
        require(start >= 0 && end > start) { "模型没有返回 JSON" }
        val root = JSONObject(normalized.substring(start, end + 1))
        val items = root.optJSONArray("picks") ?: root.optJSONArray("recommendations")
            ?: throw IllegalArgumentException("模型返回缺少 picks")
        val picks = buildList {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val id = item.optString("id").ifBlank { item.optString("candidateId") }.trim()
                val title = item.optString("t").ifBlank { item.optString("title") }.trim()
                val artist = item.optString("a").ifBlank { item.optString("artist") }.trim()
                val reason = item.optString("r").ifBlank { item.optString("reason") }.trim().take(30)
                if (id.isBlank() && (title.isBlank() || artist.isBlank())) continue
                add(RadioDjPick(candidateId = id, title = if (id.isBlank()) title else "", artist = if (id.isBlank()) artist else "", reason = reason))
            }
        }
        return RadioDjResult(intent = root.optString("intent").trim().take(20), picks = picks)
    }

    fun candidateIndex(id: String): Int? = id.trim().removePrefix("c").removePrefix("C").toIntOrNull()?.minus(1)

    private fun ago(timestampMs: Long, nowMs: Long): String {
        val minutes = ((nowMs - timestampMs).coerceAtLeast(0) / 60_000L)
        return when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "${minutes}分钟前"
            else -> "${minutes / 60}小时前"
        }
    }
}
