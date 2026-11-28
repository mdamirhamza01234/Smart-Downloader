# Smart Downloader

Paste a link (YouTube, Instagram, Facebook, X, Snapchat, TikTok …) → platform is detected → choose Video or Audio → choose quality → Download.

## Android app
The engine (yt-dlp + ffmpeg) runs on the phone itself, no server needed.
Every push to `main` builds the APK via GitHub Actions and publishes it here:

`https://github.com/mdamirhamza01234/Smart-Downloader/releases/latest/download/SmartDownloader.apk`

- Files are saved to `Download/SmartDownloader`.
- You can also use *Share → Smart Downloader* from other apps.
- Needs Android 10 or newer.

## Website
`index.html` also works on its own in a browser, but a browser cannot fetch videos by itself.
Put the link of a Cobalt-compatible download engine in `const API` at the top of the script.

`index.html` is the single source for both: the Actions workflow copies it into the app.
