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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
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

        /**
         * Telefon, uygulamanın butonun ağını kullanmasını reddetti (genellikle açık bir VPN yüzünden).
         * Yedek yol: kullanıcı ağa Wi-Fi ayarlarından bağlanır, sonra {@link #startManual} çağrılır.
         */
        void onAccessDenied(String diagnostics);
    }

    private static final String TAG = "ButtonSetup";
    static final String SSID_PREFIX = "TelefonumuBul-";
    private static final byte[] BUTTON_IP = {(byte) 192, (byte) 168, 4, 1};

    private final Context context;
    private final ConnectivityManager cm;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ConnectivityManager.NetworkCallback callback;
    private Network buttonNetwork;
    private String code;
    private volatile boolean finished = false;
    private boolean wifiSent = false;
    /** Yedek yol: ağa kullanıcı sistem ayarlarından bağlandı; istekler telefonun varsayılan ağından gider. */
    private boolean manual = false;

    ButtonSetup(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.listener = listener;
    }

    /**
     * @param ssid bağlanılacak butonun ağ adı; null ise Android'in kendi penceresi
     *             yakındaki tüm butonları listeler.
     */
    void start(String ssid) {
        status(ssid == null ? "Buton aranıyor…" : "Butona bağlanılıyor…");
        WifiNetworkSpecifier.Builder builder = new WifiNetworkSpecifier.Builder();
        if (ssid != null) builder.setSsid(ssid);
        else builder.setSsidPattern(new PatternMatcher(SSID_PREFIX, PatternMatcher.PATTERN_PREFIX));
        WifiNetworkSpecifier specifier = builder.build();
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
                // Bazı telefonlar internetsiz ağa giden istekleri mobil veriye yönlendirir;
                // kurulum süresince uygulamayı butonun ağına sabitle.
                try {
                    cm.bindProcessToNetwork(network);
                } catch (Exception e) {
                    Log.w(TAG, "bindProcessToNetwork başarısız", e);
                }
                new Thread(() -> readInfo(network)).start();
            }

            @Override
            public void onUnavailable() {
                fail("Butona bağlanılamadı ya da bağlantı iptal edildi. Butonun ışığı mavi yanıyor mu?");
            }

            @Override
            public void onLost(@NonNull Network network) {
                if (!wifiSent && !finished) fail("Butonla bağlantı koptu. Tekrar deneyin.");
            }
        };
        try {
            cm.requestNetwork(request, callback, 90000);
        } catch (Exception e) {
            Log.e(TAG, "requestNetwork başarısız", e);
            fail("Wi-Fi bağlantısı başlatılamadı: " + e.getMessage());
        }
    }

    /** Hatanın sebebini uzaktan anlayabilmek için telefonun ağ durumunun kısa özeti. */
    private String diagnostics(Network button) {
        StringBuilder sb = new StringBuilder();
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE)
                .append(" (").append(Build.VERSION.SDK_INT).append(")");
        sb.append(" | VPN: ").append(isVpnActive(context) ? "VAR" : "yok");
        try {
            String alwaysOn = android.provider.Settings.Secure.getString(
                    context.getContentResolver(), "always_on_vpn_app");
            String lockdown = android.provider.Settings.Secure.getString(
                    context.getContentResolver(), "always_on_vpn_lockdown");
            sb.append(" | surekli VPN: ").append(alwaysOn == null ? "yok" : alwaysOn)
                    .append(" kilit=").append(lockdown);
        } catch (Exception e) {
            sb.append(" | surekli VPN: okunamadi");
        }
        try {
            android.os.UserManager um = (android.os.UserManager) context.getSystemService(Context.USER_SERVICE);
            sb.append(" | profil sayisi: ").append(um.getUserProfiles().size());
        } catch (Exception ignored) {}
        try {
            sb.append(" | aglar:");
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) continue;
                sb.append(' ').append(n.equals(button) ? "*" : "").append(n).append('[');
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sb.append("wifi ");
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sb.append("hucresel ");
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sb.append("VPN ");
                if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)) sb.append("KISITLI ");
                if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) sb.append("vpn-ustu ");
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) sb.append("internet");
                sb.append(']');
            }
            Network active = cm.getActiveNetwork();
            sb.append(" | etkin: ").append(active);
            NetworkCapabilities bc = button == null ? null : cm.getNetworkCapabilities(button);
            sb.append(" | buton agi: ").append(bc == null ? "gorunmuyor" : "gorunuyor");
        } catch (Exception e) {
            sb.append(" | aglar okunamadi: ").append(e.getMessage());
        }
        return sb.toString();
    }

    /** Telefonda etkin bir VPN bağlantısı var mı? */
    static boolean isVpnActive(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Yedek yol. Kullanıcı butonun ağına Wi-Fi ayarlarından bağlandıktan sonra çağrılır;
     * uygulama ağı kendisi seçmediği için Android'in erişim engeline takılmaz.
     */
    void startManual() {
        manual = true;
        new Thread(() -> readInfo(null)).start();
    }

    void cancel() {
        finished = true;
        releaseNetwork();
    }

    private void readInfo(Network network) {
        status(manual ? "Buton aranıyor…" : "Butona bağlanıldı, bilgiler okunuyor…");
        Exception last = null;
        int attempts = manual ? 15 : 10;
        for (int attempt = 0; attempt < attempts && !finished; attempt++) {
            // Erişim reddi tekrar denemekle düzelmez; hemen yedek yola geç.
            if (last != null && String.valueOf(last.getMessage()).contains("EPERM")) break;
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
                Log.w(TAG, "/info denemesi " + (attempt + 1) + " başarısız: " + e);
                sleep(2000);
            }
        }
        Log.e(TAG, "/info okunamadı", last);
        String detail = last == null ? "bilinmiyor"
                : last.getClass().getSimpleName() + ": " + last.getMessage();
        if (!manual && detail.contains("EPERM")) {
            // Android, uygulamanın butonun ağını kullanmasına izin vermedi. Bunun bilinen sebebi
            // telefonda açık bir VPN (ya da VPN gibi çalışan reklam engelleyici / güvenlik uygulaması).
            if (finished) return;
            finished = true;
            final String diag = diagnostics(buttonNetwork);
            releaseNetwork();
            main.post(() -> listener.onAccessDenied(diag));
            return;
        }
        if (manual) {
            fail("Butona ulaşılamadı. Wi-Fi ayarlarında butonun ağına (TelefonumuBul-…) bağlı olduğunuzdan "
                    + "emin olun; bağlıysanız mobil veriyi kapatıp tekrar deneyin. Ayrıntı: " + detail);
            return;
        }
        fail("Butonun bilgileri okunamadı. Ayrıntı: " + detail);
    }

    /** Seçilen ev ağını butona gönderir ve butonun sunucuya bağlanmasını bekler. */
    void sendWifi(String ssid, String password) {
        final Network network = buttonNetwork;
        if ((network == null && !manual) || code == null) {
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

    /**
     * Butona düz bir soket üzerinden HTTP isteği gönderir. Android'in HTTP katmanı
     * bilerek kullanılmıyor: o katman düz HTTP'yi güvenlik politikasıyla engelleyebiliyor
     * ve isteği başka bir ağa ya da vekil sunucuya yönlendirebiliyor. Soket doğrudan
     * butonun ağına bağlanır.
     */
    private String http(Network network, String method, String path, String formBody) throws Exception {
        try (Socket socket = network == null ? new Socket() : network.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(BUTTON_IP), 80), 5000);
            socket.setSoTimeout(12000);

            byte[] body = formBody == null ? new byte[0] : formBody.getBytes("UTF-8");
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.0\r\n");
            head.append("Host: 192.168.4.1\r\n");
            head.append("Connection: close\r\n");
            if (formBody != null) {
                head.append("Content-Type: application/x-www-form-urlencoded\r\n");
                head.append("Content-Length: ").append(body.length).append("\r\n");
            }
            head.append("\r\n");

            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("US-ASCII"));
            os.write(body);
            os.flush();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            InputStream is = socket.getInputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);

            String response = out.toString("UTF-8");
            int headerEnd = response.indexOf("\r\n\r\n");
            if (headerEnd < 0 || !response.startsWith("HTTP/")) throw new Exception("Geçersiz yanıt");
            String statusLine = response.substring(0, response.indexOf("\r\n"));
            String[] parts = statusLine.split(" ");
            if (parts.length < 2 || !"200".equals(parts[1])) throw new Exception(statusLine);
            return response.substring(headerEnd + 4);
        }
    }

    private void releaseNetwork() {
        try {
            cm.bindProcessToNetwork(null);
        } catch (Exception ignored) {}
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
