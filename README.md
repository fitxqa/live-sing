# Live Sing

Android app for singing karaoke live on TikTok with one phone and wired headphones.

## How it works
- Play a YouTube karaoke video (paste a link, or search and tap a video) or a song file from your phone.
- Your voice comes from the headphone mic. The app adds voice volume and echo and plays it back with the music.
- You hear everything in your headphones.
- TikTok LIVE screen share captures the app's sound (music + voice) and shows the lyrics on screen.
- Key change works for phone songs. You can also load an `.lrc` lyrics file (Tamil supported) for synced lyrics.

## Build the APK (GitHub Actions)
1. Put this project in a GitHub repo (for example `fitxqa/live-sing`). Include the `.github` folder.
2. Pushing to `main` runs the **Build APK** workflow.
3. Open the finished run under **Actions** and download **LiveSing-apk**. It contains `LiveSing.apk`.

## Going live
1. Start a song in Live Sing and tap **Mic ON**.
2. In TikTok: **+ → LIVE → Mobile gaming (screen share) → Go LIVE**.
3. Come back to Live Sing and keep it on screen while you sing.
4. If viewers hear your voice twice, mute the mic inside TikTok LIVE.
