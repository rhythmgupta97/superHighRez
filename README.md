# AI Video Upscaler (Android Java)

A complete, ready-to-build native Android application written in **Java** that upscales videos by 2x resolution, enhances edge details, preserves the original audio track, and saves the output MP4 to the device gallery (`Movies/AIVideoUpscaler`).

Includes a **GitHub Actions CI workflow** (`.github/workflows/android-build.yml`) so you can push this repository directly to GitHub and automatically compile a downloadable `app-debug.apk` in the cloud without needing Android Studio locally.

## Features
- **Native Android Media Pipeline:** Uses `MediaMetadataRetriever`, `MediaCodec` (H.264 hardware encoder), `MediaExtractor`, and `MediaMuxer` to decode, upscale, and re-encode video with original audio.
- **Dual Upscaling Engine (`SuperResolutionEngine.java`):**
  1. **TensorFlow Lite Neural Mode:** Automatically loads `app/src/main/assets/esrgan.tflite` if present.
  2. **Built-in Fast Detail Enhancer:** Works out of the box with zero external model downloads using Bicubic interpolation + Unsharp Mask edge sharpening.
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
