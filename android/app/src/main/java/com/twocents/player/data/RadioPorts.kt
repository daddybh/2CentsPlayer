package com.twocents.player.data

interface RadioCandidateSource {
    suspend fun requestRadioCandidates(
        settings: AiServiceConfig,
        request: RadioRecommendationRequest,
    ): List<AiSuggestedTrack>
}

interface RadioTrackLookup {
    suspend fun findBestMatchTrack(
        title: String,
        artist: String = "",
    ): Track?

    suspend fun resolvePlayableTracks(tracks: List<Track>): List<Track>
}
