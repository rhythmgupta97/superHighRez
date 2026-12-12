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
import java.util.Arrays;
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

        AppLogger.clear();
        AppLogger.log("Starting upscaleVideo. inputUri=" + inputUri + ", useAiModel=" + useAiModel);

        if (callback != null) {
            callback.onProgress(1, "Preparing output folder...", null);
        }

        File outDir = new File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "AIVideoUpscaler");
        if (!outDir.exists()) {
            outDir.mkdirs();
        }
        File outputFile = new File(outDir, "upscaled_4k_" + System.currentTimeMillis() + ".mp4");
        AppLogger.log("Output file target: " + outputFile.getAbsolutePath());

        VideoUpscaleProcessor processor = new VideoUpscaleProcessor(context);
        try {
            processor.upscaleVideoTo4K(inputUri, outputFile, callback);
        } catch (Throwable t) {
            AppLogger.error("Fatal error during upscaleVideo", t);
            throw new Exception(t.getClass().getSimpleName() + ": " + t.getMessage(), t);
        } finally {
            processor.close();
        }
        return Uri.fromFile(outputFile);
    }

    public void initModel(ProgressCallback callback) throws Exception {
        if (callback != null) {
            callback.onProgress(2, "Copying 34MB AI model to cache...", null);
        }
        AppLogger.log("Initializing ONNX Runtime environment...");
        ortEnv = OrtEnvironment.getEnvironment();
        File modelFile = copyAssetToCache("RealESRGAN_x4plus.onnx");
        AppLogger.log("Model file ready: " + modelFile.getAbsolutePath() + " (" + modelFile.length() + " bytes)");

        if (callback != null) {
            callback.onProgress(5, "Compiling neural network on GPU/CPU...", null);
        }
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        try {
            AppLogger.log("Attempting to create OrtSession with NNAPI...");
            options.addNnapi();
            ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
            AppLogger.log("OrtSession created successfully WITH NNAPI.");
        } catch (Throwable nnapiEx) {
            AppLogger.error("NNAPI failed, falling back to CPU threads", nnapiEx);
            options.close();
            OrtSession.SessionOptions cpuOptions = new OrtSession.SessionOptions();
            cpuOptions.setIntraOpNumThreads(4);
            ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), cpuOptions);
            AppLogger.log("OrtSession created successfully WITH CPU (4 threads).");
        }

        String inputName = ortSession.getInputNames().iterator().next();
        NodeInfo inputInfo = ortSession.getInputInfo().get(inputName);
        if (inputInfo != null && inputInfo.getInfo() instanceof TensorInfo) {
            TensorInfo tInfo = (TensorInfo) inputInfo.getInfo();
            isFloat16Input = (tInfo.type == OnnxJavaType.FLOAT16);
            AppLogger.log("Model input '" + inputName + "' type=" + tInfo.type + ", shape=" + Arrays.toString(tInfo.getShape()));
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
        String widthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String heightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
        long durationMs = Long.parseLong(durationStr);

        int fps = 30;
        String fpsStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
        if (fpsStr != null) {
            fps = Math.round(Float.parseFloat(fpsStr));
        }

        int totalFrames = Math.max(1, (int) ((durationMs / 1000.0) * fps));
        long frameIntervalUs = 1_000_000L / fps;
        AppLogger.log("Video metadata: " + widthStr + "x" + heightStr + ", durationMs=" + durationMs + ", fps=" + fps + ", totalFrames=" + totalFrames);

        AppLogger.log("Configuring HEVC 4K MediaCodec encoder...");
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
        AppLogger.log("MediaCodec encoder started.");

        MediaMuxer muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int videoTrackIndex = -1;
        boolean muxerStarted = false;
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        for (int i = 0; i < totalFrames; i++) {
            long frameStartMs = System.currentTimeMillis();
            if (callback != null) {
                int percent = 10 + (int) ((i / (float) totalFrames) * 88);
                callback.onProgress(percent, "AI Upscaling frame " + (i + 1) + " of " + totalFrames + "...", null);
            }

            long timeUs = i * frameIntervalUs;
            AppLogger.log("Frame " + (i + 1) + "/" + totalFrames + ": extracting at " + timeUs + "us...");
            Bitmap rawFrame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (rawFrame == null) {
                AppLogger.log("Frame " + (i + 1) + ": retriever returned null, skipping.");
                continue;
            }
            AppLogger.log("Frame " + (i + 1) + ": extracted " + rawFrame.getWidth() + "x" + rawFrame.getHeight());

            Bitmap cleanFrame = suppressCompressionBlocks(rawFrame);
            rawFrame.recycle();

            Bitmap aiUpscaled = upscaleBitmapTiled(cleanFrame, i + 1, totalFrames, callback);
            cleanFrame.recycle();

            AppLogger.log("Frame " + (i + 1) + ": scaling to 4K (" + TARGET_4K_WIDTH + "x" + TARGET_4K_HEIGHT + ")...");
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
            if (videoTrackIndex >= 0) {
                muxerStarted = true;
            }

            long elapsedMs = System.currentTimeMillis() - frameStartMs;
            AppLogger.log("Frame " + (i + 1) + " completed in " + elapsedMs + " ms.");

            if (callback != null) {
                int percent = 10 + (int) (((i + 1) / (float) totalFrames) * 88);
                callback.onProgress(percent, "Completed frame " + (i + 1) + " of " + totalFrames + " (" + (elapsedMs / 1000.0) + "s)", previewThumb);
            }
        }

        if (callback != null) {
            callback.onProgress(99, "Finalizing 4K MP4 file...", null);
        }
        AppLogger.log("Signaling EndOfInputStream to encoder...");
        encoder.signalEndOfInputStream();
        drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, true);

        encoder.stop();
        encoder.release();
        retriever.release();
        if (muxerStarted) {
            muxer.stop();
            muxer.release();
        }
        AppLogger.log("Upscaling finished successfully!");
    }

    private Bitmap upscaleBitmapTiled(Bitmap input, int frameNum, int totalFrames, ProgressCallback callback) throws Exception {
        int inW = input.getWidth();
        int inH = input.getHeight();
        int outW = inW * AI_SCALE;
        int outH = inH * AI_SCALE;

        Bitmap output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);

        int step = TILE_SIZE - TILE_OVERLAP;
        int cols = (int) Math.ceil((double) inW / step);
        int rows = (int) Math.ceil((double) inH / step);
        int totalTiles = cols * rows;
        int currentTile = 0;

        for (int y = 0; y < inH; y += step) {
            for (int x = 0; x < inW; x += step) {
                currentTile++;
                int tileW = Math.min(TILE_SIZE, inW - x);
                int tileH = Math.min(TILE_SIZE, inH - y);

                if (callback != null) {
                    int percent = 10 + (int) (((frameNum - 1) / (float) totalFrames) * 88);
                    callback.onProgress(percent, "Frame " + frameNum + "/" + totalFrames + " - AI Tile " + currentTile + "/" + totalTiles + "...", null);
                }

                long tileStart = System.currentTimeMillis();
                Bitmap tile = Bitmap.createBitmap(input, x, y, tileW, tileH);
                Bitmap upscaledTile = runInferenceOnTile(tile);
                tile.recycle();

                canvas.drawBitmap(upscaledTile, x * AI_SCALE, y * AI_SCALE, null);
                upscaledTile.recycle();
                AppLogger.log("  Frame " + frameNum + " Tile " + currentTile + "/" + totalTiles + " (" + tileW + "x" + tileH + ") took " + (System.currentTimeMillis() - tileStart) + " ms");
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
            ByteBuffer byteBuffer = ByteBuffer.allocateDirect(3 * area * 2).order(ByteOrder.nativeOrder());
            ShortBuffer fp16Buffer = byteBuffer.asShortBuffer();
            for (int i = 0; i < area; i++) {
                int pixel = pixels[i];
                fp16Buffer.put(i, floatToFloat16(((pixel >> 16) & 0xFF) / 255.0f));
                fp16Buffer.put(area + i, floatToFloat16(((pixel >> 8) & 0xFF) / 255.0f));
                fp16Buffer.put(2 * area + i, floatToFloat16((pixel & 0xFF) / 255.0f));
            }
            byteBuffer.rewind();
            inputTensor = OnnxTensor.createTensor(ortEnv, byteBuffer, shape, OnnxJavaType.FLOAT16);
        } else {
            FloatBuffer fp32Buffer = FloatBuffer.allocate(3 * area);
            for (int i = 0; i < area; i++) {
                int pixel = pixels[i];
                fp32Buffer.put(i, ((pixel >> 16) & 0xFF) / 255.0f);
                fp32Buffer.put(area + i, ((pixel >> 8) & 0xFF) / 255.0f);
                fp32Buffer.put(2 * area + i, (pixel & 0xFF) / 255.0f);
            }
            fp32Buffer.rewind();
            inputTensor = OnnxTensor.createTensor(ortEnv, fp32Buffer, shape);
        }

        try (OnnxTensor tensor = inputTensor;
             OrtSession.Result results = ortSession.run(Collections.singletonMap(inputName, tensor))) {

            OnnxTensor outTensor = (OnnxTensor) results.get(0);
            int outW = w * AI_SCALE;
            int outH = h * AI_SCALE;
            int outArea = outW * outH;
            int[] outPixels = new int[outArea];

            if (outTensor.getInfo().type == OnnxJavaType.FLOAT16) {
                ShortBuffer outBuf = outTensor.getShortBuffer();
                for (int i = 0; i < outArea; i++) {
                    int r = clamp((int) (float16ToFloat(outBuf.get(i)) * 255.0f));
                    int g = clamp((int) (float16ToFloat(outBuf.get(outArea + i)) * 255.0f));
                    int b = clamp((int) (float16ToFloat(outBuf.get(2 * outArea + i)) * 255.0f));
                    outPixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            } else {
                FloatBuffer outBuf = outTensor.getFloatBuffer();
                for (int i = 0; i < outArea; i++) {
                    int r = clamp((int) (outBuf.get(i) * 255.0f));
                    int g = clamp((int) (outBuf.get(outArea + i) * 255.0f));
                    int b = clamp((int) (outBuf.get(2 * outArea + i) * 255.0f));
                    outPixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }

            Bitmap outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            outBitmap.setPixels(outPixels, 0, outW, 0, 0, outW, outH);
            return outBitmap;
        }
    }

    private short floatToFloat16(float value) {
        int fbits = Float.floatToIntBits(value);
        int sign = (fbits >>> 16) & 0x8000;
        int val = (fbits & 0x7fffffff) + 0x1000;
        if (val >= 0x47800000) {
            if ((fbits & 0x7fffffff) >= 0x47800000) {
                if (val < 0x7f800000) {
                    return (short) (sign | 0x7c00);
                }
                return (short) (sign | 0x7c00 | ((fbits & 0x007fffff) >>> 13));
            }
            return (short) (sign | 0x7bff);
        }
        if (val >= 0x38800000) {
            return (short) (sign | ((val - 0x38000000) >>> 13));
        }
        if (val < 0x33000000) {
            return (short) sign;
        }
        val = (fbits & 0x7fffffff) >>> 23;
        return (short) (sign | (((fbits & 0x7fffff) | 0x800000) + (0x800000 >>> (val - 102)) >>> (126 - val)));
    }

    private float float16ToFloat(short hbits) {
        int mant = hbits & 0x03ff;
        int exp = hbits & 0x7c00;
        if (exp == 0x7c00) {
            exp = 0x3fc00;
        } else if (exp != 0) {
            exp += 0x1c000;
            if (mant == 0 && exp > 0x1c400) {
                return Float.intBitsToFloat(((hbits & 0x8000) << 16) | (exp << 13) | 0x3ff);
            }
        } else if (mant != 0) {
            exp = 0x1c400;
            do {
                mant <<= 1;
                exp -= 0x400;
            } while ((mant & 0x0400) == 0);
            mant &= 0x03ff;
        }
        return Float.intBitsToFloat(((hbits & 0x8000) << 16) | ((exp | mant) << 13));
    }

    private Bitmap suppressCompressionBlocks(Bitmap src) {
        int downW = Math.max(1, (int) (src.getWidth() * 0.92f));
        int downH = Math.max(1, (int) (src.getHeight() * 0.92f));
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
                if (!endOfStream) {
                    break;
                }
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
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
        return trackIndex;
    }

    private int clamp(int val) {
        return Math.max(0, Math.min(255, val));
    }

    private File copyAssetToCache(String assetName) throws Exception {
        File cacheFile = new File(context.getCacheDir(), assetName);
        if (cacheFile.exists() && cacheFile.length() > 10_000_000L) {
            return cacheFile;
        }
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
        if (ortSession != null) {
            ortSession.close();
        }
        if (ortEnv != null) {
            ortEnv.close();
        }
    }
}