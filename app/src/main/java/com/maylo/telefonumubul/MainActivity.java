package com.maylo.telefonumubul;

import android.Manifest;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.location.LocationManager;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.AppCompatButton;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.firebase.messaging.FirebaseMessaging;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIFICATIONS = 101;
    private static final int REQ_LOCATION = 102;

    private static final int COLOR_TEXT = 0xFFF8FAFC;
    private static final int COLOR_SECONDARY = 0xFFA3AEC2;
    private static final int COLOR_OK = 0xFF34D399;
    private static final int COLOR_BAD = 0xFFFB7185;
    private static final int COLOR_IDLE = 0xFF6B7890;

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
    private Button btnPair, btnTestLocal, btnTestRemote, btnScan, btnManual, btnUnpair, btnWifi;
    private ProgressBar progressBar;
    private TextView tvStatus, tvPermSummary, tvSetup;
    private View statusDot, manualBox;
    private LinearLayout permContainer, nearbyContainer;
    private SharedPreferences prefs;
    private ButtonSetup buttonSetup;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Perm> askedThisSession = new HashSet<>();
    private boolean wizardActive = false;
    private boolean waitingForSettings = false;
    private boolean notificationRequestFromButton = false;
    /** Yedek kurulum: kullanıcı Wi-Fi ayarlarına gönderildi, dönünce butona bağlanılacak. */
    private boolean waitingForManualWifi = false;

    /** Aramada bulunanlar: Wi-Fi'ye bağlı ama eşleşmemiş butonlar (sunucudan) ve kurulum bekleyenler (Wi-Fi taramasından). */
    private List<String> onlineCodes = new ArrayList<>();
    private final Map<String, Integer> setupModeFound = new LinkedHashMap<>();

    private boolean scanReceiverRegistered = false;
    private final Runnable scanTimeout = this::showScanResults;
    private final BroadcastReceiver scanReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            showScanResults();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences("tb_prefs", Context.MODE_PRIVATE);

        etCode = findViewById(R.id.etCode);
        etName = findViewById(R.id.etName);
        btnPair = findViewById(R.id.btnPair);
        btnScan = findViewById(R.id.btnScan);
        btnManual = findViewById(R.id.btnManual);
        btnUnpair = findViewById(R.id.btnUnpair);
        btnUnpair.setOnClickListener(v -> confirmUnpair());
        btnWifi = findViewById(R.id.btnWifi);
        btnWifi.setOnClickListener(v -> changeButtonWifi());
        btnTestLocal = findViewById(R.id.btnTestLocal);
        btnTestRemote = findViewById(R.id.btnTestRemote);
        progressBar = findViewById(R.id.progressBar);
        tvStatus = findViewById(R.id.tvStatus);
        tvSetup = findViewById(R.id.tvSetup);
        tvPermSummary = findViewById(R.id.tvPermSummary);
        statusDot = findViewById(R.id.statusDot);
        manualBox = findViewById(R.id.manualBox);
        permContainer = findViewById(R.id.permContainer);
        nearbyContainer = findViewById(R.id.nearbyContainer);

        String savedCode = prefs.getString("device_code", "");
        etCode.setText(savedCode);
        etName.setText(prefs.getString("device_name", "Benim Telefonum"));
        showPairedStatus(savedCode);

        AlarmService.ensureChannel(this);

        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            ((TextView) findViewById(R.id.tvVersion)).setText("Sürüm " + version);
        } catch (Exception ignored) {}

        btnScan.setOnClickListener(v -> startNearbyScan());
        btnManual.setOnClickListener(v -> {
            boolean show = manualBox.getVisibility() != View.VISIBLE;
            manualBox.setVisibility(show ? View.VISIBLE : View.GONE);
            btnManual.setText(show ? "Elle girişi gizle" : "Kodu elle gir");
        });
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
        if (waitingForManualWifi) {
            waitingForManualWifi = false;
            if (buttonSetup != null) buttonSetup.cancel();
            setBusy(true);
            buttonSetup = new ButtonSetup(this, setupListener());
            buttonSetup.startManual();
        }
    }

    /** Yedek kurulum: kullanıcıyı butonun ağına Wi-Fi ayarlarından bağlanmaya yönlendirir. */
    private void offerManualWifi(String intro) {
        setBusy(false);
        new MaterialAlertDialogBuilder(this)
                .setTitle("Yedek yöntemle kur")
                .setMessage(intro + "\n\nWi-Fi ayarlarını açın, \"TelefonumuBul-…\" adlı ağa bağlanın "
                        + "(\"internet yok\" uyarısı çıkarsa bağlı kalmayı seçin) ve bu ekrana geri dönün. "
                        + "Gerisini uygulama yapar.")
                .setPositiveButton("Wi-Fi ayarlarını aç", (d, w) -> {
                    waitingForManualWifi = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    } catch (Exception e) {
                        waitingForManualWifi = false;
                        setupMessage("Wi-Fi ayarları açılamadı.", COLOR_BAD);
                    }
                })
                .setNegativeButton("Vazgeç", (d, w) -> setupMessage("Kurulum iptal edildi.", COLOR_SECONDARY))
                .show();
    }

    @Override
    protected void onDestroy() {
        stopScanListening();
        if (buttonSetup != null) buttonSetup.cancel();
        super.onDestroy();
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private void showPairedStatus(String code) {
        boolean paired = !code.isEmpty();
        tvStatus.setText(paired ? "Eşleşmiş buton: " + code : "Henüz buton eşleştirilmedi");
        statusDot.setBackgroundTintList(ColorStateList.valueOf(paired ? COLOR_OK : COLOR_IDLE));
        btnTestRemote.setEnabled(paired);
        btnTestRemote.setAlpha(paired ? 1f : 0.45f);
        btnUnpair.setVisibility(paired ? View.VISIBLE : View.GONE);
        btnWifi.setVisibility(paired ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------- butonun Wi-Fi'sini değiştir

    /** Eşleşmiş buton ev ağındayken, aynı ağ üzerinden ona ulaşıp başka bir Wi-Fi'ye geçirir. */
    private void changeButtonWifi() {
        final String code = prefs.getString("device_code", "");
        if (code.isEmpty()) return;
        setWifiBusy(true);
        setupMessage("Buton ağda aranıyor…", COLOR_SECONDARY);
        new Thread(() -> {
            String host = null;
            try {
                host = Api.buttonLocalIp(code);
            } catch (Exception e) {
                wifiChangeDone("Sunucuya ulaşılamadı. İnternet bağlantınızı kontrol edip tekrar deneyin.", COLOR_BAD);
                return;
            }
            if (host == null) {
                wifiChangeDone("Butonun ağdaki adresi bilinmiyor. Butonu fişten çekip yeniden takın; "
                        + "sorun sürerse butonun yazılımı bu özelliği desteklemiyor olabilir.", COLOR_BAD);
                return;
            }
            final org.json.JSONObject info;
            try {
                info = ButtonLan.info(host, true);
                if (!code.equals(info.optString("code"))) throw new Exception("başka bir cihaz yanıt verdi");
            } catch (Exception e) {
                wifiChangeDone("Butona ulaşılamadı. Telefon, butonla aynı Wi-Fi ağına bağlı olmalı "
                        + "ve buton açık olmalı. Ayrıntı: " + e.getMessage(), COLOR_BAD);
                return;
            }
            final List<String> networks = new ArrayList<>();
            org.json.JSONArray arr = info.optJSONArray("networks");
            for (int i = 0; arr != null && i < arr.length(); i++) networks.add(arr.optString(i));
            final String current = info.optString("ssid", "");
            final String h = host;
            runOnUiThread(() -> {
                setupMessage("", COLOR_SECONDARY);
                askWifi(networks, "Buton hangi Wi-Fi'ye geçsin?",
                        (current.isEmpty() ? "" : "Şu an bağlı olduğu ağ: " + current + ". ")
                                + "Buton yeni ağa bağlanamazsa şimdiki ağında kalır.",
                        "Değiştir",
                        (ssid, pass) -> sendWifiChange(code, h, ssid, pass),
                        () -> wifiChangeDone("Wi-Fi değişikliği iptal edildi.", COLOR_SECONDARY));
            });
        }).start();
    }

    private void sendWifiChange(String code, String host, String ssid, String pass) {
        if (ssid.isEmpty()) {
            wifiChangeDone("Wi-Fi adı boş bırakıldı.", COLOR_BAD);
            return;
        }
        setupMessage("Buton " + ssid + " ağını deniyor…", COLOR_SECONDARY);
        new Thread(() -> {
            final long sentAt = System.currentTimeMillis();
            try {
                ButtonLan.save(host, ssid, pass);
            } catch (Exception e) {
                wifiChangeDone("İstek butona iletilemedi: " + e.getMessage(), COLOR_BAD);
                return;
            }
            long deadline = sentAt + 80000;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {}
                // Buton hâlâ bu ağdan yanıt veriyorsa sonucu kendisi söyler.
                try {
                    String change = ButtonLan.info(host, false).optString("change", "");
                    if ("ok".equals(change)) break;
                    if ("wrong_password".equals(change)) {
                        wifiChangeDone("Şifre yanlış. Buton eski ağında kaldı; şifreyi kontrol edip tekrar deneyin.", COLOR_BAD);
                        return;
                    }
                    if ("failed".equals(change)) {
                        wifiChangeDone(ssid + " ağına bağlanılamadı. Buton eski ağında kaldı.", COLOR_BAD);
                        return;
                    }
                } catch (Exception ignored) {}
                // Başka bir ağa geçtiyse artık buradan ulaşılamaz; kanıt, sunucuya yeniden bağlanmasıdır.
                try {
                    int secsAgo = Api.buttonSeenSecsAgo(code);
                    long elapsed = (System.currentTimeMillis() - sentAt) / 1000;
                    if (secsAgo >= 0 && secsAgo < elapsed - 2) break;
                } catch (Exception ignored) {}
                if (System.currentTimeMillis() + 3000 >= deadline) {
                    wifiChangeDone("Sonuç alınamadı. Butona basarak çalışıp çalışmadığını deneyin.", COLOR_BAD);
                    return;
                }
            }
            wifiChangeDone("Buton artık " + ssid + " ağına bağlı.", COLOR_OK);
        }).start();
    }

    private void wifiChangeDone(String message, int color) {
        runOnUiThread(() -> {
            setWifiBusy(false);
            setupMessage(message, color);
        });
    }

    private void setWifiBusy(boolean busy) {
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        btnWifi.setEnabled(!busy);
        btnWifi.setAlpha(busy ? 0.5f : 1f);
    }

    private interface WifiChoice {
        void chosen(String ssid, String password);
    }

    // ------------------------------------------------------ eşleşmeyi kaldır

    private void confirmUnpair() {
        final String code = prefs.getString("device_code", "");
        if (code.isEmpty()) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(code + " kaldırılsın mı?")
                .setMessage("Bu butona basıldığında telefon artık çalmaz. Butonun Wi-Fi ayarı silinmez; "
                        + "yakındaki butonları arayarak yeniden eşleştirebilirsiniz.")
                .setPositiveButton("Kaldır", (d, w) -> unpair(code))
                .setNegativeButton("Vazgeç", null)
                .show();
    }

    private void unpair(String code) {
        btnUnpair.setEnabled(false);
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> new Thread(() -> {
            boolean ok = false;
            try {
                ok = task.isSuccessful() && Api.unpair(code, task.getResult()) == 200;
            } catch (Exception ignored) {}
            final boolean done = ok;
            runOnUiThread(() -> {
                btnUnpair.setEnabled(true);
                if (!done) {
                    // Sunucuda silinemezse telefonda da silme; yoksa buton telefonu çaldırmaya devam eder.
                    Toast.makeText(this, "Kaldırılamadı. İnternet bağlantınızı kontrol edip tekrar deneyin.",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                prefs.edit().remove("device_code").apply();
                etCode.setText("");
                showPairedStatus("");
                setupMessage(code + " kaldırıldı. Buton Wi-Fi'ye bağlı kalır; yeniden eşleştirmek için "
                        + "yakındaki butonları arayın.", COLOR_SECONDARY);
            });
        }).start());
    }

    private void setupMessage(String message, int color) {
        tvSetup.setText(message);
        tvSetup.setTextColor(color);
    }

    private void setBusy(boolean busy) {
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        btnScan.setEnabled(!busy);
        btnScan.setAlpha(busy ? 0.5f : 1f);
        btnPair.setEnabled(!busy);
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
            new MaterialAlertDialogBuilder(this)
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

        if (requestCode == REQ_LOCATION) {
            if (hasLocationPermission()) {
                startNearbyScan();
            } else {
                // Konum izni verilmediyse listeyi Android'in kendi penceresi gösterir.
                setupMessage("Konum izni verilmedi; butonu Android'in penceresinden seçin.", COLOR_SECONDARY);
                startButtonSetup(null);
            }
            return;
        }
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

        for (Perm p : Perm.values()) {
            boolean ok = isGranted(p);
            if (!ok) missing++;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(48));

            View dot = new View(this);
            dot.setBackgroundResource(R.drawable.dot);
            dot.setBackgroundTintList(ColorStateList.valueOf(ok ? COLOR_OK : COLOR_BAD));
            row.addView(dot, new LinearLayout.LayoutParams(dp(8), dp(8)));

            TextView label = new TextView(this);
            label.setText(p.title);
            label.setTextColor(ok ? COLOR_SECONDARY : COLOR_TEXT);
            label.setTextSize(14);
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            lp.setMarginStart(dp(12));
            row.addView(label, lp);

            if (!ok) row.addView(smallButton("İzin ver", v -> request(p, true)));
            permContainer.addView(row);
        }

        if (missing == 0) {
            tvPermSummary.setText("Tüm izinler tamam.");
            tvPermSummary.setTextColor(COLOR_OK);
        } else {
            tvPermSummary.setText(missing + " izin eksik. Alarm her durumda çalmayabilir.");
            tvPermSummary.setTextColor(COLOR_BAD);
        }
    }

    private Button smallButton(String text, View.OnClickListener onClick) {
        AppCompatButton b = new AppCompatButton(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(COLOR_TEXT);
        b.setBackgroundResource(R.drawable.btn_glass);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setOnClickListener(onClick);
        b.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)));
        return b;
    }

    // ------------------------------------------------- yakındaki butonları ara

    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Kurulum modundaki butonlar "TelefonumuBul-TB-XXXX" adlı bir Wi-Fi ağı yayınlar.
     * Android Wi-Fi taramasını konum iznine bağladığı için izin burada, yalnızca
     * kullanıcı aramayı başlattığında istenir. İzin ya da konum yoksa aynı iş
     * Android'in kendi cihaz seçme penceresiyle yapılır.
     */
    private void startNearbyScan() {
        nearbyContainer.removeAllViews();
        onlineCodes = new ArrayList<>();
        setupModeFound.clear();
        setBusy(true);
        setupMessage("Yakındaki butonlar aranıyor…", COLOR_SECONDARY);

        // 1) Zaten Wi-Fi'ye bağlı olup eşleşmemiş butonlar (örneğin eşleşmesi kaldırılmış olan).
        new Thread(() -> {
            List<String> codes = new ArrayList<>();
            try {
                codes = Api.nearbyUnpaired();
            } catch (Exception ignored) {}
            final List<String> result = codes;
            runOnUiThread(() -> {
                onlineCodes = result;
                scanForSetupMode();
            });
        }).start();
    }

    /** 2) Kurulum modunda Wi-Fi ağı yayınlayan butonlar. */
    private void scanForSetupMode() {
        // Bağlı bir buton bulunduysa izin istemek ya da başka pencere açmak gereksiz; eldekini göster.
        boolean haveOnline = !onlineCodes.isEmpty();

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (haveOnline) renderNearby();
            else {
                setBusy(false);
                setupMessage("Otomatik kurulum Android 10 ve üstünde çalışır. Kodu elle girin.", COLOR_BAD);
            }
            return;
        }
        if (!hasLocationPermission()) {
            if (haveOnline) {
                renderNearby();
                return;
            }
            setBusy(false);
            ActivityCompat.requestPermissions(this, new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            return;
        }

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean locationOn = Build.VERSION.SDK_INT < 28 || lm.isLocationEnabled();
        if (wm == null || !wm.isWifiEnabled() || !locationOn) {
            if (haveOnline) {
                renderNearby();
                return;
            }
            setupMessage("Wi-Fi ya da konum kapalı; butonu Android'in penceresinden seçin.", COLOR_SECONDARY);
            startButtonSetup(null);
            return;
        }

        stopScanListening();
        IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(scanReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(scanReceiver, filter);
        }
        scanReceiverRegistered = true;

        boolean started = false;
        try {
            started = wm.startScan();
        } catch (Exception ignored) {}
        // Android taramayı sıklık sınırına takarsa son bilinen sonuçlar gösterilir.
        handler.postDelayed(scanTimeout, started ? 12000 : 800);
    }

    private void stopScanListening() {
        handler.removeCallbacks(scanTimeout);
        if (scanReceiverRegistered) {
            try {
                unregisterReceiver(scanReceiver);
            } catch (Exception ignored) {}
            scanReceiverRegistered = false;
        }
    }

    private void showScanResults() {
        if (!scanReceiverRegistered) return;
        stopScanListening();

        // Aynı buton birden fazla kez görünebilir; en güçlü sinyali tut.
        setupModeFound.clear();
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            for (ScanResult r : wm.getScanResults()) {
                String ssid = r.SSID;
                if (ssid == null || !ssid.startsWith(ButtonSetup.SSID_PREFIX)) continue;
                Integer old = setupModeFound.get(ssid);
                if (old == null || r.level > old) setupModeFound.put(ssid, r.level);
            }
        } catch (SecurityException e) {
            if (onlineCodes.isEmpty()) {
                setupMessage("Wi-Fi taraması için izin yok; butonu Android'in penceresinden seçin.", COLOR_SECONDARY);
                startButtonSetup(null);
                return;
            }
        }
        renderNearby();
    }

    /** Bulunan butonları listeler: önce Wi-Fi'ye bağlı olanlar, sonra kurulum bekleyenler. */
    private void renderNearby() {
        setBusy(false);
        nearbyContainer.removeAllViews();

        int total = onlineCodes.size() + setupModeFound.size();
        if (total == 0) {
            setupMessage("Yakında buton bulunamadı. Yeni bir butonun ışığı mavi yanıyor olmalı; "
                    + "Wi-Fi'ye bağlı bir buton ise telefonla aynı ağda olmalı.", COLOR_BAD);
            return;
        }
        setupMessage(total == 1 ? "1 buton bulundu." : total + " buton bulundu.", COLOR_OK);

        for (String code : onlineCodes) {
            nearbyContainer.addView(nearbyRow(code, "Wi-Fi'ye bağlı, eşleşmeye hazır", "Eşleştir", v -> {
                etCode.setText(code);
                pairDevice();
            }));
        }
        for (Map.Entry<String, Integer> e : setupModeFound.entrySet()) {
            final String ssid = e.getKey();
            int level = e.getValue();
            String signal = level >= -60 ? "sinyal güçlü" : level >= -75 ? "sinyal orta" : "sinyal zayıf";
            nearbyContainer.addView(nearbyRow(ssid.substring(ButtonSetup.SSID_PREFIX.length()),
                    "Kurulum bekliyor, " + signal, "Kur", v -> startButtonSetup(ssid)));
        }
    }

    private View nearbyRow(String code, String subtitle, String action, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.glass_row);
        row.setPadding(dp(16), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        row.setLayoutParams(rowLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(code);
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(16);
        texts.addView(title);

        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextColor(COLOR_SECONDARY);
        sub.setTextSize(12);
        texts.addView(sub);

        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row.addView(smallButton(action, onClick));
        return row;
    }

    // -------------------------------------------------------- otomatik kurulum

    /** @param ssid kurulacak butonun ağ adı; null ise Android'in penceresi yakındakileri listeler */
    private void startButtonSetup(String ssid) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        // Açık bir VPN, uygulamanın butonun ağına erişmesini engelleyebilir; baştan uyar.
        if (ButtonSetup.isVpnActive(this)) {
            setBusy(false);
            offerManualWifi("Android bu telefonda etkin bir VPN bağlantısı bildiriyor (Ayarlar'da \"VPN\" "
                    + "diye aratarak hangi uygulama olduğunu görebilirsiniz). VPN açıkken uygulama butona "
                    + "doğrudan bağlanamıyor; bu yüzden yedek yöntem kullanılacak.");
            return;
        }
        runButtonSetup(ssid);
    }

    private void runButtonSetup(String ssid) {
        if (buttonSetup != null) buttonSetup.cancel();
        setBusy(true);

        buttonSetup = new ButtonSetup(this, setupListener());
        buttonSetup.start(ssid);
    }

    private ButtonSetup.Listener setupListener() {
        return new ButtonSetup.Listener() {
            @Override
            public void onAccessDenied(String diagnostics) {
                android.util.Log.w("ButtonSetup", "Erişim reddedildi. " + diagnostics);
                offerManualWifi("Telefon, uygulamanın butona doğrudan bağlanmasına izin vermedi.");
            }

            @Override
            public void onStatus(String message) {
                setupMessage(message, COLOR_SECONDARY);
            }

            @Override
            public void onButtonFound(String code, List<String> networks) {
                setupMessage("Butona bağlanıldı: " + code, COLOR_SECONDARY);
                etCode.setText(code);
                askHomeWifi(networks);
            }

            @Override
            public void onButtonOnline(String code) {
                setupMessage("Buton internete bağlandı, eşleştiriliyor…", COLOR_SECONDARY);
                nearbyContainer.removeAllViews();
                etCode.setText(code);
                pairDevice();
            }

            @Override
            public void onError(String message) {
                setBusy(false);
                setupMessage(message, COLOR_BAD);
            }
        };
    }

    /** Butonun gördüğü ağlardan birini ve şifresini sorar. */
    private void askHomeWifi(List<String> networks) {
        askWifi(networks, "Buton hangi Wi-Fi'ye bağlansın?", "Liste, butonun gördüğü ağlardır.", "Bağla",
                (ssid, pass) -> {
                    if (ssid.isEmpty()) {
                        buttonSetup.cancel();
                        setBusy(false);
                        setupMessage("Wi-Fi adı boş bırakıldı. Tekrar deneyin.", COLOR_BAD);
                        return;
                    }
                    buttonSetup.sendWifi(ssid, pass);
                },
                () -> {
                    buttonSetup.cancel();
                    setBusy(false);
                    setupMessage("Kurulum iptal edildi.", COLOR_SECONDARY);
                });
    }

    private void askWifi(List<String> networks, String title, String message, String okLabel,
                         WifiChoice onChosen, Runnable onCancel) {
        final String manual = "Listede yok (elle yaz)";
        int pad = dp(22);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        final List<String> items = new ArrayList<>(networks);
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

        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                etSsid.setVisibility(manual.equals(items.get(position)) ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setView(box)
                .setCancelable(false)
                .setPositiveButton(okLabel, (d, w) -> {
                    String selected = (String) spinner.getSelectedItem();
                    String ssid = manual.equals(selected) ? etSsid.getText().toString().trim() : selected;
                    onChosen.chosen(ssid, etPass.getText().toString());
                })
                .setNegativeButton("Vazgeç", (d, w) -> onCancel.run())
                .show();
    }

    // ------------------------------------------------------------- eşleştirme

    private void pairDevice() {
        final String code = etCode.getText().toString().trim().toUpperCase();
        final String name = etName.getText().toString().trim();

        if (code.isEmpty()) {
            setBusy(false);
            setupMessage("Buton kodunu girin (örnek: TB-A458).", COLOR_BAD);
            return;
        }

        setBusy(true);
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful()) {
                setBusy(false);
                String msg = task.getException() != null ? task.getException().getMessage() : "bilinmeyen hata";
                setupMessage("Bildirim kimliği alınamadı: " + msg, COLOR_BAD);
                return;
            }
            final String token = task.getResult();
            new Thread(() -> {
                String error = null;
                try {
                    int status = Api.pair(code, name, token);
                    if (status == 409) {
                        error = "Bu kodla internete bağlanmış bir buton yok. Kodu kontrol edin "
                                + "ya da butonu yakındakileri arayarak kurun.";
                    } else if (status != 200) {
                        error = "Eşleştirme hatası: " + status;
                    }
                } catch (Exception e) {
                    error = "Sunucuya bağlanılamadı. İnternet bağlantınızı kontrol edin.";
                }
                final String err = error;
                runOnUiThread(() -> {
                    setBusy(false);
                    if (err != null) {
                        setupMessage(err, COLOR_BAD);
                        return;
                    }
                    prefs.edit().putString("device_code", code).putString("device_name", name).apply();
                    showPairedStatus(code);
                    nearbyContainer.removeAllViews();
                    setupMessage("Kurulum tamam. Butona basarak deneyin.", COLOR_OK);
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
                String token = com.google.android.gms.tasks.Tasks.await(
                        FirebaseMessaging.getInstance().getToken(), 15, java.util.concurrent.TimeUnit.SECONDS);
                result = Api.trigger(code, token);
            } catch (Exception e) {
                result = "Sunucuya bağlanılamadı";
            }
            if (!"sent".equals(result)) {
                final String msg = "Sunucu denemesi başarısız: " + result;
                runOnUiThread(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
            }
        }).start(), 10000);
    }
}
