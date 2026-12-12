package com.example.videoupscaler;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.Log;

import org.tensorflow.lite.Interpreter;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

public class SuperResolutionEngine {
    private static final String TAG = "SuperResEngine";
    private static final String MODEL_FILENAME = "esrgan.tflite";
    private Interpreter tflite;
    private boolean hasModel = false;

    public SuperResolutionEngine(Context context) {
        try {
            MappedByteBuffer modelBuffer = loadModelFile(context, MODEL_FILENAME);
            Interpreter.Options options = new Interpreter.Options();
            options.setNumThreads(4);
            tflite = new Interpreter(modelBuffer, options);
            hasModel = true;
            Log.i(TAG, "Loaded TFLite Super-Resolution model successfully.");
        } catch (Exception e) {
            hasModel = false;
            Log.w(TAG, "No esrgan.tflite found in assets. Falling back to Bicubic + Unsharp Masking.");
        }
    }

    public boolean isUsingNeuralModel() {
        return hasModel;
    }

    private MappedByteBuffer loadModelFile(Context context, String modelName) throws IOException {
        AssetFileDescriptor fileDescriptor = context.getAssets().openFd(modelName);
        FileInputStream inputStream = new FileInputStream(fileDescriptor.getFileDescriptor());
        FileChannel fileChannel = inputStream.getChannel();
        long startOffset = fileDescriptor.getStartOffset();
        long declaredLength = fileDescriptor.getDeclaredLength();
        return fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength);
    }

    public Bitmap upscaleFrame(Bitmap input, int scaleFactor, boolean useAiIfAvailable) {
        if (useAiIfAvailable && hasModel && tflite != null) {
            try {
                return runTfliteInference(input, scaleFactor);
            } catch (Exception e) {
                Log.e(TAG, "TFLite inference error, falling back to detail enhancer", e);
            }
        }
        return upscaleWithDetailEnhancement(input, scaleFactor);
    }

    private Bitmap runTfliteInference(Bitmap input, int scaleFactor) {
        int width = input.getWidth();
        int height = input.getHeight();

        tflite.resizeInput(0, new int[]{1, height, width, 3});
        tflite.allocateTensors();

        ByteBuffer inputBuffer = ByteBuffer.allocateDirect(4 * height * width * 3);
        inputBuffer.order(ByteOrder.nativeOrder());

        int[] pixels = new int[width * height];
        input.getPixels(pixels, 0, width, 0, 0, width, height);
        for (int pixel : pixels) {
            inputBuffer.putFloat(((pixel >> 16) & 0xFF) / 255.0f);
            inputBuffer.putFloat(((pixel >> 8) & 0xFF) / 255.0f);
            inputBuffer.putFloat((pixel & 0xFF) / 255.0f);
        }

        int outWidth = width * scaleFactor;
        int outHeight = height * scaleFactor;
        ByteBuffer outputBuffer = ByteBuffer.allocateDirect(4 * outHeight * outWidth * 3);
        outputBuffer.order(ByteOrder.nativeOrder());

        tflite.run(inputBuffer, outputBuffer);
        outputBuffer.rewind();

        int[] outPixels = new int[outWidth * outHeight];
        for (int i = 0; i < outPixels.length; i++) {
            int r = clamp((int) (outputBuffer.getFloat() * 255.0f));
            int g = clamp((int) (outputBuffer.getFloat() * 255.0f));
            int b = clamp((int) (outputBuffer.getFloat() * 255.0f));
            outPixels[i] = Color.rgb(r, g, b);
        }

        Bitmap outBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
        outBitmap.setPixels(outPixels, 0, outWidth, 0, 0, outWidth, outHeight);
        return outBitmap;
    }

    public Bitmap upscaleWithDetailEnhancement(Bitmap src, int scaleFactor) {
        int targetW = src.getWidth() * scaleFactor;
        int targetH = src.getHeight() * scaleFactor;

        Bitmap scaled = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(scaled);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        canvas.drawBitmap(src, null, new android.graphics.Rect(0, 0, targetW, targetH), paint);

        return applyUnsharpMask(scaled, 0.55f);
    }

    private Bitmap applyUnsharpMask(Bitmap src, float amount) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] orig = new int[w * h];
        int[] result = new int[w * h];
        src.getPixels(orig, 0, w, 0, 0, w, h);

        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int idx = y * w + x;
                int c = orig[idx];
                int top = orig[(y - 1) * w + x];
                int bottom = orig[(y + 1) * w + x];
                int left = orig[y * w + (x - 1)];
                int right = orig[y * w + (x + 1)];

                int r = sharpenChannel((c >> 16) & 0xFF,
                        ((top >> 16) & 0xFF) + ((bottom >> 16) & 0xFF) + ((left >> 16) & 0xFF) + ((right >> 16) & 0xFF),
                        amount);
                int g = sharpenChannel((c >> 8) & 0xFF,
                        ((top >> 8) & 0xFF) + ((bottom >> 8) & 0xFF) + ((left >> 8) & 0xFF) + ((right >> 8) & 0xFF),
                        amount);
                int b = sharpenChannel(c & 0xFF,
                        (top & 0xFF) + (bottom & 0xFF) + (left & 0xFF) + (right & 0xFF),
                        amount);

                result[idx] = Color.rgb(r, g, b);
            }
        }

        for (int x = 0; x < w; x++) {
            result[x] = orig[x];
            result[(h - 1) * w + x] = orig[(h - 1) * w + x];
        }
        for (int y = 0; y < h; y++) {
            result[y * w] = orig[y * w];
            result[y * w + (w - 1)] = orig[y * w + (w - 1)];
        }

        Bitmap sharpened = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        sharpened.setPixels(result, 0, w, 0, 0, w, h);
        return sharpened;
    }

    private int sharpenChannel(int center, int neighborSum, float amount) {
        float blur = (center * 4.0f + neighborSum) / 8.0f;
        int val = Math.round(center + amount * (center - blur));
        return clamp(val);
    }

    private int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    public void close() {
        if (tflite != null) {
            tflite.close();
            tflite = null;
        }
    }
}
