package com.maylo.telefonumubul;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.IOException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class MainActivity extends AppCompatActivity {

    private EditText etCode, etName;
    private Button btnPair;
    private ProgressBar progressBar;
    private TextView tvStatus;
    private SharedPreferences prefs;
    private OkHttpClient httpClient = new OkHttpClient();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences("tb_prefs", Context.MODE_PRIVATE);

        etCode = findViewById(R.id.etCode);
        etName = findViewById(R.id.etName);
        btnPair = findViewById(R.id.btnPair);
        progressBar = findViewById(R.id.progressBar);
        tvStatus = findViewById(R.id.tvStatus);

        String savedCode = prefs.getString("device_code", "");
        String savedName = prefs.getString("device_name", "Benim Telefonum");
        etCode.setText(savedCode);
        etName.setText(savedName);

        if (!savedCode.isEmpty()) {
            tvStatus.setText("Eşleşmiş Cihaz: " + savedCode);
            tvStatus.setTextColor(0xFF34D399);
        }

        // Notification permission for Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        btnPair.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pairDevice();
            }
        });
    }

    private void pairDevice() {
        final String code = etCode.getText().toString().trim().toUpperCase();
        final String name = etName.getText().toString().trim();

        if (code.isEmpty()) {
            Toast.makeText(this, "Lütfen cihaz kodunu girin (Örn: TB-A458)", Toast.LENGTH_SHORT).show();
            return;
        }

        progressBar.setVisibility(View.VISIBLE);
        btnPair.setEnabled(false);

        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful()) {
                progressBar.setVisibility(View.GONE);
                btnPair.setEnabled(true);
                Toast.makeText(MainActivity.this, "FCM Token alınamadı: " + task.getException().getMessage(), Toast.LENGTH_LONG).show();
                return;
            }

            String token = task.getResult();
            sendPairRequest(code, name, token);
        });
    }

    private void sendPairRequest(String code, String name, String fcmToken) {
        try {
            JSONObject json = new JSONObject();
            json.put("code", code);
            json.put("device_name", name.isEmpty() ? "Telefonum" : name);
            json.put("fcm_token", fcmToken);

            RequestBody body = RequestBody.create(
                    json.toString(),
                    MediaType.parse("application/json; charset=utf-8")
            );

            Request request = new Request.Builder()
                    .url("https://telefonumubul.maylo.tech/api/pair")
                    .post(body)
                    .build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    runOnUiThread(() -> {
                        progressBar.setVisibility(View.GONE);
                        btnPair.setEnabled(true);
                        Toast.makeText(MainActivity.this, "Sunucuya bağlanılamadı!", Toast.LENGTH_SHORT).show();
                    });
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    runOnUiThread(() -> {
                        progressBar.setVisibility(View.GONE);
                        btnPair.setEnabled(true);
                        if (response.isSuccessful()) {
                            prefs.edit().putString("device_code", code).putString("device_name", name).apply();
                            tvStatus.setText("Başarıyla Eşleşti: " + code);
                            tvStatus.setTextColor(0xFF34D399);
                            Toast.makeText(MainActivity.this, "Cihaz Başarıyla Eşleştirildi! 🎉", Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(MainActivity.this, "Eşleştirme hatası: " + response.code(), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            });
        } catch (Exception e) {
            progressBar.setVisibility(View.GONE);
            btnPair.setEnabled(true);
        }
    }
}
