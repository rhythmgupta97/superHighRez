package com.example.videoupscaler;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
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

    private static final int MAX_4K_LONG_EDGE = 3840;
    private static final int AI_SCALE = 4;

    private static final int SINGLE_TILE_W = 640;
    private static final int SINGLE_TILE_H = 384;

    private final Context context;
    private OrtEnvironment ortEnv;
    private OrtSession ortSession;
    private boolean isFloat16Input = false;

    public interface ProgressCallback {
        void onProgress(int percent, String status, Bitmap latestFrame);
    }

    public VideoUpscaleProcessor(Context context) {
        this.context = context;
        AppLogger.init(context);
    }

    public static Uri upscaleVideo(
            Context context,
            Uri inputUri,
            Object engine,
            int scaleFactor,
            boolean useAiModel,
            ProgressCallback callback) throws Exception {

        AppLogger.init(context);
        AppLogger.clear();
        AppLogger.log("Starting 4K upscaleVideo. inputUri=" + inputUri + ", useAiModel=" + useAiModel);

        if (callback != null) {
            callback.onProgress(1, "Preparing output folder...", null);
        }

        File outDir = new File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "AIVideoUpscaler");
        if (!outDir.exists()) {
            outDir.mkdirs();
        }
        File outputFile = new File(outDir, "upscaled_4k_" + System.currentTimeMillis() + ".mp4");
        AppLogger.log("Output file path: " + outputFile.getAbsolutePath());

        VideoUpscaleProcessor processor = new VideoUpscaleProcessor(context);
        try {
            processor.upscaleVideoTo4K(inputUri, outputFile, useAiModel, callback);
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
            callback.onProgress(2, "Loading AI model...", null);
        }
        AppLogger.log("Calling OrtEnvironment.getEnvironment()...");
        ortEnv = OrtEnvironment.getEnvironment();
        File modelFile = copyAssetToCache("RealESRGAN_x4plus.onnx");
        AppLogger.log("Model cached: " + modelFile.getAbsolutePath() + " (" + modelFile.length() + " bytes)");

        if (callback != null) {
            callback.onProgress(5, "Initializing AI inference engine...", null);
        }

        int cores = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        options.setIntraOpNumThreads(cores);

        AppLogger.log("Calling ortEnv.createSession (BASIC_OPT, threads=" + cores + ")...");
        ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
        AppLogger.log("OrtSession created successfully!");

        String inputName = ortSession.getInputNames().iterator().next();
        NodeInfo inputInfo = ortSession.getInputInfo().get(inputName);
        if (inputInfo != null && inputInfo.getInfo() instanceof TensorInfo) {
            TensorInfo tInfo = (TensorInfo) inputInfo.getInfo();
            isFloat16Input = (tInfo.type == OnnxJavaType.FLOAT16);
            AppLogger.log("Model input '" + inputName + "' type=" + tInfo.type + ", shape=" + Arrays.toString(tInfo.getShape()));
        }
    }

    public void upscaleVideoTo4K(Uri inputUri, File outputFile, boolean useAiModel, ProgressCallback callback) throws Exception {
        if (useAiModel && ortSession == null) {
            initModel(callback);
        }

        AppLogger.log("Step 1: Opening MediaMetadataRetriever...");
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        retriever.setDataSource(context, inputUri);

        String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
        String rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
        String durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        retriever.release();

        int rawW = Integer.parseInt(wStr);
        int rawH = Integer.parseInt(hStr);
        int rotation = (rotStr != null) ? Integer.parseInt(rotStr) : 0;
        long durationMs = Long.parseLong(durStr);

        int displayW = (rotation == 90 || rotation == 270) ? rawH : rawW;
        int displayH = (rotation == 90 || rotation == 270) ? rawW : rawH;

        int targetW;
        int targetH;
        if (displayW >= displayH) {
            targetW = MAX_4K_LONG_EDGE;
            targetH = Math.round((displayH * (float) MAX_4K_LONG_EDGE) / displayW);
        } else {
            targetH = MAX_4K_LONG_EDGE;
            targetW = Math.round((displayW * (float) MAX_4K_LONG_EDGE) / displayH);
        }
        targetW = (targetW / 16) * 16;
        targetH = (targetH / 16) * 16;

        AppLogger.log("Step 2: Metadata parsed -> raw=" + rawW + "x" + rawH + ", rot=" + rotation + ", display=" + displayW + "x" + displayH + ", target4K=" + targetW + "x" + targetH + ", durationMs=" + durationMs);

        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(context, inputUri, null);
        int sourceTrackIndex = -1;
        MediaFormat sourceFormat = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat fmt = extractor.getTrackFormat(i);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                sourceTrackIndex = i;
                sourceFormat = fmt;
                break;
            }
        }
        if (sourceTrackIndex < 0) {
            extractor.release();
            throw new IllegalStateException("No video track found in input file.");
        }
        extractor.selectTrack(sourceTrackIndex);

        int sourceFps = 30;
        if (sourceFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            sourceFps = sourceFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
        }
        int totalFrames = Math.max(1, (int) Math.round((durationMs / 1000.0) * sourceFps));
        AppLogger.log("Step 3: Extractor ready -> fps=" + sourceFps + ", totalFrames=" + totalFrames);

        MediaCodec encoder = null;
        Surface encoderSurface = null;
        String[] candidateMimes = new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC};
        for (String mime : candidateMimes) {
            try {
                AppLogger.log("Trying encoder " + mime + " at " + targetW + "x" + targetH + "...");
                MediaFormat outFormat = MediaFormat.createVideoFormat(mime, targetW, targetH);
                outFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                outFormat.setInteger(MediaFormat.KEY_BIT_RATE, 35_000_000);
                outFormat.setInteger(MediaFormat.KEY_FRAME_RATE, sourceFps);
                outFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                outFormat.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

                MediaCodec trialEncoder = MediaCodec.createEncoderByType(mime);
                trialEncoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                Surface trialSurface = trialEncoder.createInputSurface();
                trialEncoder.start();

                encoder = trialEncoder;
                encoderSurface = trialSurface;
                AppLogger.log("Encoder started successfully: " + mime);
                break;
            } catch (Throwable encEx) {
                AppLogger.error("Encoder failed for " + mime, encEx);
            }
        }
        if (encoder == null || encoderSurface == null) {
            extractor.release();
            throw new IllegalStateException("No hardware encoder supported " + targetW + "x" + targetH);
        }

        MediaMuxer muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int muxerTrackIndex = -1;
        boolean muxerStarted = false;
        MediaCodec.BufferInfo encodeBufferInfo = new MediaCodec.BufferInfo();

        // Force COLOR_FormatYUV420Flexible so ByteBuffer output works reliably on all MediaTek/Qualcomm decoders
        // without ImageReader buffer capacity or stride IndexOutOfBounds crashes!
        String inMime = sourceFormat.getString(MediaFormat.KEY_MIME);
        sourceFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        AppLogger.log("Step 4: Configuring ByteBuffer decoder (" + inMime + ")...");
        MediaCodec decoder = MediaCodec.createDecoderByType(inMime);
        decoder.configure(sourceFormat, null, null, 0);
        decoder.start();
        AppLogger.log("Decoder started successfully!");

        MediaCodec.BufferInfo decodeBufferInfo = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        int frameIndex = 0;
        long renderStartMs = System.currentTimeMillis();

        int[] argbScratch = null;
        int[] sharpScratch = null;

        while (!outputDone) {
            if (!inputDone) {
                int inBufId = decoder.dequeueInputBuffer(10_000);
                if (inBufId >= 0) {
                    ByteBuffer inBuf = decoder.getInputBuffer(inBufId);
                    int sampleSize = extractor.readSampleData(inBuf, 0);
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inBufId, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long ptsUs = extractor.getSampleTime();
                        decoder.queueInputBuffer(inBufId, 0, sampleSize, ptsUs, 0);
                        extractor.advance();
                    }
                }
            }

            int outBufId = decoder.dequeueOutputBuffer(decodeBufferInfo, 10_000);
            if (outBufId >= 0) {
                boolean hasFrame = (decodeBufferInfo.size > 0);
                Bitmap rawFrame = null;

                if (hasFrame) {
                    Image image = decoder.getOutputImage(outBufId);
                    if (image != null) {
                        rawFrame = yuvImageToBitmapSafe(image, rotation);
                        image.close();
                    }
                }
                decoder.releaseOutputBuffer(outBufId, false);

                if (rawFrame != null) {
                    long frameStartMs = System.currentTimeMillis();
                    frameIndex++;

                    Bitmap enhancedFrame;
                    if (useAiModel) {
                        Bitmap cleanFrame = suppressCompressionBlocks(rawFrame);
                        rawFrame.recycle();
                        enhancedFrame = upscaleSinglePassOrTiled(cleanFrame, frameIndex, totalFrames, callback);
                        cleanFrame.recycle();
                    } else {
                        enhancedFrame = resizeWithHighQualityFilter(rawFrame, targetW, targetH);
                        rawFrame.recycle();
                        if (argbScratch == null || argbScratch.length != targetW * targetH) {
                            argbScratch = new int[targetW * targetH];
                            sharpScratch = new int[targetW * targetH];
                        }
                        applyFastSharpenInPlace(enhancedFrame, argbScratch, sharpScratch);
                    }

                    Bitmap final4KFrame;
                    if (enhancedFrame.getWidth() == targetW && enhancedFrame.getHeight() == targetH) {
                        final4KFrame = enhancedFrame;
                    } else {
                        final4KFrame = resizeWithHighQualityFilter(enhancedFrame, targetW, targetH);
                        enhancedFrame.recycle();
                    }

                    Canvas canvas = encoderSurface.lockCanvas(null);
                    canvas.drawBitmap(final4KFrame, 0, 0, null);
                    encoderSurface.unlockCanvasAndPost(canvas);

                    Bitmap previewThumb = null;
                    if (callback != null && (frameIndex % 5 == 1 || frameIndex == totalFrames)) {
                        int thumbW = 480;
                        int thumbH = Math.max(1, Math.round((480f * targetH) / targetW));
                        previewThumb = Bitmap.createScaledBitmap(final4KFrame, thumbW, thumbH, false);
                    }
                    final4KFrame.recycle();

                    muxerTrackIndex = drainEncoder(encoder, muxer, encodeBufferInfo, muxerTrackIndex, muxerStarted, false);
                    if (muxerTrackIndex >= 0) {
                        muxerStarted = true;
                    }

                    long frameMs = System.currentTimeMillis() - frameStartMs;
                    long avgMs = (System.currentTimeMillis() - renderStartMs) / frameIndex;
                    int estTotal = Math.max(totalFrames, frameIndex);
                    long remainingSec = ((estTotal - frameIndex) * avgMs) / 1000L;

                    AppLogger.log("Frame " + frameIndex + "/" + estTotal + " done in " + frameMs + "ms (ETA: " + formatEta(remainingSec) + ")");

                    if (callback != null) {
                        int percent = Math.min(98, 10 + (int) ((frameIndex / (float) estTotal) * 88));
                        String status = "Frame " + frameIndex + "/" + estTotal + " (" + String.format("%.2fs", frameMs / 1000.0) + "/f • ETA " + formatEta(remainingSec) + ")";
                        callback.onProgress(percent, status, previewThumb);
                    }
                }

                if ((decodeBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }
            }
        }

        decoder.stop();
        decoder.release();
        extractor.release();

        encoder.signalEndOfInputStream();
        drainEncoder(encoder, muxer, encodeBufferInfo, muxerTrackIndex, muxerStarted, true);

        encoder.stop();
        encoder.release();
        if (muxerStarted) {
            muxer.stop();
            muxer.release();
        }
        AppLogger.log("Finished! Total frames rendered: " + frameIndex + " at " + targetW + "x" + targetH + " @" + sourceFps + "fps");
    }

    /**
     * Safe YUV_420_888 to ARGB converter that respects image.getCropRect() and buffer limits
     * so padded hardware decoder strides never trigger IndexOutOfBoundsException.
     */
    private Bitmap yuvImageToBitmapSafe(Image image, int rotationDegrees) {
        android.graphics.Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        int cropLeft = crop.left;
        int cropTop = crop.top;

        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        int yLimit = yBuf.limit();
        int uLimit = uBuf.limit();
        int vLimit = vBuf.limit();

        int[] argb = new int[width * height];

        for (int y = 0; y < height; y++) {
            int srcY = cropTop + y;
            int yRowOffset = srcY * yRowStride;
            int uvRowOffset = (srcY >> 1) * uvRowStride;
            int outRowOffset = y * width;

            for (int x = 0; x < width; x++) {
                int srcX = cropLeft + x;
                int yIdx = yRowOffset + srcX * yPixelStride;
                int yVal = (yIdx < yLimit) ? ((yBuf.get(yIdx) & 0xFF) - 16) : 0;
                if (yVal < 0) yVal = 0;

                int uvIdx = uvRowOffset + (srcX >> 1) * uvPixelStride;
                int uVal = (uvIdx < uLimit) ? ((uBuf.get(uvIdx) & 0xFF) - 128) : 0;
                int vVal = (uvIdx < vLimit) ? ((vBuf.get(uvIdx) & 0xFF) - 128) : 0;

                int y1192 = 1192 * yVal;
                int r = (y1192 + 1634 * vVal) >> 10;
                int g = (y1192 - 833 * vVal - 400 * uVal) >> 10;
                int b = (y1192 + 2066 * uVal) >> 10;

                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;

                argb[outRowOffset + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }

        Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bmp.setPixels(argb, 0, width, 0, 0, width, height);

        if (rotationDegrees != 0) {
            Matrix matrix = new Matrix();
            matrix.postRotate(rotationDegrees);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, width, height, matrix, true);
            bmp.recycle();
            return rotated;
        }
        return bmp;
    }

    private Bitmap upscaleSinglePassOrTiled(Bitmap input, int frameNum, int totalFrames, ProgressCallback callback) throws Exception {
        int inW = input.getWidth();
        int inH = input.getHeight();

        int boxW = (inW >= inH) ? SINGLE_TILE_W : SINGLE_TILE_H;
        int boxH = (inW >= inH) ? SINGLE_TILE_H : SINGLE_TILE_W;

        if (inW <= boxW && inH <= boxH) {
            if (callback != null) {
                int percent = Math.min(98, 10 + (int) (((frameNum - 1) / (float) totalFrames) * 88));
                callback.onProgress(percent, "Frame " + frameNum + "/" + totalFrames + " • Running AI...", null);
            }
            Bitmap padded = Bitmap.createBitmap(boxW, boxH, Bitmap.Config.ARGB_8888);
            Canvas padCanvas = new Canvas(padded);
            padCanvas.drawColor(0xFF000000);
            padCanvas.drawBitmap(input, 0, 0, null);

            Bitmap upscaledBox = runInferenceOnTile(padded);
            padded.recycle();

            Bitmap cropped = Bitmap.createBitmap(upscaledBox, 0, 0, inW * AI_SCALE, inH * AI_SCALE);
            upscaledBox.recycle();
            return cropped;
        }

        int tileSize = 384;
        int overlap = 16;
        int step = tileSize - overlap;
        Bitmap output = Bitmap.createBitmap(inW * AI_SCALE, inH * AI_SCALE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Bitmap paddedTile = Bitmap.createBitmap(tileSize, tileSize, Bitmap.Config.ARGB_8888);
        Canvas padCanvas = new Canvas(paddedTile);

        for (int y = 0; y < inH; y += step) {
            for (int x = 0; x < inW; x += step) {
                int validW = Math.min(tileSize, inW - x);
                int validH = Math.min(tileSize, inH - y);

                padCanvas.drawColor(0xFF000000);
                Bitmap sub = Bitmap.createBitmap(input, x, y, validW, validH);
                padCanvas.drawBitmap(sub, 0, 0, null);
                sub.recycle();

                Bitmap upTile = runInferenceOnTile(paddedTile);
                Bitmap validOut = Bitmap.createBitmap(upTile, 0, 0, validW * AI_SCALE, validH * AI_SCALE);
                upTile.recycle();

                canvas.drawBitmap(validOut, x * AI_SCALE, y * AI_SCALE, null);
                validOut.recycle();
                if (x + tileSize >= inW) break;
            }
            if (y + tileSize >= inH) break;
        }
        paddedTile.recycle();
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

    private void applyFastSharpenInPlace(Bitmap target, int[] pixels, int[] out) {
        int w = target.getWidth();
        int h = target.getHeight();
        target.getPixels(pixels, 0, w, 0, 0, w, h);
        System.arraycopy(pixels, 0, out, 0, w);
        System.arraycopy(pixels, (h - 1) * w, out, (h - 1) * w, w);

        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            out[row] = pixels[row];
            out[row + w - 1] = pixels[row + w - 1];
            for (int x = 1; x < w - 1; x++) {
                int idx = row + x;
                int c = pixels[idx];
                int t = pixels[idx - w];
                int b = pixels[idx + w];
                int l = pixels[idx - 1];
                int r = pixels[idx + 1];

                int cr = (c >> 16) & 0xFF, cg = (c >> 8) & 0xFF, cb = c & 0xFF;
                int avgR = (((t >> 16) & 0xFF) + ((b >> 16) & 0xFF) + ((l >> 16) & 0xFF) + ((r >> 16) & 0xFF)) >> 2;
                int avgG = (((t >> 8) & 0xFF) + ((b >> 8) & 0xFF) + ((l >> 8) & 0xFF) + ((r >> 8) & 0xFF)) >> 2;
                int avgB = ((t & 0xFF) + (b & 0xFF) + (l & 0xFF) + (r & 0xFF)) >> 2;

                int nr = clamp(cr + ((cr - avgR) * 3) / 2);
                int ng = clamp(cg + ((cg - avgG) * 3) / 2);
                int nb = clamp(cb + ((cb - avgB) * 3) / 2);
                out[idx] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
            }
        }
        target.setPixels(out, 0, w, 0, 0, w, h);
    }

    private String formatEta(long seconds) {
        if (seconds < 60) return seconds + "s";
        long mins = seconds / 60;
        long secs = seconds % 60;
        return mins + "m " + secs + "s";
    }

    private short floatToFloat16(float value) {
        int fbits = Float.floatToIntBits(value);
        int sign = (fbits >>> 16) & 0x8000;
        int val = (fbits & 0x7fffffff) + 0x1000;
        if (val >= 0x47800000) {
            if ((fbits & 0x7fffffff) >= 0x47800000) {
                if (val < 0x7f800000) return (short) (sign | 0x7c00);
                return (short) (sign | 0x7c00 | ((fbits & 0x007fffff) >>> 13));
            }
            return (short) (sign | 0x7bff);
        }
        if (val >= 0x38800000) return (short) (sign | ((val - 0x38000000) >>> 13));
        if (val < 0x33000000) return (short) sign;
        val = (fbits & 0x7fffffff) >>> 23;
        return (short) (sign | (((fbits & 0x7fffff) | 0x800000) + (0x800000 >>> (val - 102)) >>> (126 - val)));
    }

    private float float16ToFloat(short hbits) {
        int mant = hbits & 0x03ff;
        int exp = hbits & 0x7c00;
        if (exp == 0x7c00) exp = 0x3fc00;
        else if (exp != 0) {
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
        if (cacheFile.exists() && cacheFile.length() > 1_000_000L) {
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
        if (ortSession != null) ortSession.close();
        if (ortEnv != null) ortEnv.close();
    }
}