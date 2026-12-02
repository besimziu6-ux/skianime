# Build Skianime's source proxy

You are implementing a server-side anime source resolver and media relay for the Skianime Android app. Inspect the server repository and preserve its existing framework and deployment setup. Do not assume the app or this source repository is checked out beside the server.

## Purpose

The TV app can crash or wait too long while resolving provider pages on a small Android device. Move provider search and stream resolution to this server. The Android client should send anime metadata and receive a short-lived direct stream URL. It can then play that URL through this server's `/api/proxy` media relay.

Use these references:

- Source catalog: `https://raw.githubusercontent.com/yuzono/anime-repo/repo/index.min.json`
- Kotlin extension source: `https://github.com/yuzono/anime-extensions`
- Current Skianime provider examples: AniZone, AniHQ, AniLight, 123Anime, Anikoto, AniCrush, KickAssAnime, and ANV.

The JSON index contains extension metadata and APK locations. It does not contain executable provider code. Do not download or execute extension APKs, and do not claim all catalog entries are supported. Port individual provider behavior from source code into reviewed server-side adapters. Start with AniZone and AnimeOnsen, whose index entries have `nsfw: 0` and `torrent: 0`. AniHQ is marked `nsfw: 1`; leave it disabled unless the server has an explicit adult-content policy and the request includes a verified non-adult anime flag.

## API contract

Use JSON, UTF-8, HTTPS in production, and the same bearer token for source endpoints and the media relay. Never accept the token in a URL.

### Health

`GET /api/health`

Return `200` with `{"ok":true,"configured":true}` when required configuration is present. Do not reveal secrets or provider credentials.

### Provider catalog

`GET /api/v1/providers`

Return supported providers only. Each item must include `id`, `name`, supported `audio` values, `languages`, and an `implemented` flag. Use the index for display metadata, not as proof that a provider adapter works. Exclude `nsfw != 0` and torrent providers by default. Do not expose APK download links in the client response.

Example:

```json
{
  "providers": [
    {
      "id": "anizone",
      "name": "AniZone",
      "audio": ["sub", "dub"],
      "languages": ["all"],
      "implemented": true
    }
  ]
}
```

### Resolve an episode

`POST /api/v1/resolve`

Request:

```json
{
  "anime": {
    "anilistId": 16498,
    "malId": 1,
    "titles": ["Example English title", "Example Romaji title"],
    "year": 2013,
    "format": "TV"
  },
  "episode": 1,
  "audio": "sub",
  "quality": "720p",
  "providerId": null,
  "excludeProviderIds": []
}
```

`providerId` may be null for automatic resolution or a supported provider ID for a pinned lookup. Return one usable direct stream, or a typed error. Preserve audio preference; never return a known dub stream for a sub request or vice versa.

Success response:

```json
{
  "provider": {"id": "anizone", "name": "AniZone"},
  "stream": {
    "url": "https://media.example/video.m3u8?short-lived-signature=...",
    "pageUrl": "https://provider.example/anime/example/1",
    "kind": "hls",
    "audio": "sub",
    "qualities": ["720p", "480p"],
    "subtitles": [
      {"url": "https://media.example/en.vtt", "label": "English", "language": "en", "isDefault": false, "format": "vtt"}
    ],
    "expiresAt": "2026-12-02T18:30:00Z"
  }
}
```

`kind` is `hls` or `progressive`. `subtitles` may be empty. Return provider-facing referer information as `pageUrl`; the client needs it for the media relay. Do not return cookies, authorization headers, source tokens, stack traces, or debug HTML. Treat stream URLs as secrets and redact their query strings from logs.

Use stable error codes and ordinary HTTP status codes:

```json
{"error":{"code":"NO_STREAM","message":"No compatible stream was found","retryable":true}}
```

Use `400` for invalid input, `401` for a missing/invalid bearer token, `404` for an unsupported provider or episode, `429` for rate limiting, and `502` when providers fail. Error messages must not include signed URLs, tokens, or raw HTML.

### Media proxy

`GET` and `HEAD /api/proxy?url=<encoded-https-url>&referer=<encoded-provider-page>`

The client uses this route to fetch the stream returned by `/api/v1/resolve`. Implement streaming passthrough for progressive media, byte-range requests, and HLS playlist rewriting. Keep the original media origin available to the upstream provider through the correct `Referer` and `Origin` headers.

For HLS, rewrite every URI that can fetch media: variant playlists, segments, `URI=` attributes (including keys, maps, media renditions, and I-frame playlists), and relative paths. Rewritten URLs must stay on this server and carry the original upstream URL and referer as encoded query parameters. Preserve `Range`, `If-Range`, `Content-Range`, `Content-Length`, `Accept-Ranges`, and relevant content types. Stream segment bodies instead of buffering them in memory. Limit playlist size and redirect count.

## Provider resolution and speed

- Start with explicit, tested AniHQ and AniZone adapters based on the linked Kotlin extensions. Follow each site's real search, episode, server, audio, and HLS flows. Do not copy the extension APK runtime into this server.
- Automatic lookup may race at most two providers at once. Cancel losing requests when a direct HLS/MP4 result is ready.
- Set a per-provider deadline of about 7 seconds and an overall resolve deadline of about 15 seconds. A timeout on one provider must not block trying the next provider.
- Cache provider metadata and anime/episode search results briefly. Do not cache signed stream URLs beyond their reported expiry; prefer no stream cache if expiry is unknown.
- Bound concurrency, response-body size, redirects, and parsing work. Support subtitles and quality selection without fetching every quality's media segments.
- Keep the provider adapter API small so additional sources can be added independently.

## Security and reliability

- Require `Authorization: Bearer <SOURCE_PROXY_TOKEN>` on `/api/v1/*` and `/api/proxy`. Configure the token only through server secrets/environment. Never log it or accept it as a query parameter.
- Prevent SSRF. Accept only HTTPS URLs, reject credentials, IP literals, private/link-local/loopback destinations, and unexpected ports. Validate every redirect target and every HLS child URL. Use exact provider and media-host allowlists; add a CDN only after confirming a supported extractor returns it.
- Do not let the caller supply arbitrary upstream headers. Construct a small fixed set of safe headers and provider referers server-side.
- Enforce request timeouts, rate limits, request-size limits, and response-size limits. Return CORS headers only if the Android/web client needs them.
- Do not fetch or return adult (`nsfw`) or torrent sources by default. Do not silently enable them from catalog metadata.
- Log provider ID, elapsed time, outcome code, and request correlation ID. Redact full URLs, query strings, tokens, cookies, and HTML.
- If no safe stream is found, return a clear retryable error. Never return an embed page as if it were a playable HLS/MP4 stream.

## Integration notes for the Android app

The app currently has native provider implementations in `app/src/main/java/com/skianime/app/data/AnimeRepository.kt`, playback models in `Models.kt`, and a generic playback relay URL setting that expects `/api/proxy`. Keep the server response compatible with the success object above so an Android adapter can map it to `EpisodeSources`:

- `hls` -> `PlaybackKind.HLS`
- `progressive` -> `PlaybackKind.PROGRESSIVE`
- provider `id` -> provider selection/status ID
- `stream.url`, `pageUrl`, `qualities`, `audio`, and `subtitles` -> matching `EpisodeSources` fields

The Android client will send bearer authorization to the media relay and preserve the provider page as referer. The server must not require Android to execute provider scraping code. Do not change the API contract without updating the integration documentation and sample responses.

## Deliverables

1. Implement the routes and the initial AniZone/AnimeOnsen adapters in the server's existing framework.
2. Add a concise deployment guide listing required environment variables, routes, and a sample Android configuration. Never include a real token.
3. Add automated tests for authentication, input validation, timeout/cancellation, audio matching, HLS rewriting (relative URLs, keys, maps, renditions), byte ranges, unsafe redirects, and unsupported providers.
4. Run the server test suite and report which providers are implemented and tested. Do not call an untested provider supported.
