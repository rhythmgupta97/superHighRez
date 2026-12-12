package com.example.videoupscaler;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

public class VideoUpscaleProcessor {

    public interface ProgressCallback {
        void onProgress(int percent, String status, Bitmap latestFrame);
    }

    public static Uri upscaleVideo(
            Context context,
            Uri inputUri,
            SuperResolutionEngine engine,
            int scaleFactor,
            boolean useAiModel,
            ProgressCallback callback
    ) throws Exception {

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        retriever.setDataSource(context, inputUri);

        String durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        String widthStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String heightStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);

        long durationMs = durationStr != null ? Long.parseLong(durationStr) : 1000L;
        int srcWidth = widthStr != null ? Integer.parseInt(widthStr) : 640;
        int srcHeight = heightStr != null ? Integer.parseInt(heightStr) : 360;

        int outWidth = alignTo16(srcWidth * scaleFactor);
        int outHeight = alignTo16(srcHeight * scaleFactor);
        int fps = 24;
        int totalFrames = Math.max(1, (int) ((durationMs / 1000.0) * fps));

        File tempVideoFile = new File(context.getCacheDir(), "upscaled_temp_" + System.currentTimeMillis() + ".mp4");

        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, outWidth * outHeight * 6);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface inputSurface = encoder.createInputSurface();
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(tempVideoFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int videoTrackIndex = -1;
        int audioTrackIndex = -1;
        boolean muxerStarted = false;

        MediaExtractor audioExtractor = new MediaExtractor();
        audioExtractor.setDataSource(context, inputUri, null);
        int sourceAudioTrack = -1;
        for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
            MediaFormat trackFormat = audioExtractor.getTrackFormat(i);
            String mime = trackFormat.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                sourceAudioTrack = i;
                audioExtractor.selectTrack(i);
                audioTrackIndex = muxer.addTrack(trackFormat);
                break;
            }
        }

        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        long frameStepUs = 1_000_000L / fps;

        for (int frameIdx = 0; frameIdx < totalFrames; frameIdx++) {
            long ptsUs = frameIdx * frameStepUs;
            Bitmap frame = retriever.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (frame == null) {
                continue;
            }

            Bitmap upscaled = engine.upscaleFrame(frame, scaleFactor, useAiModel);
            frame.recycle();

            Canvas surfaceCanvas = inputSurface.lockCanvas(null);
            surfaceCanvas.drawBitmap(upscaled, null, new Rect(0, 0, outWidth, outHeight), null);
            inputSurface.unlockCanvasAndPost(surfaceCanvas);

            int percent = (int) (((frameIdx + 1) / (float) totalFrames) * 90);
            Bitmap previewCopy = upscaled.copy(Bitmap.Config.ARGB_8888, false);
            upscaled.recycle();

            if (callback != null) {
                callback.onProgress(percent, "Upscaling frame " + (frameIdx + 1) + " / " + totalFrames, previewCopy);
            }

            videoTrackIndex = drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, false);
            if (videoTrackIndex != -1 && !muxerStarted) {
                muxerStarted = true;
            }
        }

        encoder.signalEndOfInputStream();
        videoTrackIndex = drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, true);

        if (sourceAudioTrack != -1 && muxerStarted) {
            if (callback != null) {
                callback.onProgress(95, "Merging original audio track...", null);
            }
            ByteBuffer audioBuf = ByteBuffer.allocate(256 * 1024);
            MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
            while (true) {
                int sampleSize = audioExtractor.readSampleData(audioBuf, 0);
                if (sampleSize < 0) break;
                audioInfo.offset = 0;
                audioInfo.size = sampleSize;
                audioInfo.presentationTimeUs = audioExtractor.getSampleTime();
                audioInfo.flags = audioExtractor.getSampleFlags();
                muxer.writeSampleData(audioTrackIndex, audioBuf, audioInfo);
                audioExtractor.advance();
            }
        }

        audioExtractor.release();
        retriever.release();
        encoder.stop();
        encoder.release();
        if (muxerStarted) {
            muxer.stop();
        }
        muxer.release();

        Uri savedUri = saveToMediaStore(context, tempVideoFile);
        tempVideoFile.delete();
        return savedUri;
    }

    private static int drainEncoder(
            MediaCodec encoder,
            MediaMuxer muxer,
            MediaCodec.BufferInfo bufferInfo,
            int videoTrackIndex,
            boolean muxerStarted,
            boolean endOfStream
    ) {
        final int TIMEOUT_US = 10000;
        while (true) {
            int outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US);
            if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break;
            } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat newFormat = encoder.getOutputFormat();
                videoTrackIndex = muxer.addTrack(newFormat);
                muxer.start();
                muxerStarted = true;
            } else if (outputBufferIndex >= 0) {
                ByteBuffer encodedData = encoder.getOutputBuffer(outputBufferIndex);
                if (encodedData != null && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0 && muxerStarted) {
                    encodedData.position(bufferInfo.offset);
                    encodedData.limit(bufferInfo.offset + bufferInfo.size);
                    muxer.writeSampleData(videoTrackIndex, encodedData, bufferInfo);
                }
                encoder.releaseOutputBuffer(outputBufferIndex, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
        return videoTrackIndex;
    }

    private static Uri saveToMediaStore(Context context, File videoFile) throws Exception {
        String fileName = "Upscaled_AI_" + System.currentTimeMillis() + ".mp4";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AIVideoUpscaler");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
        }

        Uri collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        Uri itemUri = context.getContentResolver().insert(collection, values);
        if (itemUri == null) {
            throw new IllegalStateException("Failed to create MediaStore entry");
        }

        try (OutputStream out = context.getContentResolver().openOutputStream(itemUri);
             FileInputStream in = new FileInputStream(videoFile)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            context.getContentResolver().update(itemUri, values, null, null);
        }

        return itemUri;
    }

    private static int alignTo16(int value) {
        return (value + 15) & ~15;
    }
}
