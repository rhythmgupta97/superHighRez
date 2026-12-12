package com.example.videoupscaler;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Collections;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

public class VideoUpscaleProcessor {

    private static final int TARGET_4K_WIDTH = 3840;
    private static final int TARGET_4K_HEIGHT = 2160;
    private static final int TILE_SIZE = 256;
    private static final int TILE_OVERLAP = 16;
    private static final int AI_SCALE = 4;

    private final Context context;
    private OrtEnvironment ortEnv;
    private OrtSession ortSession;
    private boolean isFloat16Input = false;

    public interface ProgressCallback {
        void onProgress(int percent, String status, Bitmap latestFrame);
    }

    public VideoUpscaleProcessor(Context context) {
        this.context = context;
    }

    public static Uri upscaleVideo(
            Context context,
            Uri inputUri,
            Object engine,
            int scaleFactor,
            boolean useAiModel,
            ProgressCallback callback) throws Exception {

        if (callback != null) {
            callback.onProgress(1, "Preparing output folder...", null);
        }

        File outDir = new File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "AIVideoUpscaler");
        if (!outDir.exists()) {
            outDir.mkdirs();
        }
        File outputFile = new File(outDir, "upscaled_4k_" + System.currentTimeMillis() + ".mp4");

        VideoUpscaleProcessor processor = new VideoUpscaleProcessor(context);
        try {
            processor.upscaleVideoTo4K(inputUri, outputFile, callback);
        } finally {
            processor.close();
        }
        return Uri.fromFile(outputFile);
    }

    public void initModel(ProgressCallback callback) throws Exception {
        if (callback != null) {
            callback.onProgress(2, "Copying 34MB AI model to cache...", null);
        }
        ortEnv = OrtEnvironment.getEnvironment();
        File modelFile = copyAssetToCache("RealESRGAN_x4plus.onnx");

        if (callback != null) {
            callback.onProgress(5, "Compiling neural network on GPU/CPU...", null);
        }
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        try {
            // Try NNAPI first; fall back cleanly to CPU if device NNAPI rejects the graph
            options.addNnapi();
            ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
        } catch (Exception nnapiEx) {
            options.close();
            OrtSession.SessionOptions cpuOptions = new OrtSession.SessionOptions();
            cpuOptions.setIntraOpNumThreads(4);
            ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), cpuOptions);
        }

        // Detect whether the model expects FLOAT16 or FLOAT32 input
        String inputName = ortSession.getInputNames().iterator().next();
        NodeInfo inputInfo = ortSession.getInputInfo().get(inputName);
        if (inputInfo != null && inputInfo.getInfo() instanceof TensorInfo) {
            TensorInfo tInfo = (TensorInfo) inputInfo.getInfo();
            isFloat16Input = (tInfo.type == OnnxJavaType.FLOAT16);
        }
    }

    public void upscaleVideoTo4K(Uri inputUri, File outputFile, ProgressCallback callback) throws Exception {
        if (ortSession == null) {
            initModel(callback);
        }

        if (callback != null) {
            callback.onProgress(8, "Reading video metadata...", null);
        }

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        retriever.setDataSource(context, inputUri);

        String durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        long durationMs = Long.parseLong(durationStr);

        int fps = 30;
        String fpsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
        if (fpsStr != null) {
            fps = Math.round(Float.parseFloat(fpsStr));
        }

        int totalFrames = Math.max(1, (int) ((durationMs / 1000.0) * fps));
        long frameIntervalUs = 1_000_000L / fps;

        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, TARGET_4K_WIDTH, TARGET_4K_HEIGHT);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 45_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface inputSurface = encoder.createInputSurface();
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int videoTrackIndex = -1;
        boolean muxerStarted = false;
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        for (int i = 0; i < totalFrames; i++) {
            if (callback != null) {
                int percent = 10 + (int) ((i / (float) totalFrames) * 88);
                callback.onProgress(percent, "AI Upscaling frame " + (i + 1) + " of " + totalFrames + "...", null);
            }

            long timeUs = i * frameIntervalUs;
            Bitmap rawFrame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (rawFrame == null) continue;

            Bitmap cleanFrame = suppressCompressionBlocks(rawFrame);
            rawFrame.recycle();

            Bitmap aiUpscaled = upscaleBitmapTiled(cleanFrame);
            cleanFrame.recycle();

            Bitmap final4KFrame = resizeWithHighQualityFilter(aiUpscaled, TARGET_4K_WIDTH, TARGET_4K_HEIGHT);
            aiUpscaled.recycle();

            Canvas canvas = inputSurface.lockCanvas(null);
            canvas.drawBitmap(final4KFrame, 0, 0, null);
            inputSurface.unlockCanvasAndPost(canvas);

            Bitmap previewThumb = null;
            if (callback != null) {
                previewThumb = Bitmap.createScaledBitmap(final4KFrame, 640, 360, true);
            }
            final4KFrame.recycle();

            videoTrackIndex = drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, false);
            if (videoTrackIndex >= 0) muxerStarted = true;

            if (callback != null) {
                int percent = 10 + (int) (((i + 1) / (float) totalFrames) * 88);
                callback.onProgress(percent, "Completed frame " + (i + 1) + " of " + totalFrames, previewThumb);
            }
        }

        if (callback != null) {
            callback.onProgress(99, "Finalizing 4K MP4 file...", null);
        }

        encoder.signalEndOfInputStream();
        drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, true);

        encoder.stop();
        encoder.release();
        retriever.release();
        if (muxerStarted) {
            muxer.stop();
            muxer.release();
        }
    }

    private Bitmap upscaleBitmapTiled(Bitmap input) throws Exception {
        int inW = input.getWidth();
        int inH = input.getHeight();
        int outW = inW * AI_SCALE;
        int outH = inH * AI_SCALE;

        Bitmap output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);

        int step = TILE_SIZE - TILE_OVERLAP;

        for (int y = 0; y < inH; y += step) {
            for (int x = 0; x < inW; x += step) {
                int tileW = Math.min(TILE_SIZE, inW - x);
                int tileH = Math.min(TILE_SIZE, inH - y);

                Bitmap tile = Bitmap.createBitmap(input, x, y, tileW, tileH);
                Bitmap upscaledTile = runInferenceOnTile(tile);
                tile.recycle();

                canvas.drawBitmap(upscaledTile, x * AI_SCALE, y * AI_SCALE, null);
                upscaledTile.recycle();
            }
        }
        return output;
    }

    private Bitmap runInferenceOnTile(Bitmap tile) throws Exception {
        int w = tile.getWidth();
        int h = tile.getHeight();
        int area = w * h;
        int[] pixels = new int[area];
        tile.getPixels(pixels, 0, w, 0, 0, w, h);

        long[] shape = new long[]{1, 3, h, w};
        String inputName = ortSession.getInputNames().iterator().next();

        OnnxTensor inputTensor;
        if (isFloat16Input) {
            ShortBuffer fp16Buffer = ByteBuffer.allocateDirect(3 * area * 2)
                    .order(ByteOrder.nativeOrder()).asShortBuffer();
            for (int i = 0; i < area; i++) {
                int pixel = pixels[i];
                fp16Buffer.put(i, floatToFloat16(((pixel >> 16) & 0xFF) / 255.0f));
                fp16Buffer.put(area + i, floatToFloat16(((pixel >> 8) & 0xFF) / 255.0f));
                fp16Buffer.put(2 * area + i, floatToFloat16((pixel & 0xFF) / 255.0f));
            }
            fp16Buffer.rewind();
}
private File copyAssetToCache(String assetName) throws Exception {
File cacheFile = new File(context.getCacheDir(), assetName);
if (cacheFile.exists() && cacheFile.length() > 10_000_000L) return cacheFile;
try (InputStream is = context.getAssets().open(assetName);
FileOutputStream fos = new FileOutputStream(cacheFile)) {
byte[] buffer = new byte[8192];
int read;
while ((read = is.read(buffer)) != -1) {
fos.write(buffer, 0, read);
}
}
return cacheFile;
}
public void close() throws Exception {
if (ortSession != null) ortSession.close();
if (ortEnv != null) ortEnv.close();
}
}