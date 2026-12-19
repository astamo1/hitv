# HiTV CloudStream repository

A CloudStream extension for [hitvweb.org](https://hitvweb.org/) (HiTV): K-dramas, TV series, movies and anime.

## What it does

- Home rows: K-Drama, Movies, Western TV, Anime, Trending
- Search: `https://hitvweb.org/search?q=...`
- Details: poster, year, plot, genres, score
- Series: season and episode list from `/series/<slug>/season/<n>`
- Playback: opens the HiTV watch page and collects the stream URLs from it

## Important notes

- **Cloudflare:** hitvweb.org blocks normal HTTP clients. The extension uses
  Cloudstream's built-in `CloudflareKiller`, which solves the challenge in a
  WebView inside the app. It does not work outside the Cloudstream app.
- **Playback is not verified.** The catalog pages (home, search, details,
  episodes) were checked against the live site. The watch page player was not
  available to inspect, so `loadLinks` uses a generic extractor: it looks for
  `<video>`, `<iframe>`, `data-*` stream attributes, and `.mp4` / `.m3u8`
  URLs in the page and its scripts. If HiTV serves streams from a protected
  API, that part needs a small change.

## Build locally

```bash
./gradlew HiTV:make
```

The `.cs3` file appears in `HiTV/build/`.

## Publish as a CloudStream repository

1. Push this project to a new GitHub repository (default branch `main` or `master`).
2. Create an empty branch named `builds` and push it:
   ```bash
   git checkout --orphan builds
   git rm -rf .
   git commit --allow-empty -m "init builds"
   git push origin builds
   git checkout main
   ```
3. GitHub Actions builds the extension on every push and writes `repo.json`,
   `plugins.json` and `HiTV.cs3` to the `builds` branch.
4. Add this URL in Cloudstream → Settings → Extensions → Add repository:
   ```
   https://raw.githubusercontent.com/<your-name>/<your-repo>/builds/repo.json
   ```
