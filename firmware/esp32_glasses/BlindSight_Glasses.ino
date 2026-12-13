/* ============================================================
   BlindSight - GLASSES variant, MAIN ESP32 DevKit V1 (canonical
   firmware, v1.5.0-glasses)
   ------------------------------------------------------------
   Rev-2 wearable hardware: 3x VL53L0X time-of-flight sensors on
   the frame front (left / centre / right pods), ESP32-CAM with
   OV2640 on a 75 mm ribbon + ESP32 DevKit in the temple toolbox,
   PCM5102 DAC + speaker, tactile button on the toolbox lid,
   power bank over braided USB-C.

   This file is the cane firmware (firmware/esp32_main/
   BlindSight_Main_ESP32.ino, v1.5.0) with the SENSOR LAYER SWAPPED:
     cane    = 3x HC-SR04 ultrasonic (TRIG/ECHO pairs, 1k/2k dividers)
     glasses = 3x VL53L0X ToF on one I2C bus (SDA 21 / SCL 23),
               XSHUT 13/14/27 (module pull-ups on XSHUT + GPIO1;
               SDA/SCL pull-ups are a separate bus requirement), addresses
               0x30/0x31/0x32 assigned at boot (VL53L0X forgets
               its address on power cycle).
   Everything else - WiFiManager "BlindSight-Setup" captive portal,
   Preferences-persisted edge-server IP/port, /health probes,
   button hold = portal, background Wi-Fi reconnect, ESP-NOW camera
   receiver, WAV guards - is identical to the cane contract. See
   firmware/FIRMWARE_VARIANTS.md.

   ZERO-REFLASH EXHIBIT SETUP (same as cane v1.5): Wi-Fi and edge
   server are configured from a phone via the captive portal; hold
   the reflex button 3 s at any time to reopen it.

   Required libraries (Arduino IDE: Manage Libraries):
     - WiFiManager by tzapu (>= 2.0.17)
     - VL53L0X by Pololu
   PlatformIO installs both via platformio.ini lib_deps.

   Wiring chart / BOM / print spec:
     docs/hardware/GLASSES_V1_PIN_CHART.md
     docs/hardware/GLASSES_V1_BOM.md
     docs/hardware/GLASSES_V1_PRINT_AND_ASSEMBLY.md
   ============================================================ */

#include <Arduino.h>
#include <WiFi.h>
#include <WiFiManager.h>   // tzapu/WiFiManager — captive configuration portal
#include <Preferences.h>   // ESP32 non-volatile storage for server_ip / server_port
#include <esp_now.h>
#include <HTTPClient.h>
#include <LittleFS.h>
#include <Wire.h>
#include <VL53L0X.h>
#include <BLEDevice.h>     // BLE bridge: provisioning + reflex events, no Wi-Fi needed
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <driver/i2s.h>

#define BLINDSIGHT_FIRMWARE_VERSION "1.5.0-glasses"

// ##############################################################
// Hardware pairing MAC (the ESP32-CAM in the toolbox). Wi-Fi and
// edge-server IP are configured at runtime via the portal, NOT here.
// Paste the CAM MAC printed by the camera sketch.
// ##############################################################
#if __has_include("secrets.h")
#include "secrets.h"
#endif
#ifndef BLINDSIGHT_CAMERA_MAC
#define BLINDSIGHT_CAMERA_MAC {0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF}
#endif
uint8_t CAMERA_MAC[6] = BLINDSIGHT_CAMERA_MAC;

// --- GLASSES sensor layer (the ONLY hardware difference) -------
#define I2C_SDA 21
#define I2C_SCL 23
#define XSHUT_L 13
#define XSHUT_C 14
#define XSHUT_R 27
#define ADDR_L 0x30
#define ADDR_C 0x31
#define ADDR_R 0x32

#define BUTTON 32
#define I2S_BCK 26
#define I2S_WS  25
#define I2S_DIN 22

constexpr uint32_t CLIP_SAMPLE_RATE = 22050;
constexpr uint32_t WIFI_CONNECT_TIMEOUT_MS = 8000;    // fast saved-Wi-Fi attempt
constexpr uint32_t SERVER_PROBE_TIMEOUT_MS = 2000;    // per /health probe
constexpr int      SERVER_PROBE_RETRIES = 3;          // ~6-8 s total
constexpr uint32_t PORTAL_TIMEOUT_S = 180;            // portal auto-closes after 3 min
constexpr uint32_t BUTTON_HOLD_PORTAL_MS = 3000;      // hold reflex button 3 s -> portal
constexpr uint32_t WIFI_RETRY_INTERVAL_MS = 30000;    // background reconnect cadence
constexpr int HTTP_TIMEOUT_MS = 60000;
constexpr uint32_t FRAME_STALL_TIMEOUT_MS = 3000;
constexpr uint32_t TOF_BUDGET_US = 33000;             // ~30 ranges/s per sensor
constexpr uint16_t TOF_TIMEOUT_MS = 500;
constexpr uint32_t I2C_RUN_CLOCK_HZ = 400000;       // normal ranging clock
constexpr uint32_t I2C_INIT_CLOCK_HZ = 100000;      // robust boot/fallback clock
constexpr uint16_t I2C_WIRE_TIMEOUT_MS = 50;        // do not hang on a stuck bus
constexpr uint16_t MAGIC = 0xB517;
constexpr size_t   CHUNK = 220;
constexpr size_t   MAX_JPEG = 66000;

// ---------------- Persistent edge-server configuration ----------------
Preferences prefs;
char serverIp[16] = "192.168.1.100";   // default; overridden by NVS / portal
uint16_t serverPort = 5000;
char serverPortBuf[6] = "5000";

WiFiManager wm;
WiFiManagerParameter serverIpParam("server_ip", "Edge Server IP (e.g. 192.168.1.100)", serverIp, 15);
WiFiManagerParameter serverPortParam("server_port", "Edge Server Port (e.g. 5000)", serverPortBuf, 5);

String baseUrl() {
  return String("http://") + serverIp + ":" + String(serverPort);
}

void loadServerConfig() {
  prefs.begin("blindsight", true);  // read-only
  String ip = prefs.getString("server_ip", "192.168.1.100");
  uint16_t port = prefs.getUShort("server_port", 5000);
  prefs.end();
  ip.trim();
  IPAddress parsed;
  if (ip.length() > 0 && parsed.fromString(ip)) {
    ip.toCharArray(serverIp, sizeof(serverIp));
  }
  if (port >= 1 && port <= 65535) serverPort = port;
  snprintf(serverPortBuf, sizeof(serverPortBuf), "%u", serverPort);
  serverIpParam.setValue(serverIp, 15);
  serverPortParam.setValue(serverPortBuf, 5);
}

void saveParamsCallback() {
  // Called by WiFiManager when the user submits the portal form.
  const char *ip = serverIpParam.getValue();
  const char *portStr = serverPortParam.getValue();
  IPAddress parsed;
  String ipStr = String(ip ? ip : "");
  ipStr.trim();
  int port = atoi(portStr ? portStr : "5000");
  if (ipStr.length() == 0 || !parsed.fromString(ipStr)) {
    Serial.println("[portal] Invalid server IP; keeping previous value.");
  } else {
    ipStr.toCharArray(serverIp, sizeof(serverIp));
  }
  if (port >= 1 && port <= 65535) serverPort = (uint16_t)port;
  snprintf(serverPortBuf, sizeof(serverPortBuf), "%u", serverPort);

  prefs.begin("blindsight", false);
  prefs.putString("server_ip", serverIp);
  prefs.putUShort("server_port", serverPort);
  prefs.end();
  Serial.printf("[portal] Saved edge server %s:%u\n", serverIp, serverPort);
}

bool connectSavedWiFiFast() {
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);  // ESP-NOW drops frames badly with modem sleep on
  WiFi.begin();          // use credentials stored in NVS by WiFiManager / ESP core
  Serial.print("Connecting to saved Wi-Fi");
  uint32_t started = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - started < WIFI_CONNECT_TIMEOUT_MS) {
    delay(150);
    Serial.print('.');
  }
  Serial.println();
  return WiFi.status() == WL_CONNECTED;
}

bool edgeServerReachable() {
  for (int attempt = 0; attempt < SERVER_PROBE_RETRIES; attempt++) {
    HTTPClient http;
    http.setConnectTimeout(SERVER_PROBE_TIMEOUT_MS);
    http.setTimeout(SERVER_PROBE_TIMEOUT_MS);
    http.begin(baseUrl() + "/health");
    int code = http.GET();
    http.end();
    if (code == 200) {
      Serial.printf("[net] Edge server OK at %s (HTTP %d)\n", baseUrl().c_str(), code);
      return true;
    }
    Serial.printf("[net] Edge server probe %d/%d failed (HTTP %d)\n",
                  attempt + 1, SERVER_PROBE_RETRIES, code);
    delay(300);
  }
  return false;
}

void startConfigPortal() {
  Serial.println();
  Serial.println("=====================================================");
  Serial.println("  BlindSight-Setup captive portal");
  Serial.println("  1. On your phone, join Wi-Fi network: BlindSight-Setup");
  Serial.println("  2. Open http://192.168.4.1 if the page does not pop up");
  Serial.println("  3. Pick the venue Wi-Fi and enter the Edge Server IP");
  Serial.println("     shown in the edge server terminal, plus its port.");
  Serial.println("=====================================================");
  wm.setConfigPortalTimeout(PORTAL_TIMEOUT_S);
  bool connected = wm.startConfigPortal("BlindSight-Setup");
  if (connected) {
    Serial.println("[portal] Configuration saved. Restarting to apply...");
    delay(500);
    ESP.restart();
  }
  Serial.println("[portal] Timed out. Continuing with offline reflex fallback.");
}

// ---------------- BLE bridge (glasses-only, additive) ----------------
// Why this exists (field complaint, rev-2): the captive portal forces the
// PHONE onto the ESP32's own access point, which kills the phone's mobile
// data / venue Wi-Fi while configuring - "the network doesn't come and
// nothing works". The BLE bridge fixes that twice over:
//   1. PROVISIONING: the phone app writes {"ssid":..,"pass":..,"ip":..,"port":..}
//      to the RX characteristic while the phone stays on its own network.
//      Saved to Preferences, then restart. The portal remains as the
//      no-app fallback.
//   2. REFLEX EVENTS: every reflex decision is notified on TX, so the phone
//      can play the matching clip / speak it through the user's own
//      earphones - audio from the phone, over Bluetooth, with no Wi-Fi at
//      all. The on-glasses speaker still plays too (safety redundancy).
// Standard Nordic UART Service UUIDs so any nRF/BLE serial app can debug it.
#define BLE_SERVICE_UUID "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
#define BLE_RX_UUID      "6e400002-b5a3-f393-e0a9-e50e24dcca9e"  // phone -> glasses
#define BLE_TX_UUID      "6e400003-b5a3-f393-e0a9-e50e24dcca9e"  // glasses -> phone

BLEServer *bleServer = nullptr;
BLECharacteristic *bleTx = nullptr;
bool bleReady = false;
bool bleConnected = false;

// This ESP32 core's BLECharacteristic has no getSubscribedCount(); connection
// state from the server callbacks is the supported proxy (a notify to a
// connected-but-not-subscribed client is simply dropped by the stack).
bool bleSubscribed() { return bleReady && bleConnected && bleTx != nullptr; }

class BleServerCb : public BLEServerCallbacks {
  void onConnect(BLEServer *) override {
    bleConnected = true;
    Serial.println("[ble] phone connected");
  }
  void onDisconnect(BLEServer *s) override {
    bleConnected = false;
    Serial.println("[ble] phone disconnected; restarting advertising");
    s->startAdvertising();
  }
};

// The phone chunks the provisioning JSON down to the negotiated ATT payload
// (as little as 20 bytes), and the ESP32 BLE stack can hand a long write to the
// sketch in pieces. Accumulate until the closing brace arrives, so a small MTU
// can never silently truncate a Wi-Fi password or an IP address.
String bleRxBuf;
uint32_t bleRxLastMs = 0;

class BleRxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    String chunk = String(c->getValue().c_str());
    uint32_t now = millis();
    if (bleRxBuf.length() && now - bleRxLastMs > 3000) {
      Serial.println("[ble] dropping a stale partial setup message");
      bleRxBuf = "";
    }
    bleRxLastMs = now;
    bleRxBuf += chunk;
    if (bleRxBuf.length() > 400) {
      Serial.println("[ble] setup message too long; discarded");
      bleRxBuf = "";
      return;
    }
    if (!bleRxBuf.endsWith("}")) return;  // wait for the remaining chunks
    String msg = bleRxBuf;
    bleRxBuf = "";
    Serial.printf("[ble] rx: %s\n", msg.c_str());
    // Tiny hand-rolled JSON pull (no ArduinoJson dependency): we accept
    // {"ssid":"..","pass":"..","ip":"..","port":1234} and ignore the rest.
    auto pull = [&msg](const char *key, char *dst, size_t dstLen) {
      String k = String("\"") + key + "\":\"";
      int s = msg.indexOf(k);
      if (s < 0) return false;
      s += k.length();
      int e = msg.indexOf('"', s);
      if (e <= s) return false;
      msg.substring(s, e).toCharArray(dst, dstLen);
      return true;
    };
    char ssid[33] = {0}, pass[65] = {0}, ip[16] = {0};
    bool haveSsid = pull("ssid", ssid, sizeof(ssid));
    pull("pass", pass, sizeof(pass));
    bool haveIp = pull("ip", ip, sizeof(ip));
    int port = 0;
    int pk = msg.indexOf("\"port\":");
    if (pk >= 0) port = msg.substring(pk + 7).toInt();
    if (!haveSsid && !haveIp) {
      Serial.println("[ble] message had no ssid/ip; ignored");
      return;
    }
    prefs.begin("blindsight", false);
    if (haveSsid) {
      // ESP core persists WiFi.begin() credentials into NVS, which is where
      // WiFiManager's saved-network fast path reads them from - so the BLE
      // path and the portal path agree by construction.
      WiFi.begin(ssid, pass);
      Serial.printf("[ble] Wi-Fi credential saved for %s\n", ssid);
    }
    if (haveIp) {
      IPAddress parsed;
      if (parsed.fromString(ip)) {
        prefs.putString("server_ip", ip);
        if (port >= 1 && port <= 65535) prefs.putUShort("server_port", (uint16_t)port);
        Serial.printf("[ble] edge server saved %s:%d\n", ip, port);
      } else {
        Serial.println("[ble] bad ip in message; ignored");
      }
    }
    prefs.end();
    if (bleSubscribed()) {
      bleTx->setValue("saved");
      bleTx->notify();
    }
    delay(300);
    ESP.restart();  // clean boot applies everything (same as portal save)
  }
};

void initBLE() {
  BLEDevice::init("BlindSight-Glasses");
  bleServer = BLEDevice::createServer();
  if (!bleServer) { Serial.println("[ble] server init failed; continuing without BLE"); return; }
  bleServer->setCallbacks(new BleServerCb());
  BLEService *svc = bleServer->createService(BLE_SERVICE_UUID);
  bleTx = svc->createCharacteristic(BLE_TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  bleTx->addDescriptor(new BLE2902());
  BLECharacteristic *rx = svc->createCharacteristic(BLE_RX_UUID, BLECharacteristic::PROPERTY_WRITE);
  rx->setCallbacks(new BleRxCallbacks());
  svc->start();
  BLEAdvertising *adv = bleServer->getAdvertising();
  adv->addServiceUUID(BLE_SERVICE_UUID);
  adv->start();
  bleReady = true;
  Serial.println("[ble] advertising as BlindSight-Glasses");
}

// Notify one JSON event to the phone, if anyone is subscribed. Never blocks
// the reflex path: BLE failures are logged and dropped.
void sendBleEvent(const String &json) {
  if (!bleReady || !bleSubscribed()) return;
  bleTx->setValue(json.c_str());
  bleTx->notify();
}

// ---------------- VL53L0X trio (glasses sensor layer) ----------------
VL53L0X tof[3];
bool tofOk[3] = {false, false, false};
const int xshutPin[3] = {XSHUT_L, XSHUT_C, XSHUT_R};
const uint8_t tofAddr[3] = {ADDR_L, ADDR_C, ADDR_R};
const char *tofName[3] = {"LEFT", "CENTRE", "RIGHT"};

uint8_t i2cPing(uint8_t address) {
  Wire.beginTransmission(address);
  return Wire.endTransmission();
}

const char *i2cErrorText(uint8_t error) {
  // Arduino's standard endTransmission() codes, also used by the pinned
  // Arduino-ESP32 2.0.17 core. Do not use core-specific error helpers here.
  switch (error) {
    case 0: return "ACK";
    case 1: return "data too long";
    case 2: return "address NACK";
    case 3: return "data NACK";
    case 4: return "other bus error";
    case 5: return "timeout";
    default: return "unknown error";
  }
}

void holdAllToFInReset() {
  for (int i = 0; i < 3; i++) {
    // Set the low output level first, then enable the driver. This avoids a
    // high glitch while all three onboard XSHUT pull-ups are trying to wake
    // their sensors at the factory address 0x29.
    digitalWrite(xshutPin[i], LOW);
    pinMode(xshutPin[i], OUTPUT);
  }
  delay(150);
}

void warnIfI2cBusIsHeldLow() {
  // This is a wiring warning, not proof of pull-ups: a floating input can read
  // either level. A LOW line with all three sensors held in reset is actionable.
  pinMode(I2C_SDA, INPUT);
  pinMode(I2C_SCL, INPUT);
  delayMicroseconds(20);
  bool sdaHigh = digitalRead(I2C_SDA);
  bool sclHigh = digitalRead(I2C_SCL);
  if (!sdaHigh || !sclHigh) {
    Serial.printf(
        "I2C BUS WARNING: SDA=%s SCL=%s before init. Check the separate "
        "SDA/SCL pull-ups, shorts and common ground; XSHUT/GPIO1 pull-ups "
        "do not bias SDA/SCL.\n",
        sdaHigh ? "HIGH" : "LOW", sclHigh ? "HIGH" : "LOW");
  }
}

void initToF() {
  // All three XSHUT lines must be low before any I2C traffic. Otherwise the
  // onboard pull-ups can wake every sensor at 0x29 while the ESP32 is booting.
  holdAllToFInReset();
  warnIfI2cBusIsHeldLow();

  Wire.begin(I2C_SDA, I2C_SCL);
  Wire.setTimeOut(I2C_WIRE_TIMEOUT_MS);
  Wire.setClock(I2C_INIT_CLOCK_HZ);  // address assignment is more tolerant here

  for (int i = 0; i < 3; i++) {
    digitalWrite(xshutPin[i], HIGH);
    delay(10);  // boot window for the chip to come up at 0x29

    uint8_t ping = i2cPing(0x29);
    if (ping != 0) {
      Serial.printf(
          "VL53L0X %s: no answer at 0x29 (%s, error %u). Check XSHUT, "
          "power, SDA/SCL wiring and the separate SDA/SCL pull-ups.\n",
          tofName[i], i2cErrorText(ping), ping);
      // A sensor left awake at 0x29 collides with the next one we wake.
      digitalWrite(xshutPin[i], LOW);
      continue;
    }

    if (!tof[i].init()) {
      Serial.printf(
          "VL53L0X %s: ACK at 0x29 but init failed (wrong device, "
          "intermittent bus, or power/reset problem).\n", tofName[i]);
      digitalWrite(xshutPin[i], LOW);
      continue;
    }

    tof[i].setAddress(tofAddr[i]);
    ping = i2cPing(tofAddr[i]);
    if (ping != 0) {
      Serial.printf(
          "VL53L0X %s: address 0x%02X did not ACK after assignment "
          "(%s, error %u).\n",
          tofName[i], tofAddr[i], i2cErrorText(ping), ping);
      digitalWrite(xshutPin[i], LOW);
      continue;
    }

    tof[i].setTimeout(TOF_TIMEOUT_MS);
    tof[i].setMeasurementTimingBudget(TOF_BUDGET_US);
    tof[i].startContinuous();
    tofOk[i] = true;
    Serial.printf("VL53L0X %s: online at 0x%02X\n", tofName[i], tofAddr[i]);
  }

  // Ranging runs at 400 kHz when every assigned sensor ACKs. If the wiring
  // cannot support it, fall back to 100 kHz instead of silently losing sensors.
  int online = 0;
  for (int i = 0; i < 3; i++) if (tofOk[i]) online++;
  if (online > 0) {
    Wire.setClock(I2C_RUN_CLOCK_HZ);
    bool runClockOk = true;
    for (int i = 0; i < 3; i++) {
      if (tofOk[i] && i2cPing(tofAddr[i]) != 0) runClockOk = false;
    }
    if (!runClockOk) {
      Wire.setClock(I2C_INIT_CLOCK_HZ);
      Serial.println("I2C: 400 kHz check failed; retrying at 100 kHz");
      for (int i = 0; i < 3; i++) {
        if (!tofOk[i]) continue;
        uint8_t ping = i2cPing(tofAddr[i]);
        if (ping != 0) {
          Serial.printf("VL53L0X %s: still offline at 100 kHz "
                        "(%s, error %u)\n",
                        tofName[i], i2cErrorText(ping), ping);
          digitalWrite(xshutPin[i], LOW);
          tofOk[i] = false;
        }
      }
    } else {
      Serial.println("I2C: 400 kHz, all assigned sensors ACK");
    }
  } else {
    Wire.setClock(I2C_INIT_CLOCK_HZ);
  }

  int dead = 0;
  for (int i = 0; i < 3; i++) if (!tofOk[i]) dead++;
  if (dead) Serial.printf("DEGRADED: %d of 3 range sensors offline at boot\n", dead);
  sendBleEvent(String("{\"t\":\"sensors\",\"online\":") + (3 - dead) + ",\"dead\":" + dead + "}");
}

// Range in cm. 999 = nothing detectable in this sensor's cone (timeout or
// out-of-bounds status), matching the cane firmware's no-echo convention.
float readCm(int i) {
  if (!tofOk[i]) return 999;
  uint16_t mm = tof[i].readRangeContinuousMillimeters();
  // Pololu library exposes validity via the timeout flag (it also clears it).
  // A timed-out ranging = nothing detectable in the cone = 999, same as the
  // cane's no-echo convention.
  if (tof[i].timeoutOccurred()) return 999;
  return mm / 10.0f;
}

// ---------------- ESP-NOW camera frame receiver ----------------
struct __attribute__((packed)) ImagePacket {
  uint16_t magic, imageId, index, count, bytes, checksum;
  uint8_t data[CHUNK];
};

// Heap-allocated on purpose: 66 KB of STATIC DRAM plus the BLE stack
// overflowed dram0_0_seg at link time. If the allocation ever fails we
// disable the camera path loudly and keep the reflex alive.
uint8_t *imageBuf = nullptr;
bool frameBufOk = false;
bool received[300];
volatile bool imageReady = false;
bool acceptingFrame = true;
uint16_t activeId = 0, expectedCount = 0, receivedCount = 0;
size_t imageLen = 0;
uint32_t lastPacketAt = 0;

uint16_t sum16(const uint8_t *d, size_t n) {
  uint32_t s = 0; for (size_t i = 0; i < n; i++) s += d[i]; return s & 0xffff;
}

bool isCamera(const uint8_t *mac) { return mac && memcmp(mac, CAMERA_MAC, 6) == 0; }

void handlePacket(const uint8_t *srcMac, const uint8_t *data, int len) {
  if (!acceptingFrame || !frameBufOk || !isCamera(srcMac)) return;
  if (len != (int)sizeof(ImagePacket)) return;
  const ImagePacket *p = (const ImagePacket *)data;
  if (p->magic != MAGIC || p->count == 0 || p->count > 300 ||
      p->index >= p->count || p->bytes > CHUNK ||
      p->checksum != sum16(p->data, p->bytes)) return;

  if (p->imageId != activeId) {
    activeId = p->imageId; expectedCount = p->count;
    receivedCount = 0; imageLen = 0; memset(received, 0, sizeof(received));
  }
  size_t off = p->index * CHUNK;
  if (off + p->bytes > MAX_JPEG || p->count != expectedCount) return;
  if (!received[p->index]) {
    memcpy(imageBuf + off, p->data, p->bytes);
    received[p->index] = true; receivedCount++;
    if (p->index == p->count - 1) imageLen = off + p->bytes;
  }
  lastPacketAt = millis();
  if (receivedCount == expectedCount && imageLen > 0) imageReady = true;
}

// Works on BOTH ESP32 core 2.x and 3.x (the callback signature changed).
#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
void onData(const esp_now_recv_info_t *info, const uint8_t *data, int len) {
  handlePacket(info->src_addr, data, len);
}
#else
void onData(const uint8_t *mac, const uint8_t *data, int len) {
  handlePacket(mac, data, len);
}
#endif

// ---------------- Audio ----------------
void initI2S() {
  i2s_config_t cfg = {
    .mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_TX),
    .sample_rate = CLIP_SAMPLE_RATE,
    .bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT,
    .channel_format = I2S_CHANNEL_FMT_RIGHT_LEFT,
    .communication_format = I2S_COMM_FORMAT_STAND_I2S,
    .intr_alloc_flags = 0,
    .dma_buf_count = 8,
    .dma_buf_len = 256,
    .use_apll = false,
    .tx_desc_auto_clear = true,
    .fixed_mclk = 0
  };
  i2s_pin_config_t pins = {
    .bck_io_num = I2S_BCK,
    .ws_io_num = I2S_WS,
    .data_out_num = I2S_DIN,
    .data_in_num = I2S_PIN_NO_CHANGE
  };
  if (i2s_driver_install(I2S_NUM_0, &cfg, 0, nullptr) != ESP_OK) {
    Serial.println("I2S driver install failed");
  }
  i2s_set_pin(I2S_NUM_0, &pins);
}

void playWavStream(HTTPClient &http) {
  WiFiClient *s = http.getStreamPtr();
  uint8_t h[44];
  if (s->readBytes(h, 44) != 44 || memcmp(h, "RIFF", 4) || memcmp(h + 8, "WAVE", 4)) {
    Serial.println("Bad WAV header"); return;
  }
  uint32_t rate; uint16_t bits, channels;
  memcpy(&rate, h + 24, 4);
  memcpy(&bits, h + 34, 2);
  memcpy(&channels, h + 22, 2);
  if (bits != 16) { Serial.println("Need 16-bit WAV"); return; }
  if (channels < 1) channels = 1;
  if (channels > 2) channels = 2;
  i2s_set_sample_rates(I2S_NUM_0, rate);
  uint8_t in[512]; int16_t out[512];
  while (http.connected() || s->available()) {
    int n = s->readBytes(in, sizeof(in));
    if (n <= 0) break;
    int samples = n / 2, outn = 0;
    for (int i = 0; i < samples; i += channels) {
      int16_t v; memcpy(&v, in + i * 2, 2);
      if (outn + 2 > (int)(sizeof(out) / sizeof(out[0]))) break;
      out[outn++] = v; out[outn++] = v;
    }
    size_t done; i2s_write(I2S_NUM_0, out, outn * 2, &done, portMAX_DELAY);
  }
  i2s_set_sample_rates(I2S_NUM_0, CLIP_SAMPLE_RATE);
}

void playFile(const char *path) {
  File f = LittleFS.open(path, "r");
  if (!f) {
    // Silence with no reason is indistinguishable from a dead amplifier or a
    // filesystem that was never uploaded. Say which, on the serial console.
    Serial.printf("DEGRADED: voice clip missing from LittleFS: %s\n", path);
    return;
  }
  uint8_t h[44];
  if (f.read(h, 44) != 44) {
    Serial.printf("DEGRADED: voice clip has no usable WAV header: %s\n", path);
    f.close();
    return;
  }
  i2s_set_sample_rates(I2S_NUM_0, CLIP_SAMPLE_RATE);
  uint8_t b[512];
  while (f.available()) {
    int n = f.read(b, sizeof(b));
    if (n <= 0) break;
    size_t w; i2s_write(I2S_NUM_0, b, n, &w, portMAX_DELAY);
  }
  f.close();
}

// ---------------- ToF reflex (glasses) ----------------
// Same audited bands as the cane: <25 stop, 25-45 steer, 45-100 careful,
// >=100 clear. Fail-loud: dead sensors read 999 (advise from the rest);
// ALL dead never claims clear.
const char *quickRule() {
  float l = readCm(0);
  float c = readCm(1);
  float r = readCm(2);
  Serial.printf("L=%.0f C=%.0f R=%.0f cm\n", l, c, r);
  int dead = 0;
  for (int i = 0; i < 3; i++) if (!tofOk[i]) dead++;
  if (dead == 3) {
    Serial.println("DEGRADED: all three VL53L0X offline - refusing to claim clear");
    return "Sensors offline. Proceed carefully.";
  }
  if (dead) Serial.printf("DEGRADED: %d sensor(s) offline, advising from the rest\n", dead);
  if (c < 25) return "Obstacle critical. Stop.";
  if (c < 45) return l > r ? "Obstacle ahead. Move left." : "Obstacle ahead. Move right.";
  if (l < 45) return "Obstacle on left. Move right.";
  if (r < 45) return "Obstacle on right. Move left.";
  if (c < 100) return "Object ahead. Proceed carefully.";
  return "Path clear.";
}

void triggerReflex() {
  const char *rule = quickRule();
  Serial.println(rule);
  // Phone-side audio path: the app plays the matching clip / speaks the rule
  // through the user's own earphones. Local speaker still plays (redundancy).
  sendBleEvent(String("{\"t\":\"reflex\",\"rule\":\"") + rule + "\"}");
  if (strstr(rule, "Stop"))                 playFile("/stop.wav");
  else if (strstr(rule, "Move left"))       playFile("/left.wav");
  else if (strstr(rule, "Move right"))      playFile("/right.wav");
  else if (strstr(rule, "carefully"))       playFile("/careful.wav");
  else                                      playFile("/clear.wav");
}

// ---------------- Edge upload ----------------
String audioPathFromReply(const String &reply) {
  const char *key = "\"audio_url\":\"";
  int start = reply.indexOf(key);
  if (start < 0) return String();
  start += strlen(key);
  int end = reply.indexOf('"', start);
  return end > start ? reply.substring(start, end) : String();
}

void uploadAndPlay() {
  acceptingFrame = false;
  Serial.printf("Uploading %u bytes to %s\n", (unsigned)imageLen, baseUrl().c_str());
  playFile("/analysing.wav");

  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);
  http.begin(baseUrl() + "/analyse");
  String boundary = "BlindSightBoundary";
  http.addHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
  String pre = "--" + boundary +
    "\r\nContent-Disposition: form-data; name=\"image\"; filename=\"image.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n";
  String post = "\r\n--" + boundary + "--\r\n";
  size_t total = pre.length() + imageLen + post.length();
  uint8_t *body = (uint8_t *)malloc(total);
  if (!body) { Serial.println("Out of memory building multipart body"); http.end(); acceptingFrame = true; return; }
  memcpy(body, pre.c_str(), pre.length());
  memcpy(body + pre.length(), imageBuf, imageLen);
  memcpy(body + pre.length() + imageLen, post.c_str(), post.length());
  int code = http.POST(body, total);
  free(body);
  String reply = http.getString();
  http.end();
  Serial.printf("AI %d: %s\n", code, reply.c_str());

  String audioPath = (code == 200) ? audioPathFromReply(reply) : String();
  if (!audioPath.length()) {
    // The vision tier did not answer: network down, server error, or an honest
    // success=false. The old code stayed silent after "analysing", which left
    // the user guessing whether anything happened. Unknown is never announced
    // as clear, so fall back to the cautious clip.
    Serial.printf("DEGRADED: no audio clip from the edge server (http %d)\n", code);
    playFile("/careful.wav");
  } else {
    HTTPClient audio;
    audio.setTimeout(HTTP_TIMEOUT_MS);
    audio.begin(baseUrl() + audioPath);
    int got = audio.GET();
    if (got == 200) {
      playWavStream(audio);
    } else {
      Serial.printf("DEGRADED: could not fetch %s (http %d)\n", audioPath.c_str(), got);
      playFile("/careful.wav");
    }
    audio.end();
  }
  acceptingFrame = true;
}

// ---------------- Setup / loop ----------------
void setup() {
  Serial.begin(115200);
  pinMode(BUTTON, INPUT_PULLUP);
  initToF();
  LittleFS.begin(true);
  initI2S();

  Serial.println();
  Serial.printf("BlindSight GLASSES firmware v%s\n", BLINDSIGHT_FIRMWARE_VERSION);
  Serial.println("=====================================");
  Serial.printf("  MAIN MAC: %s\n", WiFi.macAddress().c_str());
  Serial.println("  ^^ COPY THIS INTO THE CAMERA SKETCH");
  Serial.println("=====================================");

  loadServerConfig();
  wm.addParameter(&serverIpParam);
  wm.addParameter(&serverPortParam);
  wm.setSaveParamsCallback(saveParamsCallback);
  wm.setConfigPortalTimeout(PORTAL_TIMEOUT_S);
  wm.setConnectTimeout(WIFI_CONNECT_TIMEOUT_MS / 1000);
  wm.setConnectRetries(2);

  // Manual portal: hold the reflex button for 3+ seconds during boot.
  bool forcePortal = false;
  if (digitalRead(BUTTON) == LOW) {
    uint32_t holdStart = millis();
    while (digitalRead(BUTTON) == LOW && millis() - holdStart < BUTTON_HOLD_PORTAL_MS) delay(20);
    forcePortal = (digitalRead(BUTTON) == LOW);
  }

  if (forcePortal) {
    Serial.println("[boot] Button held 3 s — opening setup portal.");
    startConfigPortal();
  } else {
    bool wifiOk = connectSavedWiFiFast();
    bool serverOk = wifiOk && edgeServerReachable();
    if (!wifiOk || !serverOk) {
      Serial.println(wifiOk ? "[boot] Edge server unreachable." : "[boot] Saved Wi-Fi unavailable.");
      startConfigPortal();
    }
  }

  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("Wi-Fi channel: %d\n", WiFi.channel());
    Serial.printf("Edge server: %s\n", baseUrl().c_str());
    Serial.printf("ESP IP: %s\n", WiFi.localIP().toString().c_str());
  } else {
    Serial.println("Wi-Fi not connected. Local ToF reflex fallback remains available.");
  }

  imageBuf = (uint8_t *)malloc(MAX_JPEG);
  frameBufOk = (imageBuf != nullptr);
  if (!frameBufOk) {
    Serial.println("DEGRADED: no RAM for the frame buffer; camera path disabled, reflex stays alive");
  }

  initBLE();

  if (esp_now_init() != ESP_OK) { Serial.println("ESP-NOW init failed"); return; }
  esp_now_register_recv_cb(onData);
  Serial.println("Ready. Short-press the button to test sensors; hold 3 s for setup portal.");
}

void loop() {
  // --- Button: short press = reflex, hold >= 3 s = setup portal ---
  static bool buttonWasDown = false;
  static bool portalFired = false;
  static uint32_t buttonDownAt = 0;
  bool down = (digitalRead(BUTTON) == LOW);
  if (down && !buttonWasDown) { buttonDownAt = millis(); portalFired = false; }
  if (down && !portalFired && millis() - buttonDownAt >= BUTTON_HOLD_PORTAL_MS) {
    portalFired = true;
    Serial.println("[button] Hold detected — opening setup portal.");
    startConfigPortal();  // restarts on save; otherwise returns after timeout
  }
  if (!down && buttonWasDown && !portalFired) {
    uint32_t held = millis() - buttonDownAt;
    if (held > 30 && held < BUTTON_HOLD_PORTAL_MS) triggerReflex();
  }
  buttonWasDown = down;

  // --- Background Wi-Fi reconnect (does not block the reflex path) ---
  static uint32_t lastWifiRetry = 0;
  if (WiFi.status() != WL_CONNECTED && millis() - lastWifiRetry > WIFI_RETRY_INTERVAL_MS) {
    lastWifiRetry = millis();
    Serial.println("[net] Wi-Fi dropped; attempting reconnect...");
    WiFi.begin();
  }

  if (expectedCount && !imageReady && millis() - lastPacketAt > FRAME_STALL_TIMEOUT_MS) {
    Serial.println("Abandoning stalled frame");
    expectedCount = receivedCount = imageLen = 0;
    memset(received, 0, sizeof(received));
  }
  if (imageReady) { imageReady = false; uploadAndPlay(); }
}
