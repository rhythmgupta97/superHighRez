# AI Video Upscaler (Android Java)

A complete, ready-to-build native Android application written in **Java** that enhances video, offers 720p, 1080p, 2K, and 4K output options, and saves the output MP4 to the device gallery (`Movies/AIVideoUpscaler`).

Includes a **GitHub Actions CI workflow** (`.github/workflows/build.yml`) that compiles a downloadable `app-debug.apk`.

## Features
- **Tabbed, compact interface:** Use separate non-scrolling Videos, Enhance, Queue, and Preview screens.
- **Batch processing:** Select multiple videos, add more while processing, and run them sequentially. Canceling a job removes its temporary output; abandoned temporary files are cleaned up on startup.
- **App introduction:** `app/src/main/res/raw/intro.mp4` plays once at launch and fades into the home screen.
- **Native Android Media Pipeline:** Uses `MediaMetadataRetriever`, `MediaCodec` (H.264 hardware encoder), `MediaExtractor`, and `MediaMuxer` to decode, upscale, and re-encode video with original audio.
- **AI upscaling:** Uses the Real-ESRGAN General x4v3 ONNX model, attempts NNAPI with FP16, and falls back to CPU if NNAPI session creation is unsupported. Input and YUV buffers are reused between frames to reduce allocation overhead.
- **Live preview:** Shows the latest enhanced frame while the queue is processing.
- **Flexible output quality:** Choose 720p, 1080p, 2K (1440p), or 4K (2160p) and see an approximate processing-time estimate based on the selected video, output quality, and enhancement model. Actual time varies by device.
- **Single working help action:** Export diagnostic logs from the Help button when reporting a problem.
- **Automated GitHub Builds:** Pushing to `main` or `master` triggers GitHub Actions to build `app-debug.apk` and attach it under **Actions -> Artifacts**.

## How to Push to Git & Build
1. Extract this ZIP archive into a local folder.
2. Initialize Git and push to a new GitHub repository:
   ```bash
   git init
   git add .
   git commit -m "Initial commit: Android AI Video Upscaler"
   git branch -M main
   git remote add origin https://github.com/<YOUR_USERNAME>/<YOUR_REPO>.git
   git push -u origin main
   ```
3. Open the **Actions** tab in your GitHub repository to watch the build finish and download `app-debug-apk`.
