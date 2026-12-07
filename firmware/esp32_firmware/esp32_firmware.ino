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
const char* RESET_URL = "https://telefonumubul.maylo.tech/api/reset";
String DEVICE_CODE = "";
// Butonun gizli anahtari: ilk acilista uretilir, sunucu ilk baglantida kaydeder. Sunucu,
// butondan geldigi soylenen istekleri bununla dogrular. Sifirlamada silinmez.
String DEVICE_SECRET = "";

#define RESET_HOLD_MS 10000   // bu kadar basili tutulursa buton sifirlanir
#define RESET_WARN_MS 3000    // bu sureden sonra isik uyari icin yanip soner

Preferences preferences;
WebServer server(80);

bool isConfigMode = false;
bool hasSavedWifi = false;
int lastWifiFailReason = 0;      // son basarisiz baglantinin sebep kodu
bool wifiWrongPassword = false;  // son denemede modem sifreyi reddetti mi
String savedSsid, savedPass;     // kayitli ag bilgileri
unsigned long lastWifiRetry = 0;
String networksJson = "[]"; // kurulum modunda butonun gordugu Wi-Fi aglari
// Ev agindayken uygulamadan gelen "baska aga gec" istegi; loop icinde uygulanir.
bool pendingWifiChange = false;
String pendingSsid, pendingPass;
String wifiChangeResult = "";    // "", "ok", "failed", "wrong_password"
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

String loadOrCreateSecret() {
  Preferences id;
  id.begin("tb-id", false);
  String secret = id.getString("secret", "");
  if (secret.length() != 32) {
    char buf[33];
    for (int i = 0; i < 4; i++) snprintf(buf + i * 8, 9, "%08x", (unsigned int)esp_random());
    secret = String(buf);
    id.putString("secret", secret);
  }
  id.end();
  return secret;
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
  html += "<h2>Telefonumu Bul</h2>";
  if (hasSavedWifi && isConfigMode) {
    // Kayitli ag var ama kurulum modundayiz: son deneme basarisiz oldu.
    bool wrongPass = wifiWrongPassword;
    html += "<p style='background:#7f1d1d;border:1px solid #ef4444;padding:10px;border-radius:10px;font-size:14px;'>";
    html += wrongPass ? "Son deneme başarısız: Wi-Fi şifresi yanlış görünüyor. Şifreyi kontrol edip yeniden girin."
                      : "Son deneme başarısız: ağa bağlanılamadı. Ağ adını ve şifreyi kontrol edin.";
    html += "</p>";
  }
  html += "<div class='badge'>Cihaz Kodu: " + DEVICE_CODE + "</div>";
  html += "<p style='font-size:13px;color:#94a3b8;margin-bottom:15px;'>Bu kodu mobil uygulamaya girerek eşleştirin.</p>";
  html += "<form action='/save' method='POST'>";
  html += "<input type='text' name='ssid' placeholder='Wi-Fi Adı (SSID)' required>";
  html += "<input type='password' id='pw' name='pass' placeholder='Wi-Fi Şifresi' autocapitalize='off' autocorrect='off' spellcheck='false'>";
  html += "<label style='display:block;text-align:left;font-size:14px;color:#94a3b8;margin:6px 0;'>";
  html += "<input type='checkbox' style='width:auto;margin-right:8px;' onclick=\"document.getElementById('pw').type=this.checked?'text':'password'\">Şifreyi göster</label>";
  html += "<button type='submit'>Kaydet ve Bağlan</button>";
  html += "</form></div></body></html>";
  server.send(200, "text/html", html);
}

void handleSave() {
  Log.println("[HTTP] /save istegi: " + server.client().remoteIP().toString());
  String ssid = server.arg("ssid");
  String pass = server.arg("pass");
  ssid.trim(); // klavyenin sona ekledigi bosluk ag adini bozmasin

  if (!isConfigMode) {
    // Buton zaten bir aga bagli: yeni agi once dene, olmazsa eskisine don (loop icinde).
    if (ssid.length() == 0) { server.send(400, "text/plain", "ssid bos"); return; }
    pendingSsid = ssid;
    pendingPass = pass;
    pendingWifiChange = true;
    wifiChangeResult = "";
    server.send(200, "application/json", "{\"ok\":true}");
    return;
  }

  preferences.begin("tb-cfg", false);
  preferences.putString("ssid", ssid);
  preferences.putString("pass", pass);
  preferences.end();

  server.send(200, "text/html", "<body style='background:#0f172a;color:#fff;font-family:sans-serif;text-align:center;padding:40px;'><h2>Kaydedildi</h2><p>Cihaz yeniden baslatiliyor...</p></body>");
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
  Log.println("[HTTP] /info istegi: " + server.client().remoteIP().toString());
  if (server.hasArg("rescan")) scanNetworks();
  String ssid = isConfigMode ? String("") : WiFi.SSID();
  server.send(200, "application/json",
              "{\"code\":\"" + DEVICE_CODE + "\",\"mode\":\"" + (isConfigMode ? "setup" : "wifi")
              + "\",\"ssid\":\"" + jsonEscape(ssid) + "\",\"change\":\"" + wifiChangeResult
              + "\",\"networks\":" + networksJson + "}");
}

// Web sunucusu hem kurulum modunda hem ev agindayken calisir; uygulama ag ayarini buradan degistirir.
void startWebServer() {
  static bool routesReady = false;
  if (!routesReady) {
    routesReady = true;
    server.on("/", handleRoot);
    server.on("/info", handleInfo);
    server.on("/save", HTTP_POST, handleSave);
    server.onNotFound([]() {
      Log.println("[HTTP] bilinmeyen istek: " + server.uri());
      server.send(404, "text/plain", "not found");
    });
  }
  server.stop();
  server.begin();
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

  // Kurulum agina baglanan/ayrilan cihazlari logla (teshis icin)
  WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
    if (event == ARDUINO_EVENT_WIFI_AP_STACONNECTED) Log.println("[AP] Bir cihaz baglandi");
    else if (event == ARDUINO_EVENT_WIFI_AP_STADISCONNECTED) Log.println("[AP] Bir cihaz ayrildi");
    else if (event == ARDUINO_EVENT_WIFI_AP_STAIPASSIGNED) Log.println("[AP] Cihaza IP verildi");
  });
  Log.println("[AP] IP: " + WiFi.softAPIP().toString());
  startWebServer();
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

  String payload = "{\"code\":\"" + DEVICE_CODE + "\",\"secret\":\"" + DEVICE_SECRET + "\"}";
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
  // Yerel adres de gider: uygulama, ayni agdayken butona dogrudan ulasip ag ayarini degistirebilir.
  String payload = "{\"code\":\"" + DEVICE_CODE + "\",\"ip\":\"" + WiFi.localIP().toString()
                   + "\",\"secret\":\"" + DEVICE_SECRET + "\"}";
  String response;
  int httpCode = -1;
  for (int attempt = 0; attempt < 3 && httpCode != 200; attempt++) {
    httpCode = httpsRequest(HELLO_URL, payload.c_str(), response);
    Log.printf("[HELLO (%d)]: %s\n", httpCode, response.c_str());
    if (httpCode != 200) delay(2000);
  }
}

// Kurulum modundayken kayitli aga yeniden baglanmayi dener; hotspot acik kalir.
void retryWifi() {
  Log.println("[WIFI] Kayitli aga yeniden baglanma deneniyor...");
  WiFi.begin(savedSsid.c_str(), savedPass.c_str());
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && !wifiWrongPassword && millis() - start < 12000) {
    delay(250);
  }
  if (WiFi.status() != WL_CONNECTED) {
    WiFi.disconnect();
    Log.println(wifiWrongPassword ? "[WIFI] Sifre yanlis; yeni bilgi bekleniyor."
                                  : "[WIFI] Baglanilamadi; bir dakika sonra tekrar denenecek.");
    return;
  }
  Log.println("[BAGLANDI] IP: " + WiFi.localIP().toString());
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_STA);
  isConfigMode = false;
  startWebServer();
  blink(0, 40, 0, 2);
  sayHello();
}

bool waitForWifi(unsigned long ms) {
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && !wifiWrongPassword && millis() - start < ms) delay(250);
  return WiFi.status() == WL_CONNECTED;
}

// Uygulamadan gelen ag degisikligi: yeni agi dene; baglanirsa kaydet, baglanamazsa eski aga don.
// Boylece yanlis yazilan bir sifre butonu agdan dusurmez.
void applyWifiChange() {
  pendingWifiChange = false;
  Log.println("[WIFI] Ag degistiriliyor: " + pendingSsid);
  led(40, 25, 0);
  // HTTP yaniti telefona ulassin ve baglanti duzgun kapansin
  for (unsigned long t = millis(); millis() - t < 800;) { server.handleClient(); delay(10); }
  WiFi.disconnect();
  delay(300);
  wifiWrongPassword = false;
  WiFi.begin(pendingSsid.c_str(), pendingPass.c_str());
  if (waitForWifi(20000)) {
    preferences.begin("tb-cfg", false);
    preferences.putString("ssid", pendingSsid);
    preferences.putString("pass", pendingPass);
    preferences.end();
    savedSsid = pendingSsid;
    savedPass = pendingPass;
    hasSavedWifi = true;
    wifiChangeResult = "ok";
    Log.println("[WIFI] Yeni aga baglandi. IP: " + WiFi.localIP().toString());
    startWebServer();
    blink(0, 40, 0, 2);
    sayHello();
  } else {
    wifiChangeResult = wifiWrongPassword ? "wrong_password" : "failed";
    Log.println("[WIFI] Yeni aga baglanilamadi (" + wifiChangeResult + "); eski aga donuluyor: " + savedSsid);
    WiFi.disconnect();
    delay(300);
    wifiWrongPassword = false;
    WiFi.begin(savedSsid.c_str(), savedPass.c_str());
    bool back = waitForWifi(20000);
    wifiWrongPassword = false;
    Log.println(back ? "[WIFI] Eski aga donuldu. IP: " + WiFi.localIP().toString()
                     : String("[WIFI] Eski aga da baglanilamadi; otomatik denemeye devam."));
    startWebServer();
    blink(40, 0, 0, 4);
  }
  pendingPass = "";
  led(0, 0, 0);
}

void setup() {
  Serial.begin(115200);
  Serial0.begin(115200);
  pinMode(BUTTON_PIN, INPUT_PULLUP);
  led(0, 0, 0);
  delay(1500); // USB seri baglantisinin acilmasi icin

  DEVICE_CODE = getDeviceCode();
  WiFi.mode(WIFI_STA); // radyo acikken rastgele sayi ureteci gercek gurultu kullanir
  DEVICE_SECRET = loadOrCreateSecret();
  Log.println("\n\n>>> TELEFONUMU BUL ESP32 BASLADI <<<");
  Log.println(">>> CIHAZ KODU: " + DEVICE_CODE);

  preferences.begin("tb-cfg", true);
  String savedSSID = preferences.getString("ssid", "");
  String savedPass_ = preferences.getString("pass", "");
  preferences.end();

  hasSavedWifi = savedSSID != "";
  savedSsid = savedSSID;
  savedPass = savedPass_;

  if (savedSSID == "") {
    Log.println("[BILGI] Kayitli Wi-Fi yok. Kurulum moduna geciliyor.");
    startConfigPortal();
  } else {
    Log.println("Wi-Fi baglaniliyor: " + savedSSID);
    WiFi.mode(WIFI_STA);
    // Baglanamama sebebini logla: 201 = ag bulunamadi, 15/202/2 = sifre yanlis
    WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
      if (event == ARDUINO_EVENT_WIFI_STA_DISCONNECTED) {
        int reason = info.wifi_sta_disconnected.reason;
        Log.printf("\n[WIFI] Baglanti kesildi, sebep kodu: %d\n", reason);
        if (reason == 8) return; // 8 = baglantiyi kendimiz kestik, hata degil
        lastWifiFailReason = reason;
        // 15 / 204 = sifre el sikismasi basarisiz, 202 = kimlik dogrulama reddedildi
        if (reason == 15 || reason == 202 || reason == 204) wifiWrongPassword = true;
      }
    });
    WiFi.setAutoReconnect(true);
    WiFi.begin(savedSSID.c_str(), savedPass_.c_str());

    int timeout = 40; // 20 saniye bekle
    while (WiFi.status() != WL_CONNECTED && timeout > 0) {
      delay(500);
      Log.print(".");
      timeout--;
    }

    if (WiFi.status() == WL_CONNECTED) {
      Log.println("\n[BAGLANDI] IP: " + WiFi.localIP().toString());
      startWebServer();
      blink(0, 40, 0, 2);
      sayHello();
    } else {
      Log.printf("\n[BAGLANAMADI] Sebep kodu %d, sifre yanlis: %s. Kurulum moduna geciliyor...\n",
                 lastWifiFailReason, wifiWrongPassword ? "evet" : "hayir");
      lastWifiRetry = millis();
      blink(40, 0, 0, 6);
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
    // Kayitli ag varken kurulum modundaysak (modem kapaliydi, sinyal yoktu) dakikada bir
    // yeniden baslamadan tekrar dene. Sifre yanlissa denemenin anlami yok: yeni bilgi bekle.
    // Biri kurulum agina bagliyken (bilgi giriyor olabilir) de deneme.
    if (hasSavedWifi && !wifiWrongPassword && WiFi.softAPgetStationNum() == 0
        && millis() - lastWifiRetry > 60000) {
      lastWifiRetry = millis();
      retryWifi();
    }
    return;
  }

  server.handleClient();
  if (pendingWifiChange) applyWifiChange();

  // Yarim saatte bir sunucuya "buradayim" de; ev aginin genel IP'si degisirse
  // uygulamanin "yakindaki butonlari ara" ozelligi butonu bulmaya devam eder.
  static unsigned long lastHello = 0;
  if (millis() - lastHello > 30UL * 60UL * 1000UL && WiFi.status() == WL_CONNECTED) {
    lastHello = millis();
    sayHello();
  }

  // Buton kontrolü (Active LOW)
  if (digitalRead(BUTTON_PIN) == LOW) {
    if (!buttonActive) {
      buttonActive = true;
      buttonPressTime = millis();
    }

    unsigned long held = millis() - buttonPressTime;
    // 3. saniyeden sonra turuncu yanip sonerek "birakmazsan sifirlanacagim" uyarisi ver.
    if (held > RESET_WARN_MS && held <= RESET_HOLD_MS) {
      if ((held / 250) % 2) led(40, 20, 0); else led(0, 0, 0);
    }

    // 10 saniye basili tutulursa fabrika ayarina don: eslesmeyi ve Wi-Fi ayarini sil.
    if (held > RESET_HOLD_MS) {
      Log.println("\n[SIFIRLAMA] 10 saniye basildi. Eslesme ve Wi-Fi siliniyor...");
      led(40, 0, 0);
      // Once sunucudaki eslesmeyi sil (Wi-Fi hala bagliyken). Ulasilamazsa yine de devam et;
      // yeni sahibi eslestirdiginde eski eslesmenin uzerine yazilir.
      if (WiFi.status() == WL_CONNECTED) {
        String payload = "{\"code\":\"" + DEVICE_CODE + "\",\"secret\":\"" + DEVICE_SECRET + "\"}";
        String response;
        int code = -1;
        for (int attempt = 0; attempt < 3 && code != 200 && code != 403; attempt++) {
          code = httpsRequest(RESET_URL, payload.c_str(), response);
          Log.printf("[SIFIRLAMA] Sunucu (%d): %s\n", code, response.c_str());
        }
      }
      preferences.begin("tb-cfg", false);
      preferences.clear();
      preferences.end();
      hasSavedWifi = false;
      wifiWrongPassword = false;
      buttonActive = false;
      savedSsid = "";
      savedPass = "";
      startConfigPortal();
      // Dugme birakilana kadar bekle; yoksa birakma ani yeni bir basis sayilir.
      while (digitalRead(BUTTON_PIN) == LOW) delay(20);
      delay(200);
    }
  } else {
    if (buttonActive) {
      unsigned long duration = millis() - buttonPressTime;
      buttonActive = false;
      if (duration > RESET_WARN_MS) led(0, 0, 0); // uyari isigi yanarken birakildi: vazgecildi
      if (duration > 50 && duration < 3000) {
        triggerCall();
      }
    }
  }
}
