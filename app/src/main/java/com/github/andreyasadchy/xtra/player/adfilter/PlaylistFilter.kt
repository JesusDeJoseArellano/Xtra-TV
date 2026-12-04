package com.github.andreyasadchy.xtra.player.adfilter

/**
 * Rewrites a live stream's playlists before the player reads them (see [AdFilterDataSource]).
 * Implemented by the classic ad filter ([TwitchAdFilter]) and the consensus ad blocker
 * ([com.github.andreyasadchy.xtra.player.adblock.ConsensusAdBlocker]).
 */
interface PlaylistFilter {
    /** The stream's multivariant playlist, as loaded. */
    fun onMultivariantPlaylist(text: String, url: String)

    /** A media playlist as loaded; returns the playlist to give the player. */
    fun onMediaPlaylist(text: String, url: String): String
}
