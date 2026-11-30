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
- Search across AniList's catalogue
- Detail screen with cover, score, genres, and synopsis
- Episode list resolved on device from AniZone
- HLS playback with ExoPlayer, including subtitles
- Track a title on AniList or MyAnimeList
- Material 3 UI with Material You dynamic color on Android 12+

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

`AniZoneProvider` searches AniZone by title, matches the best result, reads the episode page, and extracts the HLS manifest. The player sends the page as `Referer`, which the CDN expects.

Streams come from a third-party site. If the markup changes, episode resolution breaks until the provider is updated. There is a fallback hook in the provider for AniCrush, but it is not implemented.

## Project layout

```
app/src/main/java/com/skianime/app/
  data/
    AniListApi.kt        GraphQL queries, list mutations, viewer check
    MalApi.kt            MAL list updates and viewer check
    AniZoneProvider.kt   title match, episode scrape, HLS extraction
    AnimeRepository.kt   ties the three together
    SettingsStore.kt     token storage
  ui/
    HomeScreen.kt        seasonal grid
    SearchScreen.kt      search
    DetailScreen.kt      info, episodes, tracking dialog
    PlayerScreen.kt      ExoPlayer
    SettingsScreen.kt    tokens
```

## Roadmap

- [x] Android project and Material 3 shell
- [x] AniList browsing and search
- [x] AniZone episode and stream resolution
- [x] AniList and MAL list tracking
- [ ] In-app OAuth flows
- [ ] Continue watching and episode progress
- [ ] AniCrush fallback
- [ ] Tablet layout

## License

TBD.
