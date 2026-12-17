# Xtra TV

<img src="app/src/main/res/drawable-xhdpi/tv_banner.png" alt="Xtra TV" width="320"/>

An **unofficial** fork of [Xtra](https://github.com/crackededed/Xtra), the Twitch player and browser for Android, made for **Android TV and Google TV** and the TV remote.

> Xtra TV is not affiliated with Twitch or with the Xtra developers. Please don't report Xtra TV problems to the original Xtra project; open an issue here instead.

## What's different from Xtra

**Made for the TV remote**
- Everything works with the D-pad, with clear highlights on the selected button or card, and cards that grow when selected
- Opens straight to Following, with no tab bar (no Games, Popular or Saved tabs)
- Big, easy-to-hit tabs (Live, Channels...): OK on a tab jumps into its list, and Back from a list jumps up to the tabs
- The Live list refreshes by itself every minute and when you come back to it
- No picture-in-picture: leaving the app stops the floating video window from appearing
- Player: OK or the arrows show the controls, left/right skip back and forward in videos, holding left/right scrubs, Back hides the controls and then closes the player (no small player in the corner)
- Shortcuts: Channel up/down switches between your followed channels that are live, Up toggles chat, Menu opens the player settings

**Easier on a TV**
- Log in by scanning a QR code with your phone, or by entering a short code at twitch.tv/activate (no typing a password with the remote)
- Voice search with the remote's search button, and searches from the Google Assistant
- A row of your followed channels that are live on the Android TV home screen (classic Android TV launcher; Google TV doesn't show app rows)
- No tags on stream and category cards (Settings › UI › Show tags turns them back on)
- Live chat waits for the video, so it doesn't spoil what's about to happen (Settings › Chat › Keep chat in sync with the video)
- Larger chat that is read-only by default (the chat input button shows the text box), and 3 columns of streams
- Auto quality stays at the best quality instead of dropping when the connection seems slow (Settings › Player › Keep Auto quality at the highest)

**Twitch Drops** (Settings › Playback › Earn drops, on by default; needs a login)
- While a stream with drops plays, Xtra TV lets Twitch know you're watching, the same way [TwitchDropsMiner](https://github.com/DevilXD/TwitchDropsMiner) does, so drops progress even while ads are blocked
- Finished drops are claimed automatically, and the Drops button (gift icon) on the Following screen shows your progress with a Claim button
- If drops don't progress, turn on Settings › Playback › Show ads on streams with drops
- Link your game accounts at [twitch.tv/drops/campaigns](https://www.twitch.tv/drops/campaigns) first; most campaigns need it

**Channel points** (Settings › Chat › Collect channel points automatically, on by default; needs a login)
- While a live stream plays, Xtra TV earns the regular watch time points and claims the bonus chest automatically, even with chat hidden
- To see a message when a bonus is claimed, turn on Settings › Chat › Notify when earning channel points

**Ad blocking for live streams** (Settings › Playback › Block ads, on by default)
- When a stream opens, Xtra TV picks a Twitch player type that has no ads, which skips most pre-roll ads
- **Combined method** (default, Settings › Playback › Ad blocking method): besides your own session, Xtra TV keeps two signed-out backup sessions of the same stream (the embed player and the PlayStation player, which got far fewer ads than the normal player in tests). The stream is built 2 seconds at a time from whichever session has live video at that moment, matched by Twitch's own segment numbers, so an ad in one session is simply never used. If every session has an ad at the same moment, the classic method's ways out take over: your ad break proxy if you set one, extra sessions (popout, mobile web, Android autoplay), then the broadcast's live recording, played until a session is live again. No ad segment is ever played
- **Classic method**: during an ad break, it switches to an ad-free copy of the same stream and quality and stitches it in, so playback continues without restarting; if there is none, the break is filled from the live archive or a proxy, or the ads are cut out
- Not used together with a custom or stream proxy

Downloading videos for offline viewing and bookmarks are removed.

Xtra TV installs as a separate app (`io.github.jesusdejosearellano.xtratv`), so it can sit next to the official Xtra.

## Download and install on your TV

1. Download **Xtra-TV.apk** from the [latest release](https://github.com/JesusDeJoseArellano/Xtra-TV/releases/tag/latest).
2. Get it onto your TV, for example with the **Send Files to TV** app on your phone and TV, or with the **Downloader** app on the TV.
3. When the TV asks, allow that app to install unknown apps, then open the APK and install it.

The app can also notify you about new versions: Settings › Updates.

## Please note

Blocking ads may go against Twitch's terms of service. Use it at your own risk.

## Building

Releases are built by GitHub Actions on every push to `master` and signed with the Xtra TV key. The keystore and its password are kept only as the `XTRA_TV_KEYSTORE_BASE64` and `XTRA_TV_KEYSTORE_PASSWORD` secrets, not in the repository. Before publishing, the build checks that the APK is signed with the same key as the current release, so it always installs as an update. Local builds without the key are signed with the public debug key.

```
./gradlew assembleRelease
```

## Credits and license

Based on [Xtra](https://github.com/crackededed/Xtra) by its developers and contributors. The ad blocking is ported from [Xtraios](https://github.com/JesusDeJoseArellano/Xtraios), with extra ad markers adapted from [TTV AB](https://github.com/GosuDRM/TTV-AB) (MIT License).

Like Xtra, Xtra TV is licensed under the [GNU Affero General Public License v3.0](LICENSE). The changes made in this fork are listed in its [commit history](https://github.com/JesusDeJoseArellano/Xtra-TV/commits/master).
