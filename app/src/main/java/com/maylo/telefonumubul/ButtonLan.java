package com.maylo.telefonumubul;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;

/**
 * Ev ağına bağlı butonla aynı ağ üzerinden doğrudan konuşur (Wi-Fi ayarını değiştirmek için).
 * Çağrılar senkron; arka plan iş parçacığından çağırın.
 */
final class ButtonLan {

    private ButtonLan() {}

    /** Butonun kodu, bağlı olduğu ağ, gördüğü ağlar ve son ağ değişikliğinin sonucu. */
    static JSONObject info(String host, boolean rescan) throws Exception {
        return new JSONObject(http(host, "GET", rescan ? "/info?rescan=1" : "/info", null));
    }

    /** Butona yeni ağı dener; buton bağlanamazsa kendiliğinden eski ağına döner. */
    static void save(String host, String ssid, String password) throws Exception {
        http(host, "POST", "/save", "ssid=" + URLEncoder.encode(ssid, "UTF-8")
                + "&pass=" + URLEncoder.encode(password, "UTF-8"));
    }

    /** Yanıt başlığındaki Content-Length kadar gövde geldiyse bağlantının kapanmasını bekleme. */
    private static boolean bodyComplete(String raw) {
        int headerEnd = raw.indexOf("\r\n\r\n");
        if (headerEnd < 0) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)\r\nContent-Length:\\s*(\\d+)").matcher(raw.substring(0, headerEnd));
        return m.find() && raw.length() - (headerEnd + 4) >= Integer.parseInt(m.group(1));
    }

    private static String http(String host, String method, String path, String formBody) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, 80), 4000);
            socket.setSoTimeout(15000);

            byte[] body = formBody == null ? new byte[0] : formBody.getBytes("UTF-8");
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.0\r\n");
            head.append("Host: ").append(host).append("\r\n");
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
            try {
                while ((n = is.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (bodyComplete(out.toString("ISO-8859-1"))) break;
                }
            } catch (java.net.SocketTimeoutException e) {
                // Buton yanıtı gönderip bağlantıyı kapatmadan ağ değiştirmiş olabilir; gelen kadarıyla devam et.
                if (out.size() == 0) throw e;
            }

            String response = out.toString("UTF-8");
            int headerEnd = response.indexOf("\r\n\r\n");
            if (headerEnd < 0 || !response.startsWith("HTTP/")) throw new Exception("Geçersiz yanıt");
            String statusLine = response.substring(0, response.indexOf("\r\n"));
            String[] parts = statusLine.split(" ");
            if (parts.length < 2 || !"200".equals(parts[1])) throw new Exception(statusLine);
            return response.substring(headerEnd + 4);
        }
    }
}
