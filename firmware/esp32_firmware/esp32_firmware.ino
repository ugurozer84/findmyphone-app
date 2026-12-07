#include <WiFi.h>
#include <WebServer.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>
#include <esp_mac.h>
#include <Preferences.h>

// Loglari hem dahili USB'ye (Serial) hem de UART girisine (Serial0) yaz;
// boylece kart hangi USB girisinden bagli olursa olsun log okunabilir.
class DualLog : public Print {
public:
  size_t write(uint8_t c) override { Serial0.write(c); return Serial.write(c); }
  size_t write(const uint8_t* buf, size_t n) override { Serial0.write(buf, n); return Serial.write(buf, n); }
};
DualLog Log;

// PIN TANIMLARI
#define BUTTON_PIN 0      // ESP32-S3 uzerindeki dahili BOOT butonu (veya harici baglanan buton)
#define STATUS_LED 48     // ESP32-S3 dahili RGB / LED

const char* API_URL = "https://telefonumubul.maylo.tech/api/trigger";
const char* HELLO_URL = "https://telefonumubul.maylo.tech/api/hello";
String DEVICE_CODE = "";

Preferences preferences;
WebServer server(80);

bool isConfigMode = false;
bool hasSavedWifi = false;
String networksJson = "[]"; // kurulum modunda butonun gordugu Wi-Fi aglari
unsigned long buttonPressTime = 0;
bool buttonActive = false;

String getDeviceCode() {
  // Wi-Fi baslamadan WiFi.macAddress() sifir donebilir; MAC'i dogrudan cipten oku.
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char code[10];
  snprintf(code, sizeof(code), "TB-%02X%02X", mac[4], mac[5]);
  return String(code);
}

// Dahili RGB LED: mavi = kurulum modu, yesil = basarili, kirmizi = hata
void led(uint8_t r, uint8_t g, uint8_t b) {
  rgbLedWrite(STATUS_LED, r, g, b);
}

void blink(uint8_t r, uint8_t g, uint8_t b, int times) {
  for (int i = 0; i < times; i++) {
    led(r, g, b);
    delay(150);
    led(0, 0, 0);
    delay(150);
  }
}

// HTTPS istegi. Sertifika dogrulanmiyor (setInsecure); baglanti sifreli ama sunucu kimligi kontrol edilmiyor.
int httpsRequest(const String& url, const char* jsonBody, String& response) {
  WiFiClientSecure client;
  client.setInsecure();
  HTTPClient http;
  http.setTimeout(10000);
  if (!http.begin(client, url)) return -1000;
  int code;
  if (jsonBody) {
    http.addHeader("Content-Type", "application/json");
    code = http.POST(String(jsonBody));
  } else {
    code = http.GET();
  }
  if (code > 0) response = http.getString();
  else response = http.errorToString(code);
  http.end();
  return code;
}

void handleRoot() {
  String html = "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>";
  html += "<title>Telefonumu Bul Kurulum</title>";
  html += "<style>body{font-family:sans-serif;background:#0f172a;color:#fff;padding:20px;text-align:center;}";
  html += ".card{background:#1e293b;padding:24px;border-radius:18px;max-width:350px;margin:auto;box-shadow:0 10px 25px rgba(0,0,0,0.5);}";
  html += "input{width:100%;padding:14px;margin:8px 0;border-radius:10px;border:1px solid #334155;background:#0f172a;color:#fff;box-sizing:border-box;font-size:15px;}";
  html += "button{width:100%;padding:14px;background:#3b82f6;color:#fff;border:none;border-radius:10px;font-weight:bold;cursor:pointer;font-size:16px;margin-top:10px;}";
  html += ".badge{background:#1e3a8a;border:1px solid #3b82f6;padding:8px 16px;border-radius:20px;display:inline-block;margin-bottom:16px;color:#93c5fd;font-weight:700;}";
  html += "</style></head><body><div class='card'>";
  html += "<h2>🔔 Telefonumu Bul</h2>";
  html += "<div class='badge'>Cihaz Kodu: " + DEVICE_CODE + "</div>";
  html += "<p style='font-size:13px;color:#94a3b8;margin-bottom:15px;'>Bu kodu mobil uygulamaya girerek eşleştirin.</p>";
  html += "<form action='/save' method='POST'>";
  html += "<input type='text' name='ssid' placeholder='Wi-Fi Adı (SSID)' required>";
  html += "<input type='password' name='pass' placeholder='Wi-Fi Şifresi'>";
  html += "<button type='submit'>Kaydet ve Bağlan</button>";
  html += "</form></div></body></html>";
  server.send(200, "text/html", html);
}

void handleSave() {
  String ssid = server.arg("ssid");
  String pass = server.arg("pass");

  preferences.begin("tb-cfg", false);
  preferences.putString("ssid", ssid);
  preferences.putString("pass", pass);
  preferences.end();

  server.send(200, "text/html", "<body style='background:#0f172a;color:#fff;font-family:sans-serif;text-align:center;padding:40px;'><h2>Kaydedildi! 🚀</h2><p>Cihaz yeniden baslatiliyor...</p></body>");
  delay(1500);
  ESP.restart();
}

String jsonEscape(const String& in) {
  String out;
  for (size_t i = 0; i < in.length(); i++) {
    char c = in[i];
    if (c == '"' || c == '\\') { out += '\\'; out += c; }
    else if ((uint8_t)c < 0x20) out += ' ';
    else out += c;
  }
  return out;
}

// Cevredeki aglari tara; uygulama kullaniciya bu listeyi gosterir.
// Buton yalnizca 2.4 GHz gordugu icin listede cikan her aga baglanabilir.
void scanNetworks() {
  int n = WiFi.scanNetworks();
  String json = "[";
  int added = 0;
  for (int i = 0; i < n && added < 15; i++) {
    String ssid = WiFi.SSID(i);
    if (ssid.length() == 0 || ssid.startsWith("TelefonumuBul-")) continue;
    String item = "\"" + jsonEscape(ssid) + "\"";
    if (json.indexOf(item) >= 0) continue; // ayni ag birden fazla erisim noktasindan gorunebilir
    if (added > 0) json += ",";
    json += item;
    added++;
  }
  json += "]";
  networksJson = json;
  WiFi.scanDelete();
  Log.println("[TARAMA] Aglar: " + networksJson);
}

// Mobil uygulama icin: cihaz kodu ve gorulen aglar
void handleInfo() {
  if (server.hasArg("rescan")) scanNetworks();
  server.send(200, "application/json",
              "{\"code\":\"" + DEVICE_CODE + "\",\"networks\":" + networksJson + "}");
}

void startConfigPortal() {
  isConfigMode = true;
  WiFi.mode(WIFI_AP_STA); // STA tarafi yalnizca ag taramasi icin
  WiFi.disconnect();
  String apName = "TelefonumuBul-" + DEVICE_CODE;
  WiFi.softAP(apName.c_str());
  scanNetworks();

  Log.println("\n==================================");
  Log.println("[KURULUM MODU] Hotspot acildi: " + apName);
  Log.println("Kurulum sayfasi: http://192.168.4.1");
  Log.println("==================================");

  server.on("/", handleRoot);
  server.on("/info", handleInfo);
  server.on("/save", HTTP_POST, handleSave);
  server.begin();
  led(0, 0, 40);
}

void triggerCall() {
  if (WiFi.status() != WL_CONNECTED) {
    Log.println("[HATA] Wi-Fi bagli degil! Yeniden baglaniliyor...");
    WiFi.reconnect();
    blink(40, 0, 0, 3);
    return;
  }

  Log.println("[TETIKLENDI] Butona basildi! Sunucuya bildiriliyor: " + DEVICE_CODE);
  led(40, 25, 0);

  String payload = "{\"code\":\"" + DEVICE_CODE + "\"}";
  String response;
  int httpCode = httpsRequest(API_URL, payload.c_str(), response);

  if (httpCode > 0) {
    Log.printf("[SUNUCU (%d)]: %s\n", httpCode, response.c_str());
  } else {
    Log.printf("[HATA] HTTP Istek basarisiz (%d): %s\n", httpCode, response.c_str());
  }

  // Yesil: telefona iletildi. Kirmizi: sunucuya ulasilamadi ya da telefon eslesmemis.
  if (httpCode == 200 && response.indexOf("\"fcm_status\":\"sent\"") >= 0) blink(0, 40, 0, 3);
  else blink(40, 0, 0, 5);
}

// Acilista sunucuya "baglandim" de. Sunucu yalnizca bunu yapmis butonlarla eslesmeye izin verir.
void sayHello() {
  String payload = "{\"code\":\"" + DEVICE_CODE + "\"}";
  String response;
  int httpCode = -1;
  for (int attempt = 0; attempt < 3 && httpCode != 200; attempt++) {
    httpCode = httpsRequest(HELLO_URL, payload.c_str(), response);
    Log.printf("[HELLO (%d)]: %s\n", httpCode, response.c_str());
    if (httpCode != 200) delay(2000);
  }
}

void setup() {
  Serial.begin(115200);
  Serial0.begin(115200);
  pinMode(BUTTON_PIN, INPUT_PULLUP);
  led(0, 0, 0);
  delay(1500); // USB seri baglantisinin acilmasi icin

  DEVICE_CODE = getDeviceCode();
  Log.println("\n\n>>> TELEFONUMU BUL ESP32 BASLADI <<<");
  Log.println(">>> CIHAZ KODU: " + DEVICE_CODE);

  preferences.begin("tb-cfg", true);
  String savedSSID = preferences.getString("ssid", "");
  String savedPass = preferences.getString("pass", "");
  preferences.end();

  hasSavedWifi = savedSSID != "";

  if (savedSSID == "") {
    Log.println("[BILGI] Kayitli Wi-Fi yok. Kurulum moduna geciliyor.");
    startConfigPortal();
  } else {
    Log.println("Wi-Fi baglaniliyor: " + savedSSID);
    WiFi.mode(WIFI_STA);
    WiFi.setAutoReconnect(true);
    WiFi.begin(savedSSID.c_str(), savedPass.c_str());

    int timeout = 40; // 20 saniye bekle
    while (WiFi.status() != WL_CONNECTED && timeout > 0) {
      delay(500);
      Log.print(".");
      timeout--;
    }

    if (WiFi.status() == WL_CONNECTED) {
      Log.println("\n[BAGLANDI] IP: " + WiFi.localIP().toString());
      blink(0, 40, 0, 2);
      sayHello();
    } else {
      Log.println("\n[BAGLANAMADI] Sinyal yok veya sifre yanlis. Kurulum moduna geciliyor...");
      startConfigPortal();
    }
  }
}

void loop() {
  static unsigned long lastStatus = 0;
  if (millis() - lastStatus > 5000) {
    lastStatus = millis();
    if (isConfigMode) Log.println("[DURUM] Kurulum modu. Kod: " + DEVICE_CODE + " | Hotspot: TelefonumuBul-" + DEVICE_CODE);
    else Log.printf("[DURUM] Kod: %s | Wi-Fi: %s | RSSI: %d\n", DEVICE_CODE.c_str(),
                       WiFi.status() == WL_CONNECTED ? "bagli" : "KOPUK", WiFi.RSSI());
  }

  if (isConfigMode) {
    server.handleClient();
    // Kayitli ag varken kurulum moduna dusulduyse (modem gec acildi vb.) 3 dakikada bir yeniden dene.
    if (hasSavedWifi && millis() > 180000) ESP.restart();
    return;
  }

  // Buton kontrolü (Active LOW)
  if (digitalRead(BUTTON_PIN) == LOW) {
    if (!buttonActive) {
      buttonActive = true;
      buttonPressTime = millis();
    }

    // 5 saniye basili tutulursa Wi-Fi sifirla
    if (millis() - buttonPressTime > 5000) {
      Log.println("\n[SIFIRLAMA] 5 saniye basildi. Wi-Fi sifirlaniyor...");
      preferences.begin("tb-cfg", false);
      preferences.clear();
      preferences.end();
      hasSavedWifi = false;
      buttonActive = false;
      startConfigPortal();
      delay(1000);
    }
  } else {
    if (buttonActive) {
      unsigned long duration = millis() - buttonPressTime;
      buttonActive = false;
      if (duration > 50 && duration < 3000) {
        triggerCall();
      }
    }
  }
}
