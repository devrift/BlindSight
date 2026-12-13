// BlindSight GLASSES variant - PlatformIO entry point.
//
// Single source of truth: the canonical glasses firmware lives in the
// Arduino IDE sketch one directory up. We include it directly so PlatformIO
// and Arduino IDE builds can never drift apart (the old multi-copy layout
// shipped bugs that were fixed in only one copy). See
// firmware/FIRMWARE_VARIANTS.md.
//
// Sensor layer vs the cane: 3x VL53L0X time-of-flight on one I2C bus
// (SDA 21 / SCL 23), XSHUT 13/14/27 driven by the ESP32 (modules
// carry the XSHUT/GPIO1 pull-ups; SDA/SCL pull-ups are separate),
// boot-assigned addresses 0x30-0x32. All XSHUT lines are held low before
// I2C starts; failed sensors are isolated to avoid 0x29 collisions.
// 100 kHz boot/addressing, 400 kHz ranging, 100 kHz fallback.
// Wi-Fi / edge-server config comes from the WiFiManager
// "BlindSight-Setup" portal + Preferences, same as cane v1.5.

#include "../BlindSight_Glasses.ino"
