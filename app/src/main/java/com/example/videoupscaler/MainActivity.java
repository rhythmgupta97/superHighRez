package com.example.videoupscaler;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private Button btnSelectVideo;
    private Button btnUpscale;
    private TextView tvSelectedFile;
    private TextView tvStatus;
    private ProgressBar progressBar;
    private ImageView ivPreview;
    private Spinner spinnerMode;

    private Uri selectedVideoUri;
    private SuperResolutionEngine srEngine;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final ActivityResultLauncher<String[]> pickVideoLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    selectedVideoUri = uri;
                    tvSelectedFile.setText("Selected: " + uri.getLastPathSegment());
                    btnUpscale.setEnabled(true);
                    tvStatus.setText("Ready to upscale");
                }
            });

    private final ActivityResultLauncher<String> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), isGranted -> {
                if (isGranted) {
                    openVideoPicker();
                } else {
                    Toast.makeText(this, "Storage permission is required to select videos", Toast.LENGTH_SHORT).show();
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        btnSelectVideo = findViewById(R.id.btnSelectVideo);
        btnUpscale = findViewById(R.id.btnUpscale);
        tvSelectedFile = findViewById(R.id.tvSelectedFile);
        tvStatus = findViewById(R.id.tvStatus);
        progressBar = findViewById(R.id.progressBar);
        ivPreview = findViewById(R.id.ivPreview);
        spinnerMode = findViewById(R.id.spinnerMode);

        srEngine = new SuperResolutionEngine(this);

        String[] modes = new String[]{
                "2x AI Super-Resolution (Auto Fallback to Detail Sharpen)",
                "2x Fast Detail Enhancement (Bicubic + Unsharp Mask)"
        };
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modes);
        spinnerMode.setAdapter(adapter);

        if (srEngine.isUsingNeuralModel()) {
            tvStatus.setText("TFLite AI Model Loaded");
        } else {
            tvStatus.setText("Built-in Detail Enhancer Ready (Add esrgan.tflite for AI mode)");
        }

        btnSelectVideo.setOnClickListener(v -> checkPermissionAndPick());
        btnUpscale.setOnClickListener(v -> startUpscaling());
    }

    private void checkPermissionAndPick() {
        String permission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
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

    private void startUpscaling() {
        if (selectedVideoUri == null) return;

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
                        2,
                        useAiModel,
                        (percent, status, latestFrame) -> runOnUiThread(() -> {
                            progressBar.setProgress(percent);
                            tvStatus.setText(status);
                            if (latestFrame != null) {
                                ivPreview.setImageBitmap(latestFrame);
                            }
                        })
                );

                runOnUiThread(() -> {
                    progressBar.setProgress(100);
                    tvStatus.setText("Done! Saved to Movies/AIVideoUpscaler");
                    btnSelectVideo.setEnabled(true);
                    btnUpscale.setEnabled(true);
                    Toast.makeText(this, "Video saved: " + outputUri, Toast.LENGTH_LONG).show();
                });

            } catch (Exception e) {
                runOnUiThread(() -> {
                    tvStatus.setText("Error: " + e.getMessage());
                    btnSelectVideo.setEnabled(true);
                    btnUpscale.setEnabled(true);
                });
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdown();
        srEngine.close();
    }
}
