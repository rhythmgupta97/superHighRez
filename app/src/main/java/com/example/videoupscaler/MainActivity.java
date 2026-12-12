package com.example.videoupscaler;

import android.Manifest;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private Button btnSelectVideo;
    private Button btnUpscale;
    private Button btnHelpLogs;
    private TextView tvSelectedVideo;
    private TextView tvStatus;
    private Spinner spinnerMode;
    private ProgressBar progressBar;
    private ImageView ivPreview;

    private Uri selectedVideoUri;
    private Object srEngine;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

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
                        tvSelectedVideo.setText("Selected: " + uri.getLastPathSegment());
                    }
                    if (tvStatus != null) {
                        tvStatus.setText("Ready to upscale");
                    }
                    if (btnUpscale != null) {
                        btnUpscale.setEnabled(true);
                    }
                    AppLogger.log("Selected video URI: " + uri);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        AppLogger.log("MainActivity onCreate initialized.");

        // Automatically bind existing views from activity_main.xml without relying on exact ID names
        View rootView = findViewById(android.R.id.content);
        List<Button> buttons = new ArrayList<>();
        List<TextView> textViews = new ArrayList<>();
        List<Spinner> spinners = new ArrayList<>();
        List<ProgressBar> progressBars = new ArrayList<>();
        List<ImageView> imageViews = new ArrayList<>();

        collectViews(rootView, buttons, textViews, spinners, progressBars, imageViews);

        if (buttons.size() >= 1) btnSelectVideo = buttons.get(0);
        if (buttons.size() >= 2) btnUpscale = buttons.get(1);
        if (!spinners.isEmpty()) spinnerMode = spinners.get(0);
        if (!progressBars.isEmpty()) progressBar = progressBars.get(0);
        if (!imageViews.isEmpty()) ivPreview = imageViews.get(0);

        for (TextView tv : textViews) {
            if (tv instanceof Button) continue;
            String txt = tv.getText() != null ? tv.getText().toString() : "";
            if (txt.contains("Selected:") || txt.contains("No video")) {
                tvSelectedVideo = tv;
            } else if (txt.contains("Ready") || txt.contains("Status")) {
                tvStatus = tv;
            }
        }
        if (tvSelectedVideo == null && textViews.size() >= 3) {
            tvSelectedVideo = textViews.get(2);
        }
        if (tvStatus == null && !textViews.isEmpty()) {
            tvStatus = textViews.get(textViews.size() - 1);
        }

        // Programmatically add the "HELP / DOWNLOAD DEBUG LOGS" button so no XML edit is required
        btnHelpLogs = new Button(this);
        btnHelpLogs.setText("HELP / DOWNLOAD DEBUG LOGS");
        btnHelpLogs.setOnClickListener(v -> exportDebugLogs());

        if (btnUpscale != null && btnUpscale.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) btnUpscale.getParent();
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            params.topMargin = 24;
            parent.addView(btnHelpLogs, params);
        }

        if (spinnerMode != null) {
            String[] modes = new String[]{
                    "4K AI Super-Resolution (Real-ESRGAN x4)",
                    "4K Fast Enhance"
            };
            ArrayAdapter<String> adapter = new ArrayAdapter<>(
                    this, android.R.layout.simple_spinner_dropdown_item, modes);
            spinnerMode.setAdapter(adapter);
        }

        if (btnUpscale != null) {
            btnUpscale.setEnabled(false);
            btnUpscale.setOnClickListener(v -> startUpscaling());
        }

        if (btnSelectVideo != null) {
            btnSelectVideo.setOnClickListener(v -> checkPermissionAndPickVideo());
        }
    }

    private void collectViews(View view, List<Button> buttons, List<TextView> textViews,
                              List<Spinner> spinners, List<ProgressBar> progressBars,
                              List<ImageView> imageViews) {
        if (view instanceof Button) {
            buttons.add((Button) view);
        } else if (view instanceof TextView) {
            textViews.add((TextView) view);
        } else if (view instanceof Spinner) {
            spinners.add((Spinner) view);
        } else if (view instanceof ProgressBar) {
            progressBars.add((ProgressBar) view);
        } else if (view instanceof ImageView) {
            imageViews.add((ImageView) view);
        }

        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectViews(group.getChildAt(i), buttons, textViews, spinners, progressBars, imageViews);
            }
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
        if (progressBar != null) {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setProgress(0);
        }

        boolean useAiModel = (spinnerMode == null) || (spinnerMode.getSelectedItemPosition() == 0);

        executor.execute(() -> {
            try {
                Uri outputUri = VideoUpscaleProcessor.upscaleVideo(
                        this,
                        selectedVideoUri,
                        srEngine,
                        4,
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
                AppLogger.log("Saved final 4K video to gallery: " + galleryUri);

                runOnUiThread(() -> {
                    if (progressBar != null) progressBar.setProgress(100);
                    if (tvStatus != null) tvStatus.setText("Done! Saved to Movies/AIVideoUpscaler");
                    if (btnSelectVideo != null) btnSelectVideo.setEnabled(true);
                    if (btnUpscale != null) btnUpscale.setEnabled(true);
                    Toast.makeText(this, "4K Upscaling Complete!", Toast.LENGTH_LONG).show();
                });

            } catch (Throwable t) {
                AppLogger.error("UI caught upscaling failure", t);
                runOnUiThread(() -> {
                    if (tvStatus != null) {
                        tvStatus.setText("Error: " + t.getClass().getSimpleName() + " - " + t.getMessage());
                    }
                    if (btnSelectVideo != null) btnSelectVideo.setEnabled(true);
                    if (btnUpscale != null) btnUpscale.setEnabled(true);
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