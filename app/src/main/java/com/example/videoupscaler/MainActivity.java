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
                    tvSelectedVideo.setText("Selected: " + uri.getLastPathSegment());
                    tvStatus.setText("Ready to upscale");
                    btnUpscale.setEnabled(true);
                    AppLogger.log("Selected video URI: " + uri);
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
        tvSelectedVideo = findViewById(R.id.tvSelectedVideo);
        tvStatus = findViewById(R.id.tvStatus);
        spinnerMode = findViewById(R.id.spinnerMode);
        progressBar = findViewById(R.id.progressBar);
        ivPreview = findViewById(R.id.ivPreview);

        String[] modes = new String[]{
                "4K AI Super-Resolution (Real-ESRGAN x4)",
                "4K Fast Enhance"
        };
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, modes);
        spinnerMode.setAdapter(adapter);

        btnUpscale.setEnabled(false);

        btnSelectVideo.setOnClickListener(v -> checkPermissionAndPickVideo());
        btnUpscale.setOnClickListener(v -> startUpscaling());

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

    private void exportDebugLogs() {
        try {
            String savedPath = AppLogger.saveLogsToDownloads(this);
            tvStatus.setText("Logs saved to: " + savedPath);
            Toast.makeText(this, "Saved to " + savedPath, Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            AppLogger.error("Failed to export debug logs", t);
            tvStatus.setText("Log export failed: " + t.getMessage());
        }
    }

    private void startUpscaling() {
        if (selectedVideoUri == null) {
            return;
        }

        btnSelectVideo.setEnabled(false);
        btnUpscale.setEnabled(false);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);

        boolean useAiModel = spinnerMode.getSelectedItemPosition() == 0;

        executor.execute(() -> {
            try {
                Uri outputUri = VideoUpscaleProcessor.upscaleVideo(
                        this,
                        selectedVideoUri,
                        srEngine,
                        4,
                        useAiModel,
                        (percent, status, latestFrame) -> runOnUiThread(() -> {
                            progressBar.setProgress(percent);
                            tvStatus.setText(status);
                            if (latestFrame != null) {
                                ivPreview.setImageBitmap(latestFrame);
                            }
                        })
                );

                Uri galleryUri = copyVideoToPublicGallery(outputUri);
                AppLogger.log("Saved final 4K video to gallery: " + galleryUri);

                runOnUiThread(() -> {
                    progressBar.setProgress(100);
                    tvStatus.setText("Done! Saved to Movies/AIVideoUpscaler");
                    btnSelectVideo.setEnabled(true);
                    btnUpscale.setEnabled(true);
                    Toast.makeText(this, "4K Upscaling Complete!", Toast.LENGTH_LONG).show();
                });

            } catch (Throwable t) {
                AppLogger.error("UI caught upscaling failure", t);
                runOnUiThread(() -> {
                    tvStatus.setText("Error: " + t.getClass().getSimpleName() + " - " + t.getMessage());
                    btnSelectVideo.setEnabled(true);
                    btnUpscale.setEnabled(true);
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