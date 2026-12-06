package com.maylo.telefonumubul;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.google.firebase.messaging.FirebaseMessaging;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIFICATIONS = 101;

    /** Alarmın her durumda çalabilmesi için gereken izinler, sorulma sırasıyla. */
    private enum Perm {
        NOTIFICATIONS("Bildirim izni",
                "Alarm bildirimi gösterilemezse telefon çalmaz."),
        BATTERY("Pil optimizasyonundan muaf tut",
                "Yoksa sistem uygulamayı uyutur ve buton sinyali geç gelir ya da hiç gelmez."),
        FULL_SCREEN("Tam ekran bildirim",
                "Ekran kilitliyken alarm ekranının açılabilmesi için gerekir."),
        OVERLAY("Diğer uygulamaların üzerinde göster",
                "Telefon kullanılırken de alarm ekranının öne gelmesini sağlar.");

        final String title;
        final String why;

        Perm(String title, String why) {
            this.title = title;
            this.why = why;
        }
    }

    private EditText etCode, etName;
    private Button btnPair, btnTestLocal, btnTestRemote, btnAutoSetup;
    private TextView tvSetup;
    private ButtonSetup buttonSetup;
    private ProgressBar progressBar;
    private TextView tvStatus, tvPermSummary;
    private LinearLayout permContainer;
    private SharedPreferences prefs;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Perm> askedThisSession = new HashSet<>();
    private boolean wizardActive = false;
    private boolean waitingForSettings = false;
    private boolean notificationRequestFromButton = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences("tb_prefs", Context.MODE_PRIVATE);

        etCode = findViewById(R.id.etCode);
        etName = findViewById(R.id.etName);
        btnPair = findViewById(R.id.btnPair);
        btnTestLocal = findViewById(R.id.btnTestLocal);
        btnTestRemote = findViewById(R.id.btnTestRemote);
        progressBar = findViewById(R.id.progressBar);
        tvStatus = findViewById(R.id.tvStatus);
        tvPermSummary = findViewById(R.id.tvPermSummary);
        permContainer = findViewById(R.id.permContainer);

        String savedCode = prefs.getString("device_code", "");
        etCode.setText(savedCode);
        etName.setText(prefs.getString("device_name", "Benim Telefonum"));
        if (!savedCode.isEmpty()) {
            tvStatus.setText("Eşleşmiş Cihaz: " + savedCode);
            tvStatus.setTextColor(0xFF34D399);
        }

        AlarmService.ensureChannel(this);

        btnAutoSetup = findViewById(R.id.btnAutoSetup);
        tvSetup = findViewById(R.id.tvSetup);
        btnAutoSetup.setOnClickListener(v -> startAutoSetup());

        btnPair.setOnClickListener(v -> pairDevice());
        btnTestLocal.setOnClickListener(v -> AlarmService.start(this));
        btnTestRemote.setOnClickListener(v -> testFromServer());

        // İlk açılışta eksik izinleri sırayla iste.
        if (savedInstanceState == null) {
            wizardActive = true;
            askNextPermission();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionRows();
        if (waitingForSettings) {
            waitingForSettings = false;
            if (wizardActive) askNextPermission();
        }
    }

    // ---------------------------------------------------------------- izinler

    private boolean isGranted(Perm p) {
        switch (p) {
            case NOTIFICATIONS:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    return false;
                }
                return NotificationManagerCompat.from(this).areNotificationsEnabled();
            case BATTERY:
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                return pm.isIgnoringBatteryOptimizations(getPackageName());
            case FULL_SCREEN:
                if (Build.VERSION.SDK_INT < 34) return true;
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                return nm.canUseFullScreenIntent();
            case OVERLAY:
                return Settings.canDrawOverlays(this);
            default:
                return true;
        }
    }

    private void request(Perm p, boolean fromButton) {
        Uri pkg = Uri.parse("package:" + getPackageName());
        switch (p) {
            case NOTIFICATIONS:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    notificationRequestFromButton = fromButton;
                    ActivityCompat.requestPermissions(this,
                            new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
                } else {
                    openNotificationSettings();
                }
                break;
            case BATTERY:
                openSettings(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
                        new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                break;
            case FULL_SCREEN:
                if (Build.VERSION.SDK_INT >= 34) {
                    openSettings(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg),
                            appDetailsIntent());
                }
                break;
            case OVERLAY:
                openSettings(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg), appDetailsIntent());
                break;
        }
    }

    private Intent appDetailsIntent() {
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
    }

    private void openNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        openSettings(i, appDetailsIntent());
    }

    private void openSettings(Intent primary, Intent fallback) {
        waitingForSettings = true;
        try {
            startActivity(primary);
        } catch (Exception e) {
            try {
                startActivity(fallback);
            } catch (Exception e2) {
                waitingForSettings = false;
                Toast.makeText(this, "Ayar ekranı açılamadı; izni Ayarlar > Uygulamalar'dan verin.",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Henüz sorulmamış ilk eksik izni açıklamasıyla birlikte ister. */
    private void askNextPermission() {
        for (Perm p : Perm.values()) {
            if (isGranted(p) || askedThisSession.contains(p)) continue;
            askedThisSession.add(p);

            if (p == Perm.NOTIFICATIONS) {
                request(p, false); // sistemin kendi izin penceresi yeterince açıklayıcı
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle(p.title)
                    .setMessage(p.why)
                    .setCancelable(false)
                    .setPositiveButton("İzin ver", (d, w) -> request(p, false))
                    .setNegativeButton("Sonra", (d, w) -> askNextPermission())
                    .show();
            return;
        }
        wizardActive = false;
        refreshPermissionRows();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIFICATIONS) return;

        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        // Kalıcı olarak reddedilmişse sistem penceresi çıkmaz; butondan gelindiyse ayarlara götür.
        if (!granted && notificationRequestFromButton
                && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings();
        }
        notificationRequestFromButton = false;
        refreshPermissionRows();
        if (wizardActive && !waitingForSettings) askNextPermission();
    }

    private void refreshPermissionRows() {
        permContainer.removeAllViews();
        int missing = 0;
        float dp = getResources().getDisplayMetrics().density;

        for (Perm p : Perm.values()) {
            boolean ok = isGranted(p);
            if (!ok) missing++;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, (int) (6 * dp), 0, (int) (6 * dp));

            TextView label = new TextView(this);
            label.setText((ok ? "✓  " : "✗  ") + p.title);
            label.setTextColor(ok ? 0xFF34D399 : 0xFFF87171);
            label.setTextSize(14);
            row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

            if (!ok) {
                Button b = new Button(this);
                b.setText("İzin ver");
                b.setTextSize(12);
                b.setOnClickListener(v -> request(p, true));
                row.addView(b, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, (int) (44 * dp)));
            }
            permContainer.addView(row);
        }

        if (missing == 0) {
            tvPermSummary.setText("Tüm izinler tamam.");
            tvPermSummary.setTextColor(0xFF34D399);
        } else {
            tvPermSummary.setText(missing + " izin eksik — alarm her durumda çalmayabilir.");
            tvPermSummary.setTextColor(0xFFF87171);
        }
        btnTestRemote.setEnabled(!prefs.getString("device_code", "").isEmpty());
    }

    // ------------------------------------------------------------- eşleştirme

    // -------------------------------------------------------- otomatik kurulum

    private void startAutoSetup() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, "Otomatik kurulum Android 10 ve üstünde çalışır. Kodu elle girin.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (buttonSetup != null) buttonSetup.cancel();
        btnAutoSetup.setEnabled(false);
        tvSetup.setTextColor(0xFF94A3B8);

        buttonSetup = new ButtonSetup(this, new ButtonSetup.Listener() {
            @Override
            public void onStatus(String message) {
                tvSetup.setText(message);
            }

            @Override
            public void onButtonFound(String code, List<String> networks) {
                tvSetup.setText("Buton bulundu: " + code);
                etCode.setText(code);
                askHomeWifi(networks);
            }

            @Override
            public void onButtonOnline(String code) {
                tvSetup.setText("Buton internete bağlandı, eşleştiriliyor…");
                btnAutoSetup.setEnabled(true);
                etCode.setText(code);
                pairDevice();
            }

            @Override
            public void onError(String message) {
                tvSetup.setText(message);
                tvSetup.setTextColor(0xFFF87171);
                btnAutoSetup.setEnabled(true);
            }
        });
        buttonSetup.start();
    }

    /** Butonun gördüğü ağlardan birini ve şifresini sorar. */
    private void askHomeWifi(List<String> networks) {
        final String manual = "Listede yok (elle yaz)";
        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * dp);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        List<String> items = new ArrayList<>(networks);
        items.add(manual);
        final Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        box.addView(spinner);

        final EditText etSsid = new EditText(this);
        etSsid.setHint("Wi-Fi adı");
        etSsid.setSingleLine(true);
        etSsid.setVisibility(networks.isEmpty() ? View.VISIBLE : View.GONE);
        box.addView(etSsid);

        final EditText etPass = new EditText(this);
        etPass.setHint("Wi-Fi şifresi");
        etPass.setSingleLine(true);
        etPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        box.addView(etPass);

        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                etSsid.setVisibility(manual.equals(items.get(position)) ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });

        new AlertDialog.Builder(this)
                .setTitle("Buton hangi Wi-Fi'ye bağlansın?")
                .setMessage("Liste, butonun gördüğü ağlardır.")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("Bağla", (d, w) -> {
                    String selected = (String) spinner.getSelectedItem();
                    String ssid = manual.equals(selected) ? etSsid.getText().toString().trim() : selected;
                    if (ssid.isEmpty()) {
                        buttonSetup.cancel();
                        tvSetup.setText("Wi-Fi adı boş bırakıldı. Tekrar deneyin.");
                        tvSetup.setTextColor(0xFFF87171);
                        btnAutoSetup.setEnabled(true);
                        return;
                    }
                    buttonSetup.sendWifi(ssid, etPass.getText().toString());
                })
                .setNegativeButton("Vazgeç", (d, w) -> {
                    buttonSetup.cancel();
                    tvSetup.setText("Kurulum iptal edildi.");
                    btnAutoSetup.setEnabled(true);
                })
                .show();
    }

    @Override
    protected void onDestroy() {
        if (buttonSetup != null) buttonSetup.cancel();
        super.onDestroy();
    }

    private void pairDevice() {
        final String code = etCode.getText().toString().trim().toUpperCase();
        final String name = etName.getText().toString().trim();

        if (code.isEmpty()) {
            Toast.makeText(this, "Lütfen cihaz kodunu girin (Örn: TB-A458)", Toast.LENGTH_SHORT).show();
            return;
        }

        setBusy(true);
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful()) {
                setBusy(false);
                String msg = task.getException() != null ? task.getException().getMessage() : "bilinmeyen hata";
                Toast.makeText(this, "FCM Token alınamadı: " + msg, Toast.LENGTH_LONG).show();
                return;
            }
            final String token = task.getResult();
            new Thread(() -> {
                String error = null;
                try {
                    int status = Api.pair(code, name, token);
                    if (status == 409) error = "Bu kodla internete bağlanmış bir buton yok. Kodu kontrol edin ya da \"Buton ekle\" ile kurun.";
                    else if (status != 200) error = "Eşleştirme hatası: " + status;
                } catch (Exception e) {
                    error = "Sunucuya bağlanılamadı!";
                }
                final String err = error;
                runOnUiThread(() -> {
                    setBusy(false);
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                        tvStatus.setText(err);
                        tvStatus.setTextColor(0xFFF87171);
                        return;
                    }
                    tvSetup.setText("Kurulum tamam. Butona basarak deneyin.");
                    tvSetup.setTextColor(0xFF34D399);
                    prefs.edit().putString("device_code", code).putString("device_name", name).apply();
                    tvStatus.setText("Başarıyla Eşleşti: " + code);
                    tvStatus.setTextColor(0xFF34D399);
                    btnTestRemote.setEnabled(true);
                    Toast.makeText(this, "Cihaz Başarıyla Eşleştirildi! 🎉", Toast.LENGTH_LONG).show();
                });
            }).start();
        });
    }

    /** Gerçek buton basışını taklit eder: 10 sn sonra sunucudan çağrı tetikler. */
    private void testFromServer() {
        final String code = prefs.getString("device_code", "");
        if (code.isEmpty()) return;
        Toast.makeText(this, "10 saniye sonra çalacak. Şimdi ekranı kilitleyin ya da uygulamadan çıkın.",
                Toast.LENGTH_LONG).show();
        handler.postDelayed(() -> new Thread(() -> {
            String result;
            try {
                result = Api.trigger(code);
            } catch (Exception e) {
                result = "Sunucuya bağlanılamadı";
            }
            if (!"sent".equals(result)) {
                final String msg = "Sunucu testi başarısız: " + result;
                runOnUiThread(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
            }
        }).start(), 10000);
    }

    private void setBusy(boolean busy) {
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        btnPair.setEnabled(!busy);
    }
}
