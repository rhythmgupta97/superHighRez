package com.example.videoupscaler;

import android.Manifest;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private Button btnSelectVideo;
    private Button btnUpscale;
    private Button btnHelpLogs;
    private TextView tvSelectedVideo;
    private TextView tvEstimate;
    private TextView tvStatus;
    private Spinner spinnerMode;
    private Spinner spinnerQuality;
    private ProgressBar progressBar;
    private ImageView ivPreview;

    private Uri selectedVideoUri;
    private int estimateRequestId;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final int[] OUTPUT_LONG_EDGES = {1280, 1920, 2560, 3840};
    private static final String[] QUALITY_OPTIONS = {"720p (HD)", "1080p (Full HD)", "2K (1440p)", "4K (2160p)"};
    private static final String[] MODEL_OPTIONS = {"AI enhancement (slower, more detail)", "Fast enhancement"};

    private final ActivityResultLauncher<String> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), isGranted -> {
                if (isGranted) {
                    openVideoPicker();
                } else {
                    AppLogger.log("Storage/Media permission denied by user.");
                    Toast.makeText(this, "Permission required to select video", Toast.LENGTH_SHORT).show();
                }
            });

    private final ActivityResultLauncher<String[]> pickVideoLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) {
                    selectedVideoUri = uri;
                    if (tvSelectedVideo != null) {
                        tvSelectedVideo.setText("Selected: " + getDisplayName(uri));
                    }
                    if (tvStatus != null) {
                        tvStatus.setText("Ready to upscale");
                    }
                    if (btnUpscale != null) {
                        btnUpscale.setEnabled(true);
                    }
                    AppLogger.log("Selected video URI: " + uri);
                    updateEstimate();
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        AppLogger.log("MainActivity onCreate initialized.");

        btnSelectVideo = findViewById(R.id.btnSelectVideo);
        btnUpscale = findViewById(R.id.btnUpscale);
        btnHelpLogs = findViewById(R.id.btnHelpLogs);
        tvSelectedVideo = findViewById(R.id.tvSelectedFile);
        tvEstimate = findViewById(R.id.tvEstimate);
        tvStatus = findViewById(R.id.tvStatus);
        spinnerMode = findViewById(R.id.spinnerMode);
        spinnerQuality = findViewById(R.id.spinnerQuality);
        progressBar = findViewById(R.id.progressBar);
        ivPreview = findViewById(R.id.ivPreview);

        if (spinnerMode != null) {
            ArrayAdapter<String> adapter = new ArrayAdapter<>(
                    this, android.R.layout.simple_spinner_dropdown_item, MODEL_OPTIONS);
            spinnerMode.setAdapter(adapter);
            spinnerMode.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    updateEstimate();
                }

                @Override
                public void onNothingSelected(android.widget.AdapterView<?> parent) {
                }
            });
        }

        if (spinnerQuality != null) {
            ArrayAdapter<String> adapter = new ArrayAdapter<>(
                    this, android.R.layout.simple_spinner_dropdown_item, QUALITY_OPTIONS);
            spinnerQuality.setAdapter(adapter);
            spinnerQuality.setSelection(3);
            spinnerQuality.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    updateEstimate();
                }

                @Override
                public void onNothingSelected(android.widget.AdapterView<?> parent) {
                }
            });
        }

        if (btnUpscale != null) {
            btnUpscale.setEnabled(false);
            btnUpscale.setOnClickListener(v -> startUpscaling());
        }

        if (btnSelectVideo != null) {
            btnSelectVideo.setOnClickListener(v -> checkPermissionAndPickVideo());
        }
        if (btnHelpLogs != null) {
            btnHelpLogs.setOnClickListener(v -> exportDebugLogs());
        }
    }

    private void checkPermissionAndPickVideo() {
        String permission = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE;

        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            openVideoPicker();
        } else {
            permissionLauncher.launch(permission);
        }
    }

    private void openVideoPicker() {
        pickVideoLauncher.launch(new String[]{"video/*"});
    }

    private String getDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameColumn >= 0) {
                    return cursor.getString(nameColumn);
                }
            }
        } catch (Exception e) {
            AppLogger.error("Could not read selected video name", e);
        }
        String path = uri.getLastPathSegment();
        return path != null ? path : "video";
    }

    private void updateEstimate() {
        if (selectedVideoUri == null || tvEstimate == null) {
            return;
        }

        final Uri inputUri = selectedVideoUri;
        final int requestId = ++estimateRequestId;
        final int qualityIndex = spinnerQuality != null
                ? Math.max(0, Math.min(OUTPUT_LONG_EDGES.length - 1, spinnerQuality.getSelectedItemPosition()))
                : OUTPUT_LONG_EDGES.length - 1;
        final boolean useAiModel = spinnerMode == null || spinnerMode.getSelectedItemPosition() == 0;
        tvEstimate.setText("Estimated time: calculating...");

        executor.execute(() -> {
            try {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                long durationMs;
                int width;
                int height;
                try {
                    retriever.setDataSource(this, inputUri);
                    durationMs = parseMetadata(retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_DURATION), 0L);
                    width = (int) parseMetadata(retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1280L);
                    height = (int) parseMetadata(retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 720L);
                } finally {
                    retriever.release();
                }

                if (durationMs <= 0 || width <= 0 || height <= 0) {
                    throw new IllegalStateException("Video duration or dimensions are unavailable.");
                }

                long fileSizeBytes = getFileSize(inputUri);
                String mimeType = getContentResolver().getType(inputUri);
                if (mimeType == null) {
                    String fileName = getDisplayName(inputUri).toLowerCase(Locale.US);
                    if (fileName.endsWith(".webm")) {
                        mimeType = "video/webm";
                    } else if (fileName.endsWith(".3gp")) {
                        mimeType = "video/3gpp";
                    } else if (fileName.endsWith(".mkv")) {
                        mimeType = "video/x-matroska";
                    }
                }
                double estimateSeconds = estimateProcessingSeconds(
                        durationMs / 1000.0,
                        width,
                        height,
                        fileSizeBytes,
                        mimeType,
                        OUTPUT_LONG_EDGES[qualityIndex],
                        useAiModel);
                String estimate = formatDuration(estimateSeconds);
                runOnUiThread(() -> {
                    if (requestId == estimateRequestId && tvEstimate != null) {
                        tvEstimate.setText("Estimated time: about " + estimate
                                + " (varies by device and video)");
                    }
                });
            } catch (Exception e) {
                AppLogger.error("Could not estimate processing time", e);
                runOnUiThread(() -> {
                    if (requestId == estimateRequestId && tvEstimate != null) {
                        tvEstimate.setText("Estimated time unavailable for this video");
                    }
                });
            }
        });
    }

    private long parseMetadata(String value, long fallback) {
        try {
            return value != null ? Long.parseLong(value) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private long getFileSize(Uri uri) {
        try (AssetFileDescriptor descriptor = getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (descriptor != null && descriptor.getLength() >= 0) {
                return descriptor.getLength();
            }
        } catch (Exception e) {
            AppLogger.log("Selected video size unavailable: " + e.getMessage());
        }

        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) {
                    return cursor.getLong(sizeColumn);
                }
            }
        } catch (Exception e) {
            AppLogger.log("Could not query selected video size: " + e.getMessage());
        }
        return -1L;
    }

    private double estimateProcessingSeconds(double durationSeconds, int width, int height,
                                             long fileSizeBytes, String mimeType,
                                             int outputLongEdge, boolean useAiModel) {
        double qualityFactor = Math.pow(outputLongEdge / 1280.0, 1.57);
        double sourcePixels = Math.max(1.0, (double) width * height);
        double sourceResolutionFactor = clamp(Math.sqrt(sourcePixels / (1280.0 * 720.0)), 0.8, 1.6);
        double fileSizeFactor = 1.0;
        if (fileSizeBytes > 0 && durationSeconds > 0) {
            double bitrateMbps = fileSizeBytes * 8.0 / durationSeconds / 1_000_000.0;
            fileSizeFactor = clamp(Math.sqrt(bitrateMbps / 8.0), 0.8, 1.3);
        }
        double fileTypeFactor = 1.0;
        if (mimeType != null && mimeType.equalsIgnoreCase("video/webm")) {
            fileTypeFactor = 1.05;
        } else if (mimeType != null && (mimeType.equalsIgnoreCase("video/3gpp")
                || mimeType.equalsIgnoreCase("video/x-matroska"))) {
            fileTypeFactor = 1.1;
        }
        double modelFactor = useAiModel ? 1.0 : 0.55;

        // Calibrated to roughly 2m 30s for one minute of 720p AI processing on a typical phone.
        return durationSeconds * 2.5 * qualityFactor * sourceResolutionFactor
                * fileSizeFactor * fileTypeFactor * modelFactor;
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private String formatDuration(double seconds) {
        long roundedSeconds = Math.max(30L, Math.round(seconds / 30.0) * 30L);
        long hours = roundedSeconds / 3600;
        long minutes = (roundedSeconds % 3600) / 60;
        long remainingSeconds = roundedSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.getDefault(), "%d hr %d min", hours, minutes);
        }
        if (minutes > 0) {
            return remainingSeconds == 0
                    ? String.format(Locale.getDefault(), "%d min", minutes)
                    : String.format(Locale.getDefault(), "%d min %d sec", minutes, remainingSeconds);
        }
        return String.format(Locale.getDefault(), "%d sec", remainingSeconds);
    }

    private void exportDebugLogs() {
        try {
            String savedPath = AppLogger.saveLogsToDownloads(this);
            if (tvStatus != null) {
                tvStatus.setText("Logs saved to: " + savedPath);
            }
            Toast.makeText(this, "Saved to " + savedPath, Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            AppLogger.error("Failed to export debug logs", t);
            if (tvStatus != null) {
                tvStatus.setText("Log export failed: " + t.getMessage());
            }
        }
    }

    private void startUpscaling() {
        if (selectedVideoUri == null) {
            return;
        }

        if (btnSelectVideo != null) btnSelectVideo.setEnabled(false);
        if (btnUpscale != null) btnUpscale.setEnabled(false);
        if (spinnerMode != null) spinnerMode.setEnabled(false);
        if (spinnerQuality != null) spinnerQuality.setEnabled(false);
        if (progressBar != null) {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setProgress(0);
        }

        boolean useAiModel = (spinnerMode == null) || (spinnerMode.getSelectedItemPosition() == 0);
        int qualityIndex = spinnerQuality != null
                ? Math.max(0, Math.min(OUTPUT_LONG_EDGES.length - 1, spinnerQuality.getSelectedItemPosition()))
                : OUTPUT_LONG_EDGES.length - 1;
        int outputLongEdge = OUTPUT_LONG_EDGES[qualityIndex];
        String qualityName = QUALITY_OPTIONS[qualityIndex];
        Uri inputUri = selectedVideoUri;

        executor.execute(() -> {
            try {
                Uri outputUri = VideoUpscaleProcessor.upscaleVideo(
                        this,
                        inputUri,
                        outputLongEdge,
                        useAiModel,
                        (percent, status, latestFrame) -> runOnUiThread(() -> {
                            if (progressBar != null) progressBar.setProgress(percent);
                            if (tvStatus != null) tvStatus.setText(status);
                            if (ivPreview != null && latestFrame != null) {
                                ivPreview.setImageBitmap(latestFrame);
                            }
                        })
                );

                Uri galleryUri = copyVideoToPublicGallery(outputUri);
                AppLogger.log("Saved final " + qualityName + " video to gallery: " + galleryUri);

                runOnUiThread(() -> {
                    if (progressBar != null) progressBar.setProgress(100);
                    if (progressBar != null) progressBar.setVisibility(View.GONE);
                    if (tvStatus != null) tvStatus.setText("Done! Saved to Movies/AIVideoUpscaler");
                    if (btnSelectVideo != null) btnSelectVideo.setEnabled(true);
                    if (btnUpscale != null) btnUpscale.setEnabled(true);
                    if (spinnerMode != null) spinnerMode.setEnabled(true);
                    if (spinnerQuality != null) spinnerQuality.setEnabled(true);
                    Toast.makeText(this, qualityName + " enhancement complete!", Toast.LENGTH_LONG).show();
                });

            } catch (Throwable t) {
                AppLogger.error("UI caught upscaling failure", t);
                runOnUiThread(() -> {
                    if (tvStatus != null) {
                        tvStatus.setText("Error: " + t.getClass().getSimpleName() + " - " + t.getMessage());
                    }
                    if (btnSelectVideo != null) btnSelectVideo.setEnabled(true);
                    if (btnUpscale != null) btnUpscale.setEnabled(true);
                    if (spinnerMode != null) spinnerMode.setEnabled(true);
                    if (spinnerQuality != null) spinnerQuality.setEnabled(true);
                    if (progressBar != null) progressBar.setVisibility(View.GONE);
                });
            }
        });
    }

    private Uri copyVideoToPublicGallery(Uri sourceFileUri) throws Exception {
        if (sourceFileUri == null || sourceFileUri.getPath() == null) {
            return sourceFileUri;
        }
        File sourceFile = new File(sourceFileUri.getPath());
        if (!sourceFile.exists()) {
            return sourceFileUri;
        }

        String fileName = sourceFile.getName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AIVideoUpscaler");

            Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            Uri galleryUri = getContentResolver().insert(collection, values);
            if (galleryUri != null) {
                try (FileInputStream fis = new FileInputStream(sourceFile);
                     OutputStream os = getContentResolver().openOutputStream(galleryUri)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = fis.read(buffer)) != -1) {
                        os.write(buffer, 0, read);
                    }
                }
                return galleryUri;
            }
        }
        return sourceFileUri;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}