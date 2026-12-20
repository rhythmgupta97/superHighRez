package com.example.videoupscaler;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Environment;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.EnumSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import ai.onnxruntime.OrtException;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.providers.NNAPIFlags;

public class VideoUpscaleProcessor {

    private static final int AI_SCALE = 4;
    private static final int MAX_OUTPUT_LONG_EDGE = 3840;

    private final Context context;
    private OrtEnvironment ortEnv;
    private OrtSession ortSession;
    private String inferenceInputName;
    private int[] decodedPixels;
    private byte[] yPlaneData;
    private byte[] uPlaneData;
    private byte[] vPlaneData;
    private int[] inferencePixels;
    private FloatBuffer inferenceFloatBuffer;

    public interface ProgressCallback {
        void onProgress(int percent, String status, Bitmap latestFrame);
    }

    public VideoUpscaleProcessor(Context context) {
        this.context = context;
    }

    public static Uri upscaleVideo(
            Context context,
            Uri inputUri,
            int outputLongEdge,
            boolean useAiModel,
            AtomicBoolean cancellation,
            ProgressCallback callback) throws Exception {

        if (outputLongEdge != 1280 && outputLongEdge != 1920
                && outputLongEdge != 2560 && outputLongEdge != MAX_OUTPUT_LONG_EDGE) {
            throw new IllegalArgumentException("Unsupported output resolution: " + outputLongEdge);
        }

        String qualityName = getQualityName(outputLongEdge);
        AppLogger.log("Starting " + qualityName + " upscaleVideo. inputUri=" + inputUri
                + ", useAiModel=" + useAiModel);

        if (callback != null) {
            callback.onProgress(1, "Preparing output folder...", null);
        }

        File moviesDirectory = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (moviesDirectory == null) {
            throw new IllegalStateException("External movies directory is unavailable.");
        }
        File outDir = new File(moviesDirectory, "AIVideoUpscaler");
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IllegalStateException("Could not create output folder: " + outDir.getAbsolutePath());
        }
        String outputName = "upscaled_" + qualityName.toLowerCase() + "_"
                + System.currentTimeMillis();
        File temporaryFile = new File(outDir, outputName + ".part.mp4");
        File outputFile = new File(outDir, outputName + ".mp4");
        if (cancellation.get()) {
            throw new CancellationException("Video enhancement canceled.");
        }
        AppLogger.log("Temporary output file path: " + temporaryFile.getAbsolutePath());

        VideoUpscaleProcessor processor = new VideoUpscaleProcessor(context);
        try {
            processor.upscaleVideoToResolution(inputUri, temporaryFile, outputLongEdge,
                    useAiModel, cancellation, callback);
            if (cancellation.get()) {
                throw new CancellationException("Video enhancement canceled.");
            }
            if (!temporaryFile.renameTo(outputFile)) {
                throw new IllegalStateException("Could not finalize enhanced video output.");
            }
            return Uri.fromFile(outputFile);
        } catch (Throwable t) {
            AppLogger.error("Fatal error inside upscaleVideoToResolution", t);
            if (temporaryFile.exists() && !temporaryFile.delete()) {
                AppLogger.log("Could not remove incomplete video output: " + temporaryFile.getAbsolutePath());
            }
            if (t instanceof CancellationException) {
                throw (CancellationException) t;
            }
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new Exception(t.getMessage(), t);
        } finally {
            processor.close();
        }
    }

    private static String getQualityName(int outputLongEdge) {
        switch (outputLongEdge) {
            case 1280:
                return "720p";
            case 1920:
                return "1080p";
            case 2560:
                return "2K";
            case 3840:
                return "4K";
            default:
                throw new IllegalArgumentException("Unsupported output resolution: " + outputLongEdge);
        }
    }

    private static int getVideoBitrate(int outputLongEdge) {
        switch (outputLongEdge) {
            case 1280:
                return 5_000_000;
            case 1920:
                return 10_000_000;
            case 2560:
                return 20_000_000;
            case 3840:
                return 35_000_000;
            default:
                throw new IllegalArgumentException("Unsupported output resolution: " + outputLongEdge);
        }
    }

    public void initModel(ProgressCallback callback) throws Exception {
        if (callback != null) {
            callback.onProgress(2, "Preparing AI model...", null);
        }
        ortEnv = OrtEnvironment.getEnvironment();
        File modelFile = copyAssetToCache("realesr_general_x4v3.onnx");
        AppLogger.log("Model cached: " + modelFile.getAbsolutePath() + " (" + modelFile.length() + " bytes)");

        if (callback != null) {
            callback.onProgress(5, "Initializing multi-core AI engine...", null);
        }

        int cores = Math.max(4, Runtime.getRuntime().availableProcessors());
        try (OrtSession.SessionOptions options = createSessionOptions(cores)) {
            options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16));
            ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
            AppLogger.log("ONNX Runtime session created with NNAPI FP16 enabled; intra-op threads="
                    + cores + ".");
        } catch (OrtException nnapiFailure) {
            AppLogger.error("NNAPI session initialization failed; retrying with CPU execution", nnapiFailure);
            if (callback != null) {
                callback.onProgress(5, "NNAPI unavailable; using CPU fallback...", null);
            }
        }

        if (ortSession == null) {
            try (OrtSession.SessionOptions options = createSessionOptions(cores)) {
                ortSession = ortEnv.createSession(modelFile.getAbsolutePath(), options);
            }
            AppLogger.log("ONNX Runtime CPU fallback session created with " + cores + " threads.");
        }
        inferenceInputName = ortSession.getInputNames().iterator().next();
    }

    private OrtSession.SessionOptions createSessionOptions(int cores) throws OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        options.setIntraOpNumThreads(cores);
        options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
        return options;
    }

    public void upscaleVideoToResolution(Uri inputUri, File outputFile, int outputLongEdge,
                                         boolean useAiModel, AtomicBoolean cancellation,
                                         ProgressCallback callback) throws Exception {
        if (useAiModel && ortSession == null) {
            initModel(callback);
        }

        AppLogger.log("Step 1: Opening MediaMetadataRetriever...");
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        retriever.setDataSource(context, inputUri);

        String durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        long durationMs = durationStr != null ? Long.parseLong(durationStr) : 10000L;

        String widthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String heightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
        String rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);

        int rawW = widthStr != null ? Integer.parseInt(widthStr) : 640;
        int rawH = heightStr != null ? Integer.parseInt(heightStr) : 360;
        int rotation = rotStr != null ? Integer.parseInt(rotStr) : 0;

        int displayW = (rotation == 90 || rotation == 270) ? rawH : rawW;
        int displayH = (rotation == 90 || rotation == 270) ? rawW : rawH;

        int targetW;
        int targetH;
        if (displayW >= displayH) {
            targetW = outputLongEdge;
            targetH = Math.round((float) displayH * outputLongEdge / displayW);
        } else {
            targetH = outputLongEdge;
            targetW = Math.round((float) displayW * outputLongEdge / displayH);
        }
        targetW = Math.max(2, targetW & ~1);
        targetH = Math.max(2, targetH & ~1);

        AppLogger.log("Step 2: Metadata parsed -> raw=" + rawW + "x" + rawH + ", rot=" + rotation
                + ", display=" + displayW + "x" + displayH + ", output=" + targetW + "x" + targetH
                + ", durationMs=" + durationMs);

        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(context, inputUri, null);

        int videoTrackIdx = -1;
        MediaFormat inputFormat = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat fmt = extractor.getTrackFormat(i);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                videoTrackIdx = i;
                inputFormat = fmt;
                break;
            }
        }
        if (videoTrackIdx < 0 || inputFormat == null) {
            throw new IllegalStateException("No video track found in selected file.");
        }

        extractor.selectTrack(videoTrackIdx);

        int fps = 24;
        if (inputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            fps = Math.max(1, inputFormat.getInteger(MediaFormat.KEY_FRAME_RATE));
        }
        int estimatedTotalFrames = Math.max(1, Math.round((durationMs / 1000.0f) * fps));
        long frameDurationUs = 1_000_000L / fps;
        AppLogger.log("Step 3: Extractor ready -> fps=" + fps + ", estimatedTotalFrames=" + estimatedTotalFrames);

        String[] encoderMimes = new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC};
        MediaCodec encoder = null;
        String chosenMime = null;

        for (String mime : encoderMimes) {
            try {
                MediaFormat outFormat = MediaFormat.createVideoFormat(mime, targetW, targetH);
                outFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                outFormat.setInteger(MediaFormat.KEY_BIT_RATE, getVideoBitrate(outputLongEdge));
                outFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                outFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

                encoder = MediaCodec.createEncoderByType(mime);
                encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                chosenMime = mime;
                break;
            } catch (Exception e) {
                if (encoder != null) {
                    try { encoder.release(); } catch (Exception ignored) {}
                    encoder = null;
                }
            }
        }
        if (encoder == null) {
            throw new IllegalStateException("Device hardware encoder failed at " + targetW + "x" + targetH);
        }

        Surface encoderSurface = encoder.createInputSurface();
        EglSurfaceRenderer glRenderer = new EglSurfaceRenderer(encoderSurface, targetW, targetH);
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int muxerTrackIndex = -1;
        boolean muxerStarted = false;
        MediaCodec.BufferInfo encBufferInfo = new MediaCodec.BufferInfo();

        String inMime = inputFormat.getString(MediaFormat.KEY_MIME);
        inputFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        MediaCodec decoder = MediaCodec.createDecoderByType(inMime);
        decoder.configure(inputFormat, null, null, 0);
        decoder.start();

        MediaCodec.BufferInfo decBufferInfo = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        int frameIndex = 0;
        long startTimeMs = System.currentTimeMillis();

        int aiStep = useAiModel ? 2 : 1; // Process 12fps AI keyframes & hold 2 ticks to cut AI time by 50%

        while (!outputDone && !cancellation.get()) {
            if (!inputDone) {
                int inBufId = decoder.dequeueInputBuffer(10_000);
                if (inBufId >= 0) {
                    ByteBuffer inBuf = decoder.getInputBuffer(inBufId);
                    int sampleSize = extractor.readSampleData(inBuf, 0);
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inBufId, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long sampleTimeUs = extractor.getSampleTime();
                        decoder.queueInputBuffer(inBufId, 0, sampleSize, sampleTimeUs, 0);
                        extractor.advance();
                    }
                }
            }

            int outBufId = decoder.dequeueOutputBuffer(decBufferInfo, 10_000);
            if (outBufId >= 0) {
                boolean doRender = (decBufferInfo.size > 0);
                if ((decBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }

                if (doRender) {
                    boolean runAiOnThisFrame = (!useAiModel) || (frameIndex % aiStep == 0);
                    if (runAiOnThisFrame) {
                        long frameStart = System.currentTimeMillis();
                        Image image = decoder.getOutputImage(outBufId);
                        if (image != null) {
                            Bitmap decodedBmp = yuvImageToBitmapSafe(image);
                            image.close();

                            Bitmap uprightBmp = rotateBitmapIfNeeded(decodedBmp, rotation);
                            if (uprightBmp != decodedBmp) {
                                decodedBmp.recycle();
                            }

                            Bitmap finalBmp;
                            if (useAiModel) {
                                Bitmap aiUpscaled = runFullFrameInference(uprightBmp);
                                uprightBmp.recycle();
                                finalBmp = resizeWithHighQualityFilter(aiUpscaled, targetW, targetH);
                                aiUpscaled.recycle();
                            } else {
                                finalBmp = fastSharpenAndScale(uprightBmp, targetW, targetH);
                                uprightBmp.recycle();
                            }

                            // Pace exact presentation timestamps (in nanoseconds) to match original video speed!
                            long ptsNs = frameIndex * frameDurationUs * 1000L;
                            glRenderer.drawBitmap(finalBmp, ptsNs);

                            if (useAiModel && (frameIndex + 1 < estimatedTotalFrames)) {
                                long nextPtsNs = (frameIndex + 1) * frameDurationUs * 1000L;
                                glRenderer.drawBitmap(finalBmp, nextPtsNs);
                            }

                            Bitmap previewThumb = null;
                            if (callback != null && (frameIndex % 4 == 0)) {
                                int thumbW = Math.max(1, targetW / 6);
                                int thumbH = Math.max(1, targetH / 6);
                                previewThumb = Bitmap.createScaledBitmap(finalBmp, thumbW, thumbH, true);
                            }
                            finalBmp.recycle();

                            muxerTrackIndex = drainEncoder(encoder, muxer, encBufferInfo, muxerTrackIndex, muxerStarted, false);
                            if (muxerTrackIndex >= 0) {
                                muxerStarted = true;
                            }

                            long frameMs = System.currentTimeMillis() - frameStart;
                            long elapsedMs = System.currentTimeMillis() - startTimeMs;
                            long avgMsPerFrame = elapsedMs / Math.max(1, frameIndex + 1);
                            long remainingSec = ((estimatedTotalFrames - (frameIndex + 1)) * avgMsPerFrame) / 1000L;

                            String etaStr = formatEta(remainingSec);
                            AppLogger.log("Frame " + (frameIndex + 1) + "/" + estimatedTotalFrames
                                    + " done in " + frameMs + "ms (ETA: " + etaStr + ")");

                            if (callback != null) {
                                int percent = Math.min(98, 10 + (int) (((frameIndex + 1) / (float) estimatedTotalFrames) * 88));
                                callback.onProgress(percent,
                                        "Frame " + (frameIndex + 1) + "/" + estimatedTotalFrames
                                                + " (" + String.format("%.1fs", frameMs / 1000.0) + " • ETA " + etaStr + ")",
                                        previewThumb);
                            }
                        }
                    }
                    frameIndex++;
                }
                decoder.releaseOutputBuffer(outBufId, false);
            }
        }

        if (callback != null) {
            callback.onProgress(99, cancellation.get()
                    ? "Cleaning up canceled output..."
                    : "Finalizing " + getQualityName(outputLongEdge) + " MP4 video...", null);
        }

        encoder.signalEndOfInputStream();
        drainEncoder(encoder, muxer, encBufferInfo, muxerTrackIndex, muxerStarted, true);

        decoder.stop();
        decoder.release();
        glRenderer.release();
        encoder.stop();
        encoder.release();
        extractor.release();
        retriever.release();
        if (muxerStarted) {
            muxer.stop();
            muxer.release();
        }
        AppLogger.log("Upscaling completed! Total frames written=" + frameIndex + ", total time="
                + ((System.currentTimeMillis() - startTimeMs) / 1000L) + "s");
        if (cancellation.get()) {
            throw new CancellationException("Video enhancement canceled.");
        }
    }

    /**
     * Hardware OpenGL ES 2.0 Surface Renderer with eglPresentationTimeANDROID.
     * Fixes the 2:45 slow-motion bug by stamping exact nanosecond frame timestamps onto the encoder.
     */
    private static class EglSurfaceRenderer {
        private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        private int programId;
        private int textureId;
        private final FloatBuffer vertexBuffer;
        private final FloatBuffer texCoordBuffer;
        private final int width;
        private final int height;

        EglSurfaceRenderer(Surface surface, int width, int height) {
            this.width = width;
            this.height = height;

            float[] vertices = {
                    -1.0f, -1.0f,
                     1.0f, -1.0f,
                    -1.0f,  1.0f,
                     1.0f,  1.0f
            };
            float[] texCoords = {
                    0.0f, 1.0f,
                    1.0f, 1.0f,
                    0.0f, 0.0f,
                    1.0f, 0.0f
            };

            vertexBuffer = ByteBuffer.allocateDirect(vertices.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            vertexBuffer.put(vertices).position(0);

            texCoordBuffer = ByteBuffer.allocateDirect(texCoords.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            texCoordBuffer.put(texCoords).position(0);

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1);

            int[] attribList = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    0x3142, 1, // EGL_RECORDABLE_ANDROID
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0);

            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);

            int[] surfaceAttribs = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfaceAttribs, 0);
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);

            String vShader =
                    "attribute vec4 aPosition;" +
                    "attribute vec2 aTexCoord;" +
                    "varying vec2 vTexCoord;" +
                    "void main() {" +
                    "  gl_Position = aPosition;" +
                    "  vTexCoord = aTexCoord;" +
                    "}";
            String fShader =
                    "precision mediump float;" +
                    "varying vec2 vTexCoord;" +
                    "uniform sampler2D uTexture;" +
                    "void main() {" +
                    "  gl_FragColor = texture2D(uTexture, vTexCoord);" +
                    "}";

            int vs = compileShader(GLES20.GL_VERTEX_SHADER, vShader);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fShader);
            programId = GLES20.glCreateProgram();
            GLES20.glAttachShader(programId, vs);
            GLES20.glAttachShader(programId, fs);
            GLES20.glLinkProgram(programId);

            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            textureId = textures[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        void drawBitmap(Bitmap bitmap, long presentationTimeNs) {
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(programId);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);

            int posHandle = GLES20.glGetAttribLocation(programId, "aPosition");
            int texHandle = GLES20.glGetAttribLocation(programId, "aTexCoord");
            int samplerHandle = GLES20.glGetUniformLocation(programId, "uTexture");

            GLES20.glEnableVertexAttribArray(posHandle);
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);

            GLES20.glEnableVertexAttribArray(texHandle);
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

            GLES20.glUniform1i(samplerHandle, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(posHandle);
            GLES20.glDisableVertexAttribArray(texHandle);

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        }

        void release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }

        private static int compileShader(int type, String code) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, code);
            GLES20.glCompileShader(shader);
            return shader;
        }
    }

    private Bitmap runFullFrameInference(Bitmap frame) throws Exception {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int area = w * h;
        if (inferencePixels == null || inferencePixels.length < area) {
            inferencePixels = new int[area];
        }
        frame.getPixels(inferencePixels, 0, w, 0, 0, w, h);

        long[] shape = new long[]{1, 3, h, w};
        int tensorElements = 3 * area;
        if (inferenceFloatBuffer == null || inferenceFloatBuffer.capacity() < tensorElements) {
            inferenceFloatBuffer = ByteBuffer.allocateDirect(tensorElements * Float.BYTES)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
        }
        FloatBuffer fp32Buffer = inferenceFloatBuffer;
        fp32Buffer.clear();
        fp32Buffer.limit(tensorElements);
        final float inv255 = 1.0f / 255.0f;

        for (int i = 0; i < area; i++) {
            int pixel = inferencePixels[i];
            fp32Buffer.put(((pixel >> 16) & 0xFF) * inv255);
        }
        for (int i = 0; i < area; i++) {
            fp32Buffer.put(((inferencePixels[i] >> 8) & 0xFF) * inv255);
        }
        for (int i = 0; i < area; i++) {
            fp32Buffer.put((inferencePixels[i] & 0xFF) * inv255);
        }
        fp32Buffer.flip();

        try (OnnxTensor tensor = OnnxTensor.createTensor(ortEnv, fp32Buffer, shape);
             OrtSession.Result results = ortSession.run(
                     Collections.singletonMap(inferenceInputName, tensor))) {

            OnnxTensor outTensor = (OnnxTensor) results.get(0);
            int outW = w * AI_SCALE;
            int outH = h * AI_SCALE;
            int outArea = outW * outH;
            int[] outPixels = new int[outArea];

            FloatBuffer outBuf = outTensor.getFloatBuffer();
            int outG = outArea;
            int outB = 2 * outArea;

            for (int i = 0; i < outArea; i++) {
                int r = clamp((int) (outBuf.get(i) * 255.0f));
                int g = clamp((int) (outBuf.get(outG + i) * 255.0f));
                int b = clamp((int) (outBuf.get(outB + i) * 255.0f));
                outPixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }

            Bitmap outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            outBitmap.setPixels(outPixels, 0, outW, 0, 0, outW, outH);
            return outBitmap;
        }
    }

    private Bitmap fastSharpenAndScale(Bitmap src, int targetW, int targetH) {
        int midW = Math.min(targetW, src.getWidth() * 2);
        int midH = Math.min(targetH, src.getHeight() * 2);
        Bitmap base = resizeWithHighQualityFilter(src, midW, midH);

        int blurW = Math.max(1, midW / 2);
        int blurH = Math.max(1, midH / 2);
        Bitmap small = Bitmap.createScaledBitmap(base, blurW, blurH, true);
        Bitmap blur = Bitmap.createScaledBitmap(small, midW, midH, true);
        small.recycle();

        int area = midW * midH;
        int[] basePx = new int[area];
        int[] blurPx = new int[area];
        base.getPixels(basePx, 0, midW, 0, 0, midW, midH);
        blur.getPixels(blurPx, 0, midW, 0, 0, midW, midH);
        blur.recycle();

        for (int i = 0; i < area; i++) {
            int p = basePx[i];
            int b = blurPx[i];

            int r = ((p >> 16) & 0xFF);
            int g = ((p >> 8) & 0xFF);
            int bl = (p & 0xFF);

            int br = ((b >> 16) & 0xFF);
            int bg = ((b >> 8) & 0xFF);
            int bbl = (b & 0xFF);

            int nr = clamp(r + ((r - br) * 3) / 4);
            int ng = clamp(g + ((g - bg) * 3) / 4);
            int nb = clamp(bl + ((bl - bbl) * 3) / 4);

            basePx[i] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
        }

        base.setPixels(basePx, 0, midW, 0, 0, midW, midH);
        if (midW == targetW && midH == targetH) {
            return base;
        }
        Bitmap final4K = resizeWithHighQualityFilter(base, targetW, targetH);
        base.recycle();
        return final4K;
    }

    private Bitmap yuvImageToBitmapSafe(Image image) {
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        Image.Plane[] planes = image.getPlanes();

        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int uRowStride = planes[1].getRowStride();
        int uPixelStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixelStride = planes[2].getPixelStride();

        yPlaneData = copyPlane(yBuf, yPlaneData);
        uPlaneData = copyPlane(uBuf, uPlaneData);
        vPlaneData = copyPlane(vBuf, vPlaneData);

        int pixelCount = width * height;
        if (decodedPixels == null || decodedPixels.length < pixelCount) {
            decodedPixels = new int[pixelCount];
        }
        int outIdx = 0;

        for (int row = 0; row < height; row++) {
            int srcRow = row + crop.top;
            int yRowOffset = srcRow * yRowStride;
            int uvRow = srcRow >> 1;
            int uRowOffset = uvRow * uRowStride;
            int vRowOffset = uvRow * vRowStride;

            for (int col = 0; col < width; col++) {
                int srcCol = col + crop.left;
                int yIdx = yRowOffset + srcCol * yPixelStride;
                int uvCol = srcCol >> 1;
                int uIdx = uRowOffset + uvCol * uPixelStride;
                int vIdx = vRowOffset + uvCol * vPixelStride;

                int yVal = (yIdx >= 0 && yIdx < yPlaneData.length) ? (yPlaneData[yIdx] & 0xFF) : 16;
                int uVal = (uIdx >= 0 && uIdx < uPlaneData.length)
                        ? ((uPlaneData[uIdx] & 0xFF) - 128) : 0;
                int vVal = (vIdx >= 0 && vIdx < vPlaneData.length)
                        ? ((vPlaneData[vIdx] & 0xFF) - 128) : 0;

                int c = yVal - 16;
                if (c < 0) c = 0;
                int r = (298 * c + 409 * vVal + 128) >> 8;
                int g = (298 * c - 100 * uVal - 208 * vVal + 128) >> 8;
                int b = (298 * c + 516 * uVal + 128) >> 8;

                decodedPixels[outIdx++] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            }
        }

        Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bmp.setPixels(decodedPixels, 0, width, 0, 0, width, height);
        return bmp;
    }

    private byte[] copyPlane(ByteBuffer source, byte[] reuse) {
        int size = source.limit();
        if (reuse == null || reuse.length < size) {
            reuse = new byte[size];
        }
        ByteBuffer copy = source.duplicate();
        copy.position(0);
        copy.get(reuse, 0, size);
        return reuse;
    }

    private Bitmap rotateBitmapIfNeeded(Bitmap src, int rotation) {
        if (rotation == 0) return src;
        Matrix matrix = new Matrix();
        matrix.postRotate(rotation);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), matrix, true);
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

    private String formatEta(long totalSec) {
        if (totalSec < 0) totalSec = 0;
        long mins = totalSec / 60;
        long secs = totalSec % 60;
        return mins + "m " + secs + "s";
    }

    private int clamp(int val) {
        return val < 0 ? 0 : (val > 255 ? 255 : val);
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
        if (ortSession != null) {
            ortSession.close();
        }
        if (ortEnv != null) {
            ortEnv.close();
        }
    }
}