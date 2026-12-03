package com.twocents.player.ui

import com.twocents.player.data.AiRecommendedTrack

data class AiSettingsUiState(
    val isVisible: Boolean = false,
    val endpoint: String = "",
    val model: String = "",
    val accessKey: String = "",
    val lastFmApiKey: String = "",
) {
    val isConfigured: Boolean
        get() = endpoint.isNotBlank() && model.isNotBlank() && accessKey.isNotBlank()

    fun missingFields(): List<String> {
        return buildList {
            if (endpoint.isBlank()) add("接口地址")
            if (model.isBlank()) add("模型名")
            if (accessKey.isBlank()) add("Access Key")
        }
    }
}

data class AiRecommendationUiState(
    val isActive: Boolean = false,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val tracks: List<AiRecommendedTrack> = emptyList(),
    val errorMessage: String? = null,
    val statusLabel: String? = null,
    val isDegraded: Boolean = false,
    val sourceFavoriteCount: Int = 0,
    val suggestionCount: Int = 0,
    val skippedCount: Int = 0,
    val feedbackNotice: AiFeedbackNotice? = null,
    /** 用户当前选择的收听诉求（预设或自定义），null 表示「懂我」自动判断。 */
    val steerLabel: String? = null,
)

data class AiFeedbackNotice(
    val id: Long,
    val trackId: String,
    val message: String,
)
