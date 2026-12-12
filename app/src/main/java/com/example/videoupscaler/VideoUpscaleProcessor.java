package com.example.videoupscaler;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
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
        String rotationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);

        long durationMs = durationStr != null ? Long.parseLong(durationStr) : 1000L;
        int rawWidth = widthStr != null ? Integer.parseInt(widthStr) : 640;
        int rawHeight = heightStr != null ? Integer.parseInt(heightStr) : 360;
        int rotation = rotationStr != null ? Integer.parseInt(rotationStr) : 0;

        int srcWidth = (rotation == 90 || rotation == 270) ? rawHeight : rawWidth;
        int srcHeight = (rotation == 90 || rotation == 270) ? rawWidth : rawHeight;

        int outWidth = alignTo16(srcWidth * scaleFactor);
        int outHeight = alignTo16(srcHeight * scaleFactor);
        int fps = 24;
        int totalFrames = Math.max(1, (int) ((durationMs / 1000.0) * fps));

        File tempVideoFile = new File(context.getCacheDir(), "upscaled_temp_" + System.currentTimeMillis() + ".mp4");

        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, outWidth * outHeight * 6);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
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
        long maxVideoPtsUs = durationMs * 1000L;

        for (int frameIdx = 0; frameIdx < totalFrames; frameIdx++) {
            long ptsUs = frameIdx * frameStepUs;
            Bitmap frame = retriever.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (frame == null) {
                continue;
            }

            Bitmap upscaled = engine.upscaleFrame(frame, scaleFactor, useAiModel);
            frame.recycle();

            Bitmap exactSize = (upscaled.getWidth() == outWidth && upscaled.getHeight() == outHeight)
                    ? upscaled
                    : Bitmap.createScaledBitmap(upscaled, outWidth, outHeight, true);
            if (exactSize != upscaled) {
                upscaled.recycle();
            }

            byte[] yuvData = bitmapToNV12(exactSize, outWidth, outHeight);

            int inputBufferIndex = encoder.dequeueInputBuffer(10000);
            if (inputBufferIndex >= 0) {
                ByteBuffer inputBuffer = encoder.getInputBuffer(inputBufferIndex);
                if (inputBuffer != null) {
                    inputBuffer.clear();
                    inputBuffer.put(yuvData);
                    encoder.queueInputBuffer(inputBufferIndex, 0, yuvData.length, ptsUs, 0);
                }
            }

            int percent = (int) (((frameIdx + 1) / (float) totalFrames) * 90);
            Bitmap previewCopy = exactSize.copy(Bitmap.Config.ARGB_8888, false);
            exactSize.recycle();

            if (callback != null) {
                callback.onProgress(percent, "Upscaling frame " + (frameIdx + 1) + " / " + totalFrames, previewCopy);
            }

            while (true) {
                int outIndex = encoder.dequeueOutputBuffer(bufferInfo, 5000);
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        videoTrackIndex = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outIndex >= 0) {
                    ByteBuffer encodedData = encoder.getOutputBuffer(outIndex);
                    if (encodedData != null && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0 && muxerStarted) {
                        encodedData.position(bufferInfo.offset);
                        encodedData.limit(bufferInfo.offset + bufferInfo.size);
                        muxer.writeSampleData(videoTrackIndex, encodedData, bufferInfo);
                    }
                    encoder.releaseOutputBuffer(outIndex, false);
                }
            }
        }

        int eosInputIndex = encoder.dequeueInputBuffer(10000);
        if (eosInputIndex >= 0) {
            encoder.queueInputBuffer(eosInputIndex, 0, 0, totalFrames * frameStepUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        }

        while (true) {
            int outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10000);
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                continue;
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    videoTrackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (outIndex >= 0) {
                ByteBuffer encodedData = encoder.getOutputBuffer(outIndex);
                if (encodedData != null && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0 && muxerStarted) {
                    encodedData.position(bufferInfo.offset);
                    encodedData.limit(bufferInfo.offset + bufferInfo.size);
                    muxer.writeSampleData(videoTrackIndex, encodedData, bufferInfo);
                }
                encoder.releaseOutputBuffer(outIndex, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }

        if (sourceAudioTrack != -1 && muxerStarted) {
            if (callback != null) {
                callback.onProgress(95, "Merging original audio track...", null);
            }
            audioExtractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            ByteBuffer audioBuf = ByteBuffer.allocate(256 * 1024);
            MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
            while (true) {
                int sampleSize = audioExtractor.readSampleData(audioBuf, 0);
                if (sampleSize < 0) break;
                long sampleTime = audioExtractor.getSampleTime();
                if (sampleTime > maxVideoPtsUs) break;

                audioInfo.offset = 0;
                audioInfo.size = sampleSize;
                audioInfo.presentationTimeUs = sampleTime;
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

    private static byte[] bitmapToNV12(Bitmap bitmap, int width, int height) {
        int[] argb = new int[width * height];
        bitmap.getPixels(argb, 0, width, 0, 0, width, height);

        int frameSize = width * height;
        byte[] yuv = new byte[frameSize * 3 / 2];
        int yIndex = 0;
        int uvIndex = frameSize;

        for (int j = 0; j < height; j++) {
for (int i = 0; i < width; i++) {
int pixel = argb[j * width + i];
int r = (pixel >> 16) & 0xFF;
int g = (pixel >> 8) & 0xFF;
int b = pixel & 0xFF;
int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
yuv[yIndex++] = (byte) Math.max(0, Math.min(255, y));
if (j % 2 == 0 && i % 2 == 0) {
int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
yuv[uvIndex++] = (byte) Math.max(0, Math.min(255, u));
yuv[uvIndex++] = (byte) Math.max(0, Math.min(255, v));
}
}
}
return yuv;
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
