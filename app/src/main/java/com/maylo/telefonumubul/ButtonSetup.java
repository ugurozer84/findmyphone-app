package com.maylo.telefonumubul;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PatternMatcher;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * Butonu (ESP32) uygulama içinden kurar: butonun kurulum ağına bağlanır, kodunu ve
 * gördüğü Wi-Fi ağlarını okur, seçilen ağın bilgilerini gönderir ve butonun
 * sunucuya bağlanmasını bekler. Konum izni gerekmez; ağı sistemin kendi penceresi bulur.
 */
@RequiresApi(Build.VERSION_CODES.Q)
final class ButtonSetup {

    interface Listener {
        void onStatus(String message);

        /** Butona bağlanıldı; kullanıcıdan ev ağı ve şifresi istenmeli, sonra {@link #sendWifi} çağrılmalı. */
        void onButtonFound(String code, List<String> networks);

        /** Buton internete çıktı; artık bu kodla eşleşilebilir. */
        void onButtonOnline(String code);

        void onError(String message);
    }

    private static final String TAG = "ButtonSetup";
    private static final String SSID_PREFIX = "TelefonumuBul-";
    private static final String BUTTON_HOST = "http://192.168.4.1";

    private final ConnectivityManager cm;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ConnectivityManager.NetworkCallback callback;
    private Network buttonNetwork;
    private String code;
    private volatile boolean finished = false;
    private boolean wifiSent = false;

    ButtonSetup(Context context, Listener listener) {
        this.cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.listener = listener;
    }

    void start() {
        status("Buton aranıyor…");
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                .setSsidPattern(new PatternMatcher(SSID_PREFIX, PatternMatcher.PATTERN_PREFIX))
                .build();
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();

        callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                if (buttonNetwork != null) return;
                buttonNetwork = network;
                new Thread(() -> readInfo(network)).start();
            }

            @Override
            public void onUnavailable() {
                fail("Buton bulunamadı ya da bağlantı iptal edildi. Butonun LED'i mavi yanıyor mu?");
            }

            @Override
            public void onLost(@NonNull Network network) {
                if (!wifiSent) fail("Butonla bağlantı koptu. Tekrar deneyin.");
            }
        };
        try {
            cm.requestNetwork(request, callback, 90000);
        } catch (Exception e) {
            Log.e(TAG, "requestNetwork başarısız", e);
            fail("Wi-Fi bağlantısı başlatılamadı: " + e.getMessage());
        }
    }

    void cancel() {
        finished = true;
        releaseNetwork();
    }

    private void readInfo(Network network) {
        status("Butona bağlanıldı, bilgiler okunuyor…");
        Exception last = null;
        for (int attempt = 0; attempt < 6 && !finished; attempt++) {
            try {
                JSONObject info = new JSONObject(http(network, "GET", "/info", null));
                code = info.getString("code");
                List<String> networks = new ArrayList<>();
                JSONArray arr = info.optJSONArray("networks");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) networks.add(arr.getString(i));
                }
                final String c = code;
                main.post(() -> {
                    if (!finished) listener.onButtonFound(c, networks);
                });
                return;
            } catch (Exception e) {
                last = e;
                sleep(1500);
            }
        }
        Log.e(TAG, "/info okunamadı", last);
        fail("Butonun bilgileri okunamadı. Butonun yazılımı eski olabilir.");
    }

    /** Seçilen ev ağını butona gönderir ve butonun sunucuya bağlanmasını bekler. */
    void sendWifi(String ssid, String password) {
        final Network network = buttonNetwork;
        if (network == null || code == null) {
            fail("Butonla bağlantı yok. Tekrar deneyin.");
            return;
        }
        wifiSent = true;
        new Thread(() -> {
            status("Wi-Fi bilgileri butona gönderiliyor…");
            final long sentAt = System.currentTimeMillis();
            try {
                String body = "ssid=" + URLEncoder.encode(ssid, "UTF-8")
                        + "&pass=" + URLEncoder.encode(password, "UTF-8");
                http(network, "POST", "/save", body);
            } catch (Exception e) {
                // Buton yanıtı gönderirken yeniden başlıyor olabilir; asıl kanıt sunucuya bağlanması.
                Log.w(TAG, "/save yanıtı alınamadı: " + e.getMessage());
            }
            releaseNetwork(); // telefon kendi ağına dönsün

            status("Buton Wi-Fi'ye bağlanıyor…");
            long deadline = System.currentTimeMillis() + 75000;
            while (System.currentTimeMillis() < deadline && !finished) {
                sleep(3000);
                try {
                    int secsAgo = Api.buttonSeenSecsAgo(code);
                    long elapsedSecs = (System.currentTimeMillis() - sentAt) / 1000;
                    if (secsAgo >= 0 && secsAgo <= elapsedSecs + 5) {
                        finished = true;
                        final String c = code;
                        main.post(() -> listener.onButtonOnline(c));
                        return;
                    }
                } catch (Exception e) {
                    Log.d(TAG, "Sunucu henüz erişilebilir değil: " + e.getMessage());
                }
            }
            fail("Buton Wi-Fi'ye bağlanamadı. Şifreyi kontrol edip tekrar deneyin; "
                    + "buton yaklaşık yarım dakika içinde yeniden kurulum moduna döner.");
        }).start();
    }

    private String http(Network network, String method, String path, String formBody) throws Exception {
        HttpURLConnection c = (HttpURLConnection) network.openConnection(new URL(BUTTON_HOST + path));
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(12000);
            c.setRequestMethod(method);
            if (formBody != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream os = c.getOutputStream()) {
                    os.write(formBody.getBytes("UTF-8"));
                }
            }
            int status = c.getResponseCode();
            if (status != 200) throw new Exception("HTTP " + status);
            try (InputStream is = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    private void releaseNetwork() {
        if (callback != null) {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Exception ignored) {}
            callback = null;
        }
    }

    private void status(String message) {
        main.post(() -> {
            if (!finished) listener.onStatus(message);
        });
    }

    private void fail(String message) {
        if (finished) return;
        finished = true;
        releaseNetwork();
        main.post(() -> listener.onError(message));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {}
    }
}
