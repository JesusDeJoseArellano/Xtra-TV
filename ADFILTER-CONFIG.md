# Ad blocking and Twitch settings file

The app downloads [`adfilter-config.json`](adfilter-config.json) from this repository at most every 6 hours (and when it starts) and caches it. Edit the file on GitHub and the app picks it up without a new release. A value that is missing, has the wrong type or is out of range keeps the built-in default, so a typo can't break the app. The download address can be changed (or emptied to use only the built-in values) in Settings > Playback > Ad blocking settings file.

## Ad blocking

| Key | Default | What it does |
|---|---|---|
| `adSignifiers` | `["stitched"]` | Text in a playlist that marks an ad break. Don't add `twitch-trigger` or `twitch-maf-ad`: they also appear without ads. |
| `adTitlePattern` | `^[A-Za-z][\\w.-]*\\|` | Segment title of an ad when there's no marker (`DCM\|…`, `Amazon\|…`). Must not match `live`. |
| `backupTypes` | embed, popout, mobile_web (web), autoplay (android), picture-by-picture (web) | `[player type, platform]` pairs tried for an ad-free copy. |
| `prerollTypes` | `[["site", "ps4"]]` | Extra types tried first on pre-rolls only. |
| `wholeBreakTypes` | autoplay, picture-by-picture | Types whose ad-laden session is kept for the whole break. |
| `startTypes` | popout (web), site (ps4), embed (web) | `[platform, player type]` pairs tried when a stream opens. |
| `sessionHoldMs` | `60000` | How long another ad-laden backup session is kept before a new token (5000-600000). |
| `searchBudgetMs` | `2000` | How long a playlist refresh waits for the backup search (200-10000). |
| `minLiveTail` | `2` | Live segments needed after the ads to play Twitch's own stream (1-10). |
| `archiveFill` | `true` | Fill breaks without a backup from the live archive (VOD). |
| `archiveSegments` | `6` | Archive segments offered per refresh (1-30). |
| `cushionMs` | `8000` | Extra delay behind live with "Smoother ad breaks" on (2000-30000). |

### Combined method (the default)

`adSignifiers` above also applies; the other keys above are for the classic method. When every session has an ad, the combined method also uses the ad break proxy and the live archive settings from Settings › Playback.

| Key | Default | What it does |
|---|---|---|
| `consensusStandbyTypes` | `[["popout", "web"], ["embed", "web"]]` | `[player type, platform]` of the signed-out backup sessions kept from the start (at most 4). |
| `consensusSpareTypes` | `[["site", "ps4"], ["mobile_web", "web"], ["autoplay", "android"]]` | Sessions added one at a time while every session has an ad for 4 seconds, after the ad break proxy if one is set (at most 4). Dropped 2 minutes after the break. `autoplay` is 360p only. |
| `consensusFetchBudgetMs` | `1500` | How long a playlist refresh waits for the backup sessions' playlists (200-5000). A slower one is used at the next refresh. |
| `consensusMaxWaitMs` | `8000` | How long to wait for a backup session that's behind before leaving a moment out (1000-30000). |

## Twitch query hashes (`gqlHashes`)

The app asks Twitch for data with "persisted queries", identified by a hash built into the app. When Twitch changes one of these queries, its old hash stops working: for `PlaybackAccessToken`, no stream or video loads at all. To fix it without a new release, add the operation name and its new hash:

```json
"gqlHashes": {
  "PlaybackAccessToken": "<new 64-character hash>"
}
```

The new hash can be found in the requests of the Twitch website (browser developer tools, Network tab, `gql.twitch.tv` requests: `extensions.persistedQuery.sha256Hash` next to the `operationName`), or in the release notes of other Twitch clients. Only operations listed here are changed; leave the object empty otherwise.

Client IDs are deliberately not in this file: logins belong to the client ID they were made with, so changing one would sign you out.

### Operations the app uses, with their built-in hashes

| Operation | Built-in hash |
|---|---|
| `PlaybackAccessToken` | `ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9` |
| `AvailableEmotesForChannelPaginated` | `6c45e0ecaa823cc7db3ecdd1502af2223c775bdcfb0f18a3a0ce9a0b7db8ef6c` |
| `BitsConfigContext_Channel` | `d897953c76165a0d2a12b57c9c013a77b3cf02b5c153645e1e1631f763bf1eb5` |
| `BitsConfigContext_Global` | `6a265b86f3be1c8d11bdcf32c183e106028c6171e985cc2584d15f7840f5fee6` |
| `BrowsePage_AllDirectories` | `2f67f71ba89f3c0ed26a141ec00da1defecb2303595f5cda4298169549783d9e` |
| `BrowsePage_Popular` | `fb60a7f9b2fe8f9c9a080f41585bd4564bea9d3030f4d7cb8ab7f9e99b1cee67` |
| `ChannelClipCore` | `a33067cdf92191dccfb53aa86f878a2c271e6a3587a6731dc8275e5751dd133f` |
| `ChannelFollows` | `eecf815273d3d949e5cf0085cc5084cd8a1b5b7b6f7990cf43cb0beadf546907` |
| `ChannelPointsContext` | `33884dcfeab64eb44c2d61255145643cf69ea993e0c6c2ecb0fa46238586a111` |
| `ChatClip` | `9aa558e066a22227c5ef2c0a8fded3aaa57d35181ad15f63df25bff516253a90` |
| `ChatList_Badges` | `dd0997370fb7ca288bc52a96a9a7e3222c75c4a9a9b03df17d779666f07f7529` |
| `Chat_BanUserFromChatRoom` | `d7be2d2e1e22813c1c2f3d9d5bf7e425d815aeb09e14001a5f2c140b93f6fb67` |
| `Chat_UnbanUserFromChatRoom` | `bee22da7ae03569eb9ae41ef857fd1bb75507d4984d764a81fe8775accac71bd` |
| `Chat_UpdateChatColor` | `0371259a74a3db4ff4bf4473d998d8ae8e4f135b20403323691d434f2790e081` |
| `ClaimCommunityPoints` | `46aaeebe02c99afdf4fc97c7c0cba964124bf6b0af229395f1f6d1feed05b3d0` |
| `ClipsCards__Game` | `2211af9c7b963fa324a7ca1b2e2b5ad823c1cee5a73adcd8220b6eba10776e20` |
| `ClipsCards__User` | `b06901ff6be502ab854ac2ceb8462a6b3bee2d76c750c20cbecb4907273bd2aa` |
| `CommunityTab` | `2e71a3399875770c1e5d81a9774d9803129c44cf8f6bad64973aa0d239a88caf` |
| `DirectoryPage_Game` | `76cb069d835b8a02914c08dc42c421d0dafda8af5b113a3f19141824b901402f` |
| `DirectoryVideos_Game` | `d3f2564d36b095cb5bbe78a66b7f9d0618934fa3f49f5b9321d29c41cd0d2d0c` |
| `EmoteCard` | `65ac84241dfe071efc00be7aebcc4064eec8164acb477a2e4a06e56dceb66013` |
| `FilterableVideoTower_Videos` | `53dc989e1d3cc360f7e4868c88eaaf37e06495b1d58c91c435e9e83643bb8c5c` |
| `FollowButton_FollowUser` | `800e7346bdf7e5278a3c1d3f21b2b56e2639928f86815677a7126b093b2fdd08` |
| `FollowButton_UnfollowUser` | `f7dae976ebf41c755ae2d758546bfd176b4eeb856656098bb40e0a672ca0d880` |
| `FollowGameButton_FollowGame` | `b846b65ba4bc9a3561dbe2d069d95deed9b9e031bcfda2482d1bedd84a1c2eb3` |
| `FollowGameButton_UnfollowGame` | `811e02e396ebba0664f21ff002f2eff3c6f57e8af9aedb4f4dfa77cefd0db43d` |
| `FollowedVideos_CurrentUser` | `f2c1304cb0c2c46436ca48778c5b17d486750d7beeabe3bb9719fc47d765f2c8` |
| `FollowingGames_CurrentUser` | `f3c5d45175d623ed3d5ff4ca4c7de379ea6a1a4852236087dc1b81b7dbfd3114` |
| `FollowingLive_CurrentUser` | `de3e2d0230fdb0a1da1e91e535ad839ddedaecc2c9c462c1d35d97e7b0b425ae` |
| `JoinRaid` | `c6a332a86d1087fbbb1a8623aa01bd1313d2386e7c63be60fdb2d1901f01a4ae` |
| `LiveNotificationsToggle_ToggleNotifications` | `2319a2486246f63b13ffc0d1c317c89df177150185352791a81eb7bced0128a1` |
| `ModUser` | `46da4ec4229593fe4b1bce911c75625c299638e228262ff621f80d5067695a8a` |
| `Mods` | `cb912a7e0789e0f8a4c85c25041a08324475831024d03d624172b59498caf085` |
| `SearchCategoryTags` | `b4cb189d8d17aadf29c61e9d7c7e7dcfc932e93b77b3209af5661bffb484195f` |
| `SearchFreeformTags` | `8bc91a618bb5f0c5f9bc19195028c9f4a6a1b8651cf5bd8e4f2408124cdf465a` |
| `SearchResultsPage_SearchResults` | `7f3580f6ac6cd8aa1424cff7c974a07143827d6fa36bba1b54318fe7f0b68dc5` |
| `SendAnnouncementMessage` | `f9e37b572ceaca1475d8d50805ae64d6eb388faf758556b2719f44d64e5ba791` |
| `SetFollowersOnlyModeSetting` | `0ee2e448691c84b4be72bcd1ae6c51fcf512414fe372e502fe67d3c7eaf8da31` |
| `SetSlowModeSetting` | `8cf824c7fbe97e1fbde96125bffabd5b315b7f370c2ddae317f058a7b9b1c57d` |
| `SideNav` | `b9660765905e84e7b6a1ed18937b49ef0569e9b2a1c8f7a40a1bf289fbe2ced6` |
| `TagHandlerTag` | `bb28b8b7b08b55ce39d25ba8bfb0aa6c9fad53b8a89f8b4377f59db405c3fb26` |
| `UnVIPUser` | `2ce4fcdf6667d013aa1f820010e699d1d4abdda55e26539ecf4efba8aff2d661` |
| `UnmodUser` | `1ed42ccb3bc3a6e79f51e954a2df233827f94491fbbb9bd05b22b1aaaf219b8b` |
| `UpdateChatSettings` | `6d8b11f4e29f87be5e2397dd54b2df669e9a5aacd831252d88b7b7a6616dc170` |
| `UseViewCount` | `00b11c9c428f79ae228f30080a06ffd8226a1f068d6f52fbc057cbde66e994c2` |
| `VIPUser` | `e8c397f1ed8b1fdbaa201eedac92dd189ecfb2d828985ec159d4ae77f9920170` |
| `VIPs` | `612a574d07afe5db2f9e878e290225224a0b955e65b5d1235dcd4b68ff668218` |
| `VideoAccessToken_Clip` | `c5ca7c4143e42f257b91b97b37fbb19206460f42f564a02095bb504fd0a31af8` |
| `VideoCommentsByOffsetOrCursor` | `b70a3591ff0f4e0313d126c6a1502d79a1c02baebb288227c582044aa76adf6a` |
| `VideoMarkersChatCommand` | `c65f8b33e3bcccf2b16057e8f445311d213ecf8729f842ccdc71908231fa9a78` |
| `VideoPlayer_ChapterSelectButtonVideo` | `71835d5ef425e154bf282453a926d99b328cdc5e32f36d3a209d0f4778b41203` |
| `chatCancelRaid` | `c388b89e7616a11a8a07b75e3d7bbe7278d37c3c46f43d7c8d4d0262edc00cd9` |
| `chatCreateRaid` | `f4fc7ac482599d81dfb6aa37100923c8c9edeea9ca2be854102a6339197f840a` |
| `sendChatMessage` | `0435464292cf380ed4b3d905e4edcb73078362e82c06367a5b2181c76c822fa2` |
