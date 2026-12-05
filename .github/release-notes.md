Connect AniList and MyAnimeList directly from Settings through your browser. Sign in to your own account, approve access, and return to Skianime without registering an API application or copying tokens.

- Add Connect, Reconnect, and Disconnect controls with account validation, callback state checks, and MAL PKCE.
- Encrypt account tokens with Android Keystore and exclude them from backups. Migrate existing tokens from general settings.
- Renew MAL tokens automatically and retain manual token entry for TVs without a browser.
- Preserve watched progress when changing list status. Marking Completed sets the episode count only when known.
- Keep public anime browsing available when an account token expires.
- Fix automatic source quality requests being rejected by the source server.

Android builds and tests run through GitHub Actions. Real browser authorization with the registered accounts still needs a device sign-in check.
