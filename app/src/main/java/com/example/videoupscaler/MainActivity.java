package com.example.videoupscaler;

import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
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
import android.widget.VideoView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.tabs.TabLayout;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {

    private Button btnSelectVideo;
    private Button btnUpscale;
    private Button btnCancel;
    private Button btnCancelPreview;
    private Button btnConfirmEnhancement;
    private Button btnHelpLogs;
    private TextView tvSelectedVideo;
    private TextView tvEstimate;
    private TextView tvStatus;
    private TextView tvQueue;
    private TextView tvPreviewStatus;
    private Spinner spinnerMode;
    private Spinner spinnerQuality;
    private ProgressBar progressBar;
    private ProgressBar previewProgress;
    private ImageView ivPreview;
    private VideoView introVideo;
    private View introOverlay;
    private View[] tabPages;
    private TabLayout mainTabs;

    private Uri selectedVideoUri;
    private int estimateRequestId;
    private final ExecutorService estimateExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService processingExecutor = Executors.newSingleThreadExecutor();
    private final Queue<VideoJob> videoQueue = new ArrayDeque<>();
    private final List<VideoSelection> stagedVideos = new ArrayList<>();
    private AtomicBoolean activeCancellation;
    private VideoJob activeJob;
    private Bitmap previewBitmap;
    private boolean processing;
    private boolean introDismissed;
    private static final int[] OUTPUT_LONG_EDGES = {1280, 1920, 2560, 3840};
    private static final String[] QUALITY_OPTIONS = {"720p (HD)", "1080p (Full HD)", "2K (1440p)", "4K (2160p)"};
    private static final String[] MODEL_OPTIONS = {"AI enhancement (slower, more detail)", "Fast enhancement"};

    private final ActivityResultLauncher<String[]> pickVideoLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) {
                    return;
                }

                List<String> names = new ArrayList<>();
                for (Uri uri : uris) {
                    try {
                        getContentResolver().takePersistableUriPermission(
                                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException e) {
                        AppLogger.log("Persistable video permission unavailable: " + e.getMessage());
                    }
                    String name = getDisplayName(uri);
                    names.add(name);
                    stagedVideos.add(new VideoSelection(uri, name));
                    AppLogger.log("Selected video URI: " + uri);
                }
                selectedVideoUri = uris.get(uris.size() - 1);
                renderStagedVideos();
                updateEstimate();
                mainTabs.getTabAt(1).select();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        AppLogger.log("MainActivity onCreate initialized.");

        btnSelectVideo = findViewById(R.id.btnSelectVideo);
        btnUpscale = findViewById(R.id.btnUpscale);
        btnCancel = findViewById(R.id.btnCancel);
        btnCancelPreview = findViewById(R.id.btnCancelPreview);
        btnConfirmEnhancement = findViewById(R.id.btnConfirmEnhancement);
        btnHelpLogs = findViewById(R.id.btnHelpLogs);
        tvSelectedVideo = findViewById(R.id.tvSelectedFile);
        tvEstimate = findViewById(R.id.tvEstimate);
        tvStatus = findViewById(R.id.tvStatus);
        tvQueue = findViewById(R.id.tvQueue);
        tvPreviewStatus = findViewById(R.id.tvPreviewStatus);
        spinnerMode = findViewById(R.id.spinnerMode);
        spinnerQuality = findViewById(R.id.spinnerQuality);
        progressBar = findViewById(R.id.progressBar);
        previewProgress = findViewById(R.id.previewProgress);
        ivPreview = findViewById(R.id.ivPreview);
        introVideo = findViewById(R.id.introVideo);
        introOverlay = findViewById(R.id.introOverlay);

        tabPages = new View[]{
                findViewById(R.id.pageVideo),
                findViewById(R.id.pageSettings),
                findViewById(R.id.pageQueue),
                findViewById(R.id.pagePreview)
        };
        mainTabs = findViewById(R.id.mainTabs);
        mainTabs.addTab(mainTabs.newTab().setText("Videos"));
        mainTabs.addTab(mainTabs.newTab().setText("Enhance"));
        mainTabs.addTab(mainTabs.newTab().setText("Queue"));
        mainTabs.addTab(mainTabs.newTab().setText("Preview"));
        mainTabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override
            public void onTabSelected(TabLayout.Tab tab) {
                for (int i = 0; i < tabPages.length; i++) {
                    tabPages[i].setVisibility(i == tab.getPosition() ? View.VISIBLE : View.GONE);
                }
            }

            @Override
            public void onTabUnselected(TabLayout.Tab tab) {
            }

            @Override
            public void onTabReselected(TabLayout.Tab tab) {
            }
        });

        introVideo.setOnCompletionListener(mp -> fadeOutIntro());
        introVideo.setOnErrorListener((mp, what, extra) -> {
            AppLogger.log("Could not play intro video (what=" + what + ", extra=" + extra + ").");
            fadeOutIntro();
            return true;
        });
        if (savedInstanceState == null) {
            showIntroOnce();
        } else {
            introOverlay.setVisibility(View.GONE);
        }
        cleanupAbortedOutputs();

        if (spinnerMode != null) {
            ArrayAdapter<String> adapter = new ArrayAdapter<>(
                    this, R.layout.spinner_item, MODEL_OPTIONS);
            adapter.setDropDownViewResource(R.layout.spinner_item);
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
                    this, R.layout.spinner_item, QUALITY_OPTIONS);
            adapter.setDropDownViewResource(R.layout.spinner_item);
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

        btnUpscale.setOnClickListener(v -> processNextQueuedVideo());
        btnCancel.setOnClickListener(v -> cancelActiveVideo());
        btnCancelPreview.setOnClickListener(v -> cancelActiveVideo());
        btnConfirmEnhancement.setOnClickListener(v -> confirmEnhancementSettings());
        btnSelectVideo.setOnClickListener(v -> openVideoPicker());
        if (btnHelpLogs != null) {
            btnHelpLogs.setOnClickListener(v -> exportDebugLogs());
        }
        updateQueueDisplay();
    }

    private void showIntroOnce() {
        introOverlay.setVisibility(View.VISIBLE);
        introOverlay.setAlpha(1f);
        introVideo.setVideoURI(Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.intro));
        introVideo.start();
    }

    private void fadeOutIntro() {
        if (introDismissed) {
            return;
        }
        introDismissed = true;
        introOverlay.animate()
                .alpha(0f)
                .setDuration(650)
                .withEndAction(() -> introOverlay.setVisibility(View.GONE))
                .start();
    }

    private void renderStagedVideos() {
        if (stagedVideos.isEmpty()) {
            tvSelectedVideo.setText(R.string.no_videos_selected);
            return;
        }
        StringBuilder text = new StringBuilder("Selected for enhancement:\n");
        for (VideoSelection selection : stagedVideos) {
            text.append(selection.name).append('\n');
        }
        tvSelectedVideo.setText(text.toString().trim());
        tvStatus.setText(stagedVideos.size() + " video(s) ready for settings");
    }

    private void confirmEnhancementSettings() {
        if (stagedVideos.isEmpty()) {
            Toast.makeText(this, "Select at least one video first", Toast.LENGTH_SHORT).show();
            mainTabs.getTabAt(0).select();
            return;
        }

        int qualityIndex = spinnerQuality != null
                ? Math.max(0, Math.min(OUTPUT_LONG_EDGES.length - 1, spinnerQuality.getSelectedItemPosition()))
                : OUTPUT_LONG_EDGES.length - 1;
        boolean useAiModel = spinnerMode == null || spinnerMode.getSelectedItemPosition() == 0;
        List<String> queuedNames = new ArrayList<>();
        for (VideoSelection selection : stagedVideos) {
            queuedNames.add(selection.name);
            videoQueue.add(new VideoJob(selection.uri, selection.name, OUTPUT_LONG_EDGES[qualityIndex],
                    QUALITY_OPTIONS[qualityIndex], useAiModel));
        }
        tvSelectedVideo.setText("Added " + queuedNames.size() + " video(s):\n"
                + String.join("\n", queuedNames));
        tvStatus.setText(queuedNames.size() + " video(s) added to queue");
        stagedVideos.clear();
        updateQueueDisplay();
        mainTabs.getTabAt(2).select();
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

        estimateExecutor.execute(() -> {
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

    private void processNextQueuedVideo() {
        if (processing) {
            return;
        }
        VideoJob job = videoQueue.poll();
        if (job == null) {
            updateQueueDisplay();
            tvStatus.setText("Queue is empty");
            return;
        }

        processing = true;
        activeJob = job;
        AtomicBoolean cancellation = new AtomicBoolean(false);
        activeCancellation = cancellation;
        btnUpscale.setEnabled(false);
        btnCancel.setEnabled(true);
        btnCancelPreview.setEnabled(true);
        progressBar.setProgress(0);
        progressBar.setVisibility(View.VISIBLE);
        previewProgress.setProgress(0);
        previewProgress.setVisibility(View.VISIBLE);
        tvPreviewStatus.setText(job.name + ": waiting for the first enhanced frame");
        ivPreview.setImageDrawable(null);
        if (previewBitmap != null) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
        tvStatus.setText("Preparing " + job.name);
        updateQueueDisplay();
        mainTabs.getTabAt(3).select();

        processingExecutor.execute(() -> {
            String result;
            Uri outputUri = null;
            try {
                outputUri = VideoUpscaleProcessor.upscaleVideo(
                        this,
                        job.uri,
                        job.outputLongEdge,
                        job.useAiModel,
                        cancellation,
                        (percent, status, latestFrame) -> runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) {
                                if (latestFrame != null && !latestFrame.isRecycled()) {
                                    latestFrame.recycle();
                                }
                                return;
                            }
                            progressBar.setProgress(percent);
                            previewProgress.setProgress(percent);
                            tvStatus.setText(job.name + ": " + status);
                            tvPreviewStatus.setText(job.name + ": " + status);
                            if (latestFrame != null) {
                                Bitmap previousPreview = previewBitmap;
                                previewBitmap = latestFrame;
                                ivPreview.setImageBitmap(latestFrame);
                                if (previousPreview != null && previousPreview != latestFrame
                                        && !previousPreview.isRecycled()) {
                                    previousPreview.recycle();
                                }
                            }
                        })
                );
                if (cancellation.get()) {
                    throw new CancellationException("Video enhancement canceled.");
                }

                Uri galleryUri = copyVideoToPublicGallery(outputUri, cancellation);
                AppLogger.log("Saved final " + job.qualityName + " video to gallery: " + galleryUri);
                result = "Done: " + job.name;
            } catch (Throwable t) {
                AppLogger.error("Video queue item failed: " + job.name, t);
                if (cancellation.get() && outputUri != null && outputUri.getPath() != null) {
                    File canceledOutput = new File(outputUri.getPath());
                    if (canceledOutput.exists() && !canceledOutput.delete()) {
                        AppLogger.log("Could not remove canceled video output: "
                                + canceledOutput.getAbsolutePath());
                    }
                }
                result = cancellation.get()
                        ? "Canceled: " + job.name + " (temporary output removed)"
                        : "Error processing " + job.name + ": " + t.getMessage();
            }

            String finalResult = result;
            runOnUiThread(() -> {
                progressBar.setVisibility(View.GONE);
                previewProgress.setVisibility(View.GONE);
                btnCancel.setEnabled(false);
                btnCancelPreview.setEnabled(false);
                tvStatus.setText(finalResult);
                tvPreviewStatus.setText(finalResult);
                processing = false;
                activeJob = null;
                activeCancellation = null;
                updateQueueDisplay();
                if (!videoQueue.isEmpty()) {
                    processNextQueuedVideo();
                }
            });
        });
    }

    private void cancelActiveVideo() {
        if (activeCancellation != null && activeCancellation.compareAndSet(false, true)) {
            btnCancel.setEnabled(false);
            btnCancelPreview.setEnabled(false);
            tvStatus.setText("Canceling " + (activeJob != null ? activeJob.name : "video")
                    + " after the current frame...");
            tvPreviewStatus.setText("Canceling after the current frame...");
        }
    }

    private void updateQueueDisplay() {
        StringBuilder text = new StringBuilder();
        if (activeJob != null) {
            text.append("▶  ").append(activeJob.name).append(" — processing\n\n");
        }
        int index = 1;
        for (VideoJob job : videoQueue) {
            text.append(index++).append(".  ").append(job.name).append('\n');
        }
        tvQueue.setText(text.length() == 0 ? getString(R.string.queue_empty) : text.toString().trim());
        btnUpscale.setEnabled(!processing && !videoQueue.isEmpty());
    }

    private void cleanupAbortedOutputs() {
        File parent = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (parent == null) {
            AppLogger.log("Could not inspect incomplete video outputs: movies directory unavailable.");
        } else {
            File outputDirectory = new File(parent, "AIVideoUpscaler");
            File[] partialFiles = outputDirectory.listFiles((dir, name) -> name.endsWith(".part.mp4"));
            if (partialFiles != null) {
                for (File partialFile : partialFiles) {
                    if (!partialFile.delete()) {
                        AppLogger.log("Could not remove incomplete video output: "
                                + partialFile.getAbsolutePath());
                    } else {
                        AppLogger.log("Removed incomplete video output: " + partialFile.getAbsolutePath());
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String selection = MediaStore.Video.Media.IS_PENDING + "=? AND "
                    + MediaStore.Video.Media.RELATIVE_PATH + "=?";
            try (Cursor cursor = getContentResolver().query(collection,
                    new String[]{MediaStore.Video.Media._ID}, selection,
                    new String[]{"1", Environment.DIRECTORY_MOVIES + "/AIVideoUpscaler/"}, null)) {
                if (cursor != null) {
                    int idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                    while (cursor.moveToNext()) {
                        Uri pendingUri = Uri.withAppendedPath(
                                collection, Long.toString(cursor.getLong(idColumn)));
                        if (getContentResolver().delete(pendingUri, null, null) == 0) {
                            AppLogger.log("Could not remove incomplete gallery video: " + pendingUri);
                        } else {
                            AppLogger.log("Removed incomplete gallery video: " + pendingUri);
                        }
                    }
                }
            } catch (Exception e) {
                AppLogger.error("Could not clean incomplete gallery videos", e);
            }
        }
    }

    private Uri copyVideoToPublicGallery(Uri sourceFileUri, AtomicBoolean cancellation) throws Exception {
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
            values.put(MediaStore.Video.Media.IS_PENDING, 1);

            Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            Uri galleryUri = getContentResolver().insert(collection, values);
            if (galleryUri != null) {
                try {
                    try (FileInputStream fis = new FileInputStream(sourceFile);
                         OutputStream os = getContentResolver().openOutputStream(galleryUri)) {
                        if (os == null) {
                            throw new IllegalStateException("Could not open gallery output stream.");
                        }
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = fis.read(buffer)) != -1) {
                            if (cancellation.get()) {
                                throw new CancellationException("Video enhancement canceled.");
                            }
                            os.write(buffer, 0, read);
                        }
                    }
                    if (cancellation.get()) {
                        throw new CancellationException("Video enhancement canceled.");
                    }
                    ContentValues published = new ContentValues();
                    published.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(galleryUri, published, null, null);
                } catch (Exception e) {
                    getContentResolver().delete(galleryUri, null, null);
                    throw e;
                }
                return galleryUri;
            }
        }
        return sourceFileUri;
    }

    @Override
    protected void onDestroy() {
        if (activeCancellation != null) {
            activeCancellation.set(true);
        }
        if (previewBitmap != null && !previewBitmap.isRecycled()) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
        super.onDestroy();
        estimateExecutor.shutdownNow();
        processingExecutor.shutdownNow();
    }

    private static class VideoJob {
        final Uri uri;
        final String name;
        final int outputLongEdge;
        final String qualityName;
        final boolean useAiModel;

        VideoJob(Uri uri, String name, int outputLongEdge, String qualityName, boolean useAiModel) {
            this.uri = uri;
            this.name = name;
            this.outputLongEdge = outputLongEdge;
            this.qualityName = qualityName;
            this.useAiModel = useAiModel;
        }

        private static class VideoSelection {
            final Uri uri;
            final String name;

            VideoSelection(Uri uri, String name) {
                this.uri = uri;
                this.name = name;
            }
        }
    }
}