# Skianime stream relay

This Cloudflare Pages Function relays approved HTTPS media requests, preserves byte ranges, and rewrites HLS playlist and key URLs back through the relay. It adds CORS headers to the relay response; it cannot fix a provider outage, wrong audio match, or an expired stream URL.

## Deploy to Pages

Create a Cloudflare Pages project connected to this repository. In Build settings, set the root directory to `cloudflare-proxy`, leave the build command blank, and set the output directory to `public`. `functions/` and `public/_routes.json` are part of the deployment; don't deploy only the static `public` folder. The deployed endpoint will be:

```text
https://<your-project>.pages.dev/api/proxy
```

Check the deployment at `https://<your-project>.pages.dev/api/health`. It returns `configured: true` when the secret is set, without exposing its value.

In Pages > Settings > Variables and Secrets, add `PROXY_TOKEN` as an encrypted secret for Production (and Preview if you use preview deployments). Use a random value, for example:

```sh
openssl rand -hex 32
```

The Android app includes the shared token as a default so users do not need to enter it. The APK and public app source make this token recoverable; it does not identify or authorize individual users. Do not put it in a URL. If you rotate it, update the app default and publish a new APK.

The relay only accepts known provider and media domains. If a provider starts using a new CDN, add its exact parent hostname to `EXTRA_ALLOWED_HOSTS` in the Pages environment, as a comma-separated list. Do not add broad unrelated domains.

## App setup

After Pages deploys, set the same token in the Production environment. The app is preconfigured with the production relay URL and shared token. Clear both relay fields in Settings to use direct playback. The app sends HLS/MP4 playback through the relay while leaving catalogue/source resolution unchanged.

## Request shape

```text
GET /api/proxy?url=<encoded-https-media-url>&referer=<encoded-provider-page>
Authorization: Bearer <PROXY_TOKEN>
Range: bytes=0-
```

HLS variant playlists, segments, and key URLs are rewritten when their destination host is on the allowlist. Media requests keep `Range` and `If-Range` headers so seeking works.
