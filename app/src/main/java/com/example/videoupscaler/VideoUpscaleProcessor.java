package com.example.videoupscaler;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Collections;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

public class VideoUpscaleProcessor {

    private static final int TARGET_4K_WIDTH = 3840;
    private static final int TARGET_4K_HEIGHT = 2160;
    private static final int TILE_SIZE = 256;     // Safe size for mobile GPU memory
    private static final int TILE_OVERLAP = 16;   // Prevents visible grid seams
    private static final int AI_SCALE = 4;        // Real-ESRGAN x4 scale factor

    private final Context context;
    private OrtEnvironment ortEnv;
    private OrtSession ortSession;

    public interface ProgressCallback {
        void onProgress(int percent, String status);
    }

    public VideoUpscaleProcessor(Context context) {
        this.context = context;
    }

    public void initModel() throws Exception {
        ortEnv = OrtEnvironment.getEnvironment();
        File modelFile = copyAssetToCache("RealESRGAN_x4plus.onnx");

        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        // Enable NNAPI to offload heavy math to the phone's GPU/NPU
        options.addNnapi();
        ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
    }

    public void upscaleVideoTo4K(Uri inputUri, File outputFile, ProgressCallback callback) throws Exception {
        if (ortSession == null) {
            initModel();
        }

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        retriever.setDataSource(context, inputUri);

        String durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        long durationMs = Long.parseLong(durationStr);

        // Extract frame rate or default to 30 fps
        int fps = 30;
        String fpsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
        if (fpsStr != null) {
            fps = Math.round(Float.parseFloat(fpsStr));
        }

        int totalFrames = (int) ((durationMs / 1000.0) * fps);
        long frameIntervalUs = 1_000_000L / fps;

        // Configure 4K HEVC (H.265) Encoder with High Bitrate (45 Mbps)
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, TARGET_4K_WIDTH, TARGET_4K_HEIGHT);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 45_000_000); // 45 Mbps prevents 4K pixel melting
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
            long timeUs = i * frameIntervalUs;
            Bitmap rawFrame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (rawFrame == null) continue;

            // 1. Pre-process: Mild smoothing to suppress 360p H.264 compression blocks before AI
            Bitmap cleanFrame = suppressCompressionBlocks(rawFrame);
            rawFrame.recycle();

            // 2. Super-Resolution: Run Real-ESRGAN x4 in overlapping tiles
            Bitmap aiUpscaled = upscaleBitmapTiled(cleanFrame);
            cleanFrame.recycle();

            // 3. Final Polish: High-quality filtered resize to exact 4K (3840x2160)
            Bitmap final4KFrame = resizeWithHighQualityFilter(aiUpscaled, TARGET_4K_WIDTH, TARGET_4K_HEIGHT);
            aiUpscaled.recycle();

            // 4. Draw crisp 4K frame onto MediaCodec Surface
            Canvas canvas = inputSurface.lockCanvas(null);
            canvas.drawBitmap(final4KFrame, 0, 0, null);
            inputSurface.unlockCanvasAndPost(canvas);
            final4KFrame.recycle();

            // Drain encoded 4K packets to MP4 Muxer
            videoTrackIndex = drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, false);
            if (videoTrackIndex >= 0) muxerStarted = true;

            if (callback != null) {
                int percent = (int) (((i + 1) / (float) totalFrames) * 100);
                callback.onProgress(percent, "Upscaling frame " + (i + 1) + " of " + totalFrames);
            }
        }

        // Signal End-Of-Stream and flush remaining frames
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

    /**
     * Splits an image into overlapping tiles, runs Real-ESRGAN x4 on each tile,
     * and stitches them back together without grid lines.
     */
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

    /**
     * Converts a Bitmap tile to an NCHW FloatBuffer [1, 3, H, W], runs ONNX inference,
     * and reconstructs the 4x sharper Bitmap.
     */
    private Bitmap runInferenceOnTile(Bitmap tile) throws Exception {
        int w = tile.getWidth();
        int h = tile.getHeight();
        int[] pixels = new int[w * h];
        tile.getPixels(pixels, 0, w, 0, 0, w, h);

        FloatBuffer inputBuffer = FloatBuffer.allocate(3 * w * h);
        int area = w * h;

        // Normalize RGB values to [0.0f, 1.0f] in NCHW planar format
        for (int i = 0; i < area; i++) {
            int pixel = pixels[i];
            inputBuffer.put(i, ((pixel >> 16) & 0xFF) / 255.0f);            // R
            inputBuffer.put(area + i, ((pixel >> 8) & 0xFF) / 255.0f);      // G
            inputBuffer.put(2 * area + i, (pixel & 0xFF) / 255.0f);         // B
        }
        inputBuffer.rewind();

        long[] shape = new long[]{1, 3, h, w};
        String inputName = ortSession.getInputNames().iterator().next();

        try (OnnxTensor inputTensor = OnnxTensor.createTensor(ortEnv, inputBuffer, shape);
             OrtSession.Result results = ortSession.run(Collections.singletonMap(inputName, inputTensor))) {

            float[][][][] outputData = (float[][][][]) results.get(0).getValue();
            int outW = w * AI_SCALE;
            int outH = h * AI_SCALE;
            int[] outPixels = new int[outW * outH];

            for (int y = 0; y < outH; y++) {
                for (int x = 0; x < outW; x++) {
                    int r = clamp((int) (outputData[0][0][y][x] * 255.0f));
                    int g = clamp((int) (outputData[0][1][y][x] * 255.0f));
                    int b = clamp((int) (outputData[0][2][y][x] * 255.0f));
                    outPixels[y * outW + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }

            Bitmap outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            outBitmap.setPixels(outPixels, 0, outW, 0, 0, outW, outH);
            return outBitmap;
        }
    }

    /**
     * Lightly softens macro-blocking artifacts from 360p compression so the AI
     * does not sharpen blocky artifacts into melted textures.
     */
    private Bitmap suppressCompressionBlocks(Bitmap src) {
        int downW = (int) (src.getWidth() * 0.92f);
        int downH = (int) (src.getHeight() * 0.92f);
        Bitmap temp = Bitmap.createScaledBitmap(src, downW, downH, true);
        Bitmap cleaned = Bitmap.createScaledBitmap(temp, src.getWidth(), src.getHeight(), true);
        temp.recycle();
        return cleaned;
    }

    private Bitmap resizeWithHighQualityFilter(Bitmap src, int targetW, int targetH) {
        Bitmap dest = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(dest);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        Matrix matrix = new Matrix();
matrix.setScale((float) targetW / src.getWidth(), (float) targetH / src.getHeight());
canvas.drawBitmap(src, matrix, paint);
return dest;
}
private int drainEncoder(MediaCodec encoder, MediaMuxer muxer, MediaCodec.BufferInfo bufferInfo,
int trackIndex, boolean muxerStarted, boolean endOfStream) {
while (true) {
int outputBufferId = encoder.dequeueOutputBuffer(bufferInfo, 10_000);
if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
if (!endOfStream) break;
} else if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
MediaFormat newFormat = encoder.getOutputFormat();
trackIndex = muxer.addTrack(newFormat);
muxer.start();
muxerStarted = true;
} else if (outputBufferId >= 0) {
ByteBuffer encodedData = encoder.getOutputBuffer(outputBufferId);
if (encodedData != null && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
if (bufferInfo.size > 0 && muxerStarted) {
encodedData.position(bufferInfo.offset);
encodedData.limit(bufferInfo.offset + bufferInfo.size);
muxer.writeSampleData(trackIndex, encodedData, bufferInfo);
}
}
encoder.releaseOutputBuffer(outputBufferId, false);
if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
}
}
return trackIndex;
}
private int clamp(int val) {
return Math.max(0, Math.min(255, val));
}
private File copyAssetToCache(String assetName) throws Exception {
File cacheFile = new File(context.getCacheDir(), assetName);
if (cacheFile.exists()) return cacheFile;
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