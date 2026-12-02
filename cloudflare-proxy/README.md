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

The relay token is not included in the Android app by default. Enter the same token in Settings on each client that uses this relay. Do not put the token in a URL.

The relay only accepts known provider and media domains. If a provider starts using a new CDN, add its exact parent hostname to `EXTRA_ALLOWED_HOSTS` in the Pages environment, as a comma-separated list. Do not add broad unrelated domains.

## App setup

After Pages deploys, set the token in the Production environment and enter the relay URL and token in the app's Settings. Leave both fields blank to use direct playback. The relay handles HLS/MP4 media requests; catalogue and source resolution remain on the device.

## Request shape

```text
GET /api/proxy?url=<encoded-https-media-url>&referer=<encoded-provider-page>
Authorization: Bearer <PROXY_TOKEN>
Range: bytes=0-
```

HLS variant playlists, segments, and key URLs are rewritten when their destination host is on the allowlist. Media requests keep `Range` and `If-Range` headers so seeking works.
