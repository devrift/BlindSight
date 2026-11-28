// BlindSight - GLASSES variant, MAIN ESP32 DevKit V1 (PlatformIO entry point)
//
// Rev-2 wearable hardware: 3x VL53L0X time-of-flight sensors (left / centre /
// right on the frame front), ESP32-CAM with OV2640 on a 75 mm ribbon in the
// temple toolbox, PCM5102 I2S DAC + speaker, tactile button on the toolbox,
// power bank over braided USB-C.
//
// SENSOR LAYER ONLY differs from firmware/esp32_main/src/main.cpp:
//   cane    = 3x HC-SR04 ultrasonic (TRIG/ECHO GPIO pairs, 1k/2k dividers)
//   glasses = 3x VL53L0X on one I2C bus (SDA GPIO21 / SCL GPIO23),
//             XSHUT on GPIO 13/14/27 with 10k pulldowns, addresses 0x30-0x32
//             assigned at boot (VL53L0X does NOT retain its address).
// Every other behaviour is the cane contract, unchanged - see
// firmware/FIRMWARE_VARIANTS.md ("Behaviours that must match across all
// copies"): bounded Wi-Fi wait, ESP-NOW version guard + sender MAC filter,
// /analyse audio_url parsing, >=60 s HTTP timeouts, stalled-frame recovery,
// WAV channels guard, memcpy header reads, clip rate re-assert, no dead Stop
// branch, WiFi.setSleep(false).
//
// Fail-loud sensor rules (glasses):
//   - a VL53L0X that fails init or times out on a read reports 999 cm
//     (= "nothing in its cone"), same as the cane's no-echo case;
//   - if ALL THREE sensors are dead the reflex never claims "Path clear":
//     it says "Sensors offline. Proceed carefully." and logs DEGRADED.

#include <Arduino.h>
#include <WiFi.h>
#include <esp_now.h>
#include <HTTPClient.h>
#include <LittleFS.h>
#include <Wire.h>
#include <VL53L0X.h>
#include <driver/i2s.h>

#if __has_include("secrets.h")
#include "secrets.h"
#else
#error "Copy include/secrets.example.h to include/secrets.h and configure the device."
#endif

const char *WIFI_SSID = BLINDSIGHT_WIFI_SSID;
const char *WIFI_PASSWORD = BLINDSIGHT_WIFI_PASSWORD;
const String PI_BASE_URL = String("http://") + BLINDSIGHT_PI_HOST + ":" + BLINDSIGHT_PI_PORT;
const uint8_t CAMERA_MAC[6] = BLINDSIGHT_CAMERA_MAC;

// --- GLASSES sensor layer -------------------------------------------------
#define I2C_SDA 21
#define I2C_SCL 23
#define XSHUT_L 13
#define XSHUT_C 14
#define XSHUT_R 27
// VL53L0X boots at 0x29 and forgets any assigned address on power cycle, so
// the boot sequence holds all three in shutdown (XSHUT low, external 10k
// pulldowns keep them there before setup() runs), then wakes them one at a
// time and assigns these private addresses.
#define ADDR_L 0x30
#define ADDR_C 0x31
#define ADDR_R 0x32

#define BUTTON 32
#define I2S_BCK 26
#define I2S_WS 25
#define I2S_DIN 22

// The LittleFS voice clips are authored at this rate (see
// firmware/esp32_main/data/generate_clips.sh), and playFile() re-asserts it so
// a streamed network response at a different rate cannot leave the DAC mis-
// clocked for the next local clip.
constexpr uint32_t CLIP_SAMPLE_RATE = 22050;

// Bounded Wi-Fi association. The old code spun forever here, which meant the
// button and the local reflex never ran without a hotspot - the exact
// opposite of the offline-safety story in the README.
constexpr uint32_t WIFI_CONNECT_TIMEOUT_MS = 20000;

// The gateway may spend up to ~25s on inference plus ~20s on TTS, so the HTTP
// client timeout must clear that with margin. The 5s HTTPClient default timed
// out on every real request.
constexpr int HTTP_TIMEOUT_MS = 60000;

// A frame whose chunks stop arriving is abandoned after this long; otherwise a
// lost final chunk left expectedCount/received[] dirty and a camera reboot
// (which restarts imageId at 1) uploaded a corrupt mixed JPEG as valid.
constexpr uint32_t FRAME_STALL_TIMEOUT_MS = 3000;

constexpr uint16_t MAGIC = 0xB517;
constexpr size_t CHUNK = 220;
constexpr size_t MAX_JPEG = 66000;

struct __attribute__((packed)) ImagePacket {
  uint16_t magic, imageId, index, count, bytes, checksum;
  uint8_t data[CHUNK];
};

uint8_t imageBuf[MAX_JPEG];
bool received[300];
volatile bool imageReady = false;
bool acceptingFrame = true;
uint16_t activeId = 0, expectedCount = 0, receivedCount = 0;
size_t imageLen = 0;
uint32_t lastPacketAt = 0;

// --- VL53L0X trio ----------------------------------------------------------
VL53L0X tof[3];
bool tofOk[3] = {false, false, false};
const int xshutPin[3] = {XSHUT_L, XSHUT_C, XSHUT_R};
const uint8_t tofAddr[3] = {ADDR_L, ADDR_C, ADDR_R};
const char *tofName[3] = {"LEFT", "CENTRE", "RIGHT"};

// 33 ms timing budget = ~30 ranges/s per sensor in continuous mode; plenty for
// a walking-paced reflex and it keeps the long-range (~1.2 m) profile usable.
constexpr uint32_t TOF_BUDGET_US = 33000;
constexpr uint16_t TOF_TIMEOUT_MS = 500;

void initToF() {
  Wire.begin(I2C_SDA, I2C_SCL);
  Wire.setClock(400000);
  for (int i = 0; i < 3; i++) {
    pinMode(xshutPin[i], OUTPUT);
    digitalWrite(xshutPin[i], LOW);  // hold in shutdown; 10k pulldown assists
  }
  delay(150);
  for (int i = 0; i < 3; i++) {
    digitalWrite(xshutPin[i], HIGH);
    delay(10);  // boot window for the chip to come up at 0x29
    // init() defaults to 2V8 mode, correct for breakouts with an on-board
    // 2.8 V regulator (the normal module). Bare-module-at-2V8 builds: same.
    if (!tof[i].init()) {
      Serial.printf("VL53L0X %s: init FAILED (check solder joints, VIN, SDA/SCL)\n", tofName[i]);
      continue;
    }
    tof[i].setAddress(tofAddr[i]);
    tof[i].setTimeout(TOF_TIMEOUT_MS);
    tof[i].setMeasurementTimingBudget(TOF_BUDGET_US);
    tof[i].startContinuous();
    tofOk[i] = true;
    Serial.printf("VL53L0X %s: online at 0x%02X\n", tofName[i], tofAddr[i]);
  }
  int dead = 0;
  for (int i = 0; i < 3; i++) if (!tofOk[i]) dead++;
  if (dead) Serial.printf("DEGRADED: %d of 3 range sensors offline at boot\n", dead);
}

// Range in cm. 999 = nothing detectable in this sensor's cone (timeout or
// out-of-bounds status), matching the cane firmware's no-echo convention.
float readCm(int i) {
  if (!tofOk[i]) return 999;
  uint16_t mm = tof[i].readRangeContinuousMillimeters();
  if (tof[i].timeoutOccurred()) return 999;  // also clears the flag
  uint8_t st = tof[i].readRangeStatus();
  if (st == 4 || st == 5) return 999;  // out-of-bounds / signal fail = no target
  return mm / 10.0f;
}

uint16_t sum16(const uint8_t *d, size_t n) {
  uint32_t s = 0;
  for (size_t i = 0; i < n; i++) s += d[i];
  return s & 0xffff;
}

bool isCamera(const uint8_t *mac) {
  return mac && memcmp(mac, CAMERA_MAC, 6) == 0;
}

void handlePacket(const uint8_t *srcMac, const uint8_t *data, int len) {
  if (!acceptingFrame || !isCamera(srcMac)) return;
  if (len != (int)sizeof(ImagePacket)) return;
  const ImagePacket *p = (const ImagePacket *)data;
  if (p->magic != MAGIC || p->count == 0 || p->count > 300 ||
      p->index >= p->count || p->bytes > CHUNK ||
      p->checksum != sum16(p->data, p->bytes)) return;
  if (p->imageId != activeId) {
    activeId = p->imageId;
    expectedCount = p->count;
    receivedCount = 0;
    imageLen = 0;
    memset(received, 0, sizeof(received));
  }
  size_t off = p->index * CHUNK;
  if (off + p->bytes > MAX_JPEG || p->count != expectedCount) return;
  if (!received[p->index]) {
    memcpy(imageBuf + off, p->data, p->bytes);
    received[p->index] = true;
    receivedCount++;
    if (p->index == p->count - 1) imageLen = off + p->bytes;
  }
  lastPacketAt = millis();
  if (receivedCount == expectedCount && imageLen > 0) imageReady = true;
}

// The ESP-NOW receive callback signature changed between Arduino core 2.x and
// 3.x (IDF 4.4 vs IDF 5.x). Without this guard the file only compiles on one
// of the two, and platformio.ini used to leave that to chance.
#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
void onData(const esp_now_recv_info_t *info, const uint8_t *data, int len) {
  handlePacket(info->src_addr, data, int(len));
}
#else
void onData(const uint8_t *mac, const uint8_t *data, int len) {
  handlePacket(mac, data, len);
}
#endif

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
    .fixed_mclk = 0,
  };
  i2s_pin_config_t pins = {
    .bck_io_num = I2S_BCK,
    .ws_io_num = I2S_WS,
    .data_out_num = I2S_DIN,
    .data_in_num = I2S_PIN_NO_CHANGE,
  };
  if (i2s_driver_install(I2S_NUM_0, &cfg, 0, nullptr) != ESP_OK) {
    Serial.println("I2S driver install failed");
  }
  i2s_set_pin(I2S_NUM_0, &pins);
}

// Stream a 16-bit PCM WAV response from the gateway straight to the DAC.
void playWavStream(HTTPClient &http) {
  WiFiClient *s = http.getStreamPtr();
  uint8_t h[44];
  if (s->readBytes(h, 44) != 44 || memcmp(h, "RIFF", 4) || memcmp(h + 8, "WAVE", 4)) {
    Serial.println("Bad WAV header");
    return;
  }
  // memcpy, not a cast: the header is a byte buffer, and a 32-bit read through
  // a mis-typed pointer is strict-aliasing UB and an unaligned access on Xtensa.
  uint32_t rate;
  uint16_t bits, channels;
  memcpy(&rate, h + 24, 4);
  memcpy(&bits, h + 34, 2);
  memcpy(&channels, h + 22, 2);
  if (bits != 16) {
    Serial.println("Need 16-bit WAV");
    return;
  }
  // A zero/absurd channel count would make the decode loop below spin forever
  // while writing past the end of `out`. The WAV header arrives off the network.
  if (channels < 1) channels = 1;
  if (channels > 2) channels = 2;
  i2s_set_sample_rates(I2S_NUM_0, rate);

  uint8_t in[512];
  int16_t out[512];
  while (http.connected() || s->available()) {
    int n = s->readBytes(in, sizeof(in));
    if (n <= 0) break;
    int samples = n / 2;
    int outn = 0;
    for (int i = 0; i < samples; i += channels) {
      int16_t v;
      memcpy(&v, in + i * 2, 2);
      if (outn + 2 > (int)(sizeof(out) / sizeof(out[0]))) break;
      out[outn++] = v;
      out[outn++] = v;
    }
    size_t done;
    i2s_write(I2S_NUM_0, out, outn * 2, &done, portMAX_DELAY);
  }
  // Leave the DAC clocked for the local clips again.
  i2s_set_sample_rates(I2S_NUM_0, CLIP_SAMPLE_RATE);
}

// Play a LittleFS clip. Missing files are not an error: the clips are uploaded
// separately (PlatformIO: Upload Filesystem Image) and the sketch must still
// run before they exist.
void playFile(const char *path) {
  File f = LittleFS.open(path, "r");
  if (!f) return;
  uint8_t h[44];
  if (f.read(h, 44) != 44) {
    f.close();
    return;
  }
  i2s_set_sample_rates(I2S_NUM_0, CLIP_SAMPLE_RATE);
  uint8_t b[512];
  while (f.available()) {
    int n = f.read(b, sizeof(b));
    if (n <= 0) break;
    size_t w;
    i2s_write(I2S_NUM_0, b, n, &w, portMAX_DELAY);
  }
  f.close();
}

// Deterministic offline rule. Runs with no network at all. Same audited bands
// as the cane: <25 cm stop, 25-45 steer, 45-100 careful, >=100 clear.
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
  // Audited obstacle band (documented in README + FIRMWARE_VARIANTS): inside
  // 25 cm steering is the wrong advice, so the reflex says stop; /stop.wav
  // exists for exactly this clip now.
  if (c < 25) return "Obstacle critical. Stop.";
  if (c < 45) return l > r ? "Obstacle ahead. Move left." : "Obstacle ahead. Move right.";
  if (l < 45) return "Obstacle on left. Move right.";
  if (r < 45) return "Obstacle on right. Move left.";
  if (c < 100) return "Object ahead. Proceed carefully.";
  return "Path clear.";
}

// The gateway answers POST /analyse with JSON containing
// {"audio_url": "/audio/<16 hex chars>"}. Fetching the bare "/audio" path (as
// earlier revisions did) is a 404: the route needs the request id.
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
  Serial.printf("Uploading %u bytes\n", (unsigned)imageLen);
  playFile("/analysing.wav");

  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);
  http.begin(PI_BASE_URL + "/analyse");
  String boundary = "BlindSightBoundary";
  http.addHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
  String pre = "--" + boundary +
      "\r\nContent-Disposition: form-data; name=\"image\"; filename=\"image.jpg\""
      "\r\nContent-Type: image/jpeg\r\n\r\n";
  String post = "\r\n--" + boundary + "--\r\n";

  size_t total = pre.length() + imageLen + post.length();
  uint8_t *body = (uint8_t *)malloc(total);
  if (!body) {
    Serial.println("Out of memory building multipart body");
    http.end();
    acceptingFrame = true;
    return;
  }
  memcpy(body, pre.c_str(), pre.length());
  memcpy(body + pre.length(), imageBuf, imageLen);
  memcpy(body + pre.length() + imageLen, post.c_str(), post.length());

  int code = http.POST(body, total);
  free(body);
  String reply = http.getString();
  http.end();
  Serial.printf("AI %d: %s\n", code, reply.c_str());

  String audioPath = (code == 200) ? audioPathFromReply(reply) : String();
  if (audioPath.length()) {
    HTTPClient audio;
    audio.setTimeout(HTTP_TIMEOUT_MS);
    audio.begin(PI_BASE_URL + audioPath);
    if (audio.GET() == 200) playWavStream(audio);
    audio.end();
  }
  acceptingFrame = true;
}

void setup() {
  Serial.begin(115200);
  pinMode(BUTTON, INPUT_PULLUP);
  initToF();
  LittleFS.begin(true);
  initI2S();

  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);  // ESP-NOW drops frames badly with modem sleep on
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);

  Serial.println();
  Serial.println("Connecting to WiFi...");
  uint32_t started = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - started < WIFI_CONNECT_TIMEOUT_MS) {
    delay(300);
    Serial.print('.');
  }
  Serial.println();
  Serial.printf("MAIN MAC: %s\n", WiFi.macAddress().c_str());
  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("Wi-Fi channel: %d\n", WiFi.channel());
  } else {
    // Not fatal. The local reflex and the button must still work; that
    // is the whole point of the on-glasses tier.
    Serial.println("Wi-Fi not connected. Local reflex fallback remains available.");
  }

  if (esp_now_init() != ESP_OK) {
    Serial.println("ESP-NOW init failed");
    return;
  }
  esp_now_register_recv_cb(onData);
  Serial.println("Ready. Press the button to test the sensors.");
}

void loop() {
  if (digitalRead(BUTTON) == LOW) {
    const char *rule = quickRule();
    Serial.println(rule);
    // Pre-recorded local clips keep this path independent of Pi/model latency.
    if (strstr(rule, "Stop")) playFile("/stop.wav");
    else if (strstr(rule, "Move left")) playFile("/left.wav");
    else if (strstr(rule, "Move right")) playFile("/right.wav");
    else if (strstr(rule, "carefully")) playFile("/careful.wav");
    else playFile("/clear.wav");
    delay(500);
  }

  if (expectedCount && !imageReady && millis() - lastPacketAt > FRAME_STALL_TIMEOUT_MS) {
    Serial.println("Abandoning stalled frame");
    expectedCount = receivedCount = imageLen = 0;
    memset(received, 0, sizeof(received));
  }

  if (imageReady) {
    imageReady = false;
    uploadAndPlay();
  }
}
