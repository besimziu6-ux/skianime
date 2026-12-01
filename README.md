<div align="center">

# skianime

An Android app for finding anime, keeping a watchlist, and watching episodes.

[![status](https://img.shields.io/badge/status-early%20development-orange)](#roadmap)

</div>

## What it does

Browse the current season from AniList, search for a title, read the details, then play an episode. AniList and MyAnimeList accounts are optional and only needed for list tracking.

Everything runs on the device. There is no backend and no bundled API keys. Tokens are pasted in Settings and stored in app preferences.

## Features

- Seasonal charts from AniList, sorted by popularity
- Trending spotlight carousel with the top 5 shows, auto-advancing
- Full catalogue browser with endless scrolling
- Weekly airing calendar grouped by day
- Search across AniList's catalogue
- Detail screen with cover, score, genres, and synopsis
- Episode list resolved on device from AniZone, with AniHQ as a fallback
- HLS playback with ExoPlayer, including a subtitle picker
- Continue watching, resume position, playback speed, and next episode
- Track a title on AniList or MyAnimeList
- New episode notifications for shows on your AniList watching list
- Material 3 UI with light, dark, and system theme modes, plus Material You dynamic color on Android 12+
- Player opens in landscape and hides system bars while it runs
- Subtitle picker with an off switch, defaulting to the English track

## Build

Requirements: JDK 17 or newer, Android SDK 36. The app runs on Android 7.1 (API 25) and up, and targets API 36.

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The SDK path is read from `local.properties` (not committed):

```
sdk.dir=/path/to/Android/Sdk
```

## Accounts

Both services are optional. Add a token in the Settings tab and the app checks it against the API.

- AniList: create a client at https://anilist.co/settings/developer, complete the OAuth flow, paste the access token.
- MyAnimeList: create an app at https://myanimelist.net/apiconfig, complete the OAuth flow, paste the access token. MAL tokens expire after roughly a month.

Tracking uses the service you pick in the "Add to list" dialog. AniList entries use the AniList id. MAL entries use the `idMal` field returned by AniList, so the title needs a MAL mapping.

## Playback

`AniZoneProvider` searches AniZone by title, matches the best result, reads the show page, and pulls the HLS manifest and subtitle tracks out of the player payload. If that fails, `AniHqProvider` searches AniHQ through its WordPress AJAX endpoint, resolves the series post, reads the episode list, and falls back to the episode's embedded player.

AniZone streams play through ExoPlayer with the page sent as `Referer`. Subtitles are attached as separate side-loaded tracks using the same headers, so ASS and SSA files render with their original styling. AniHQ often serves a VOE embed, which needs a browser, so those episodes open in an in-app WebView. AniCrush is not implemented yet.

Streams come from third-party sites. If their markup changes, episode resolution breaks until the provider is updated.

## Notifications

The app schedules a WorkManager check every 6 hours. With an AniList token set, it reads your current and repeating list entries, compares the next airing episode with your progress, and posts a notification when exactly the next episode is out. Toggle this in Settings or run a check immediately with "Check now".

Notifications need the Android 13+ permission, which the app asks for on first launch.

## Project layout

```
app/src/main/java/com/skianime/app/
  data/
    AniListApi.kt        GraphQL queries, list mutations, viewer check, airing list
    MalApi.kt            MAL list updates and viewer check
    AniZoneProvider.kt   title match, episode scrape, HLS extraction
    AniHqProvider.kt     WordPress search, episode list, embed fallback
    AnimeRepository.kt   ties the providers together
    SettingsStore.kt     token and notification storage
    EpisodeNotifier.kt   new episode checks and notifications
  ui/
    HomeScreen.kt        spotlight, continue watching, seasonal grid
    CatalogScreen.kt     full catalogue with endless scrolling
    CalendarScreen.kt    weekly airing schedule
    SearchScreen.kt      search
    DetailScreen.kt      info, episodes, watched marks, tracking dialog
    PlayerScreen.kt      ExoPlayer, subtitles, speed, WebView fallback
    SettingsScreen.kt    tokens, theme, notifications
```

## Roadmap

- [x] Android project and Material 3 shell
- [x] AniList browsing and search
- [x] AniZone episode and stream resolution
- [x] AniHQ fallback provider
- [x] AniList and MAL list tracking
- [x] Trending spotlight carousel
- [x] New episode notifications
- [x] Catalogue and airing calendar
- [x] Continue watching and episode progress
- [ ] In-app OAuth flows
- [ ] AniCrush fallback
- [ ] Tablet layout

## License

TBD.
