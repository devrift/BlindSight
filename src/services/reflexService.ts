import { ReflexAlert, ReflexTelemetry, DiagnosticsLog } from '../types';
import { AudioService } from './audioService';

export class ReflexService {
  private static lastAlertTime = 0;
  private static logs: DiagnosticsLog[] = [];
  private static listeners: Array<(telemetry: ReflexTelemetry) => void> = [];
  // All of these used to start as invented values (bearing 42 degrees,
  // 240 ms latency, 48.5 KB payloads, 28 tokens, 30 fps) which the UI then
  // displayed as if they had been measured. They now start unknown and are only
  // ever filled with a real observation.
  private static currentBearing: number = 0;
  private static bearingKnown = false;
  private static lastLatencyMs: number = 0;
  private static lastPayloadBytes: number = 0;
  private static lastTokens: number = 0;
  private static compassInitialized = false;

  private static currentTelemetry: ReflexTelemetry = {
    // No sensor has reported anything yet. The old defaults (150/180/160 cm,
    // "Path clear.") were a fabricated all-clear shown before any hardware had
    // ever been heard from.
    leftCm: 0,
    centerCm: 0,
    rightCm: 0,
    alert: 'unknown',
    message: 'Waiting for sensor data. Nothing measured yet.',
    timestamp: Date.now(),
    recentLogs: []
  };

  static init(): void {
    if (this.compassInitialized) return;
    this.compassInitialized = true;
    if (typeof window !== 'undefined' && 'DeviceOrientationEvent' in window) {
      window.addEventListener('deviceorientation', (e: any) => {
        if (e.webkitCompassHeading !== undefined) {
          this.currentBearing = Math.round(e.webkitCompassHeading);
          this.bearingKnown = true;
        } else if (e.alpha !== null && !isNaN(e.alpha)) {
          this.currentBearing = Math.round(e.alpha);
          this.bearingKnown = true;
        }
        if (this.bearingKnown) this.currentTelemetry.bearing = this.currentBearing;
      });
    }
    this.addLog({
      type: 'info',
      message: 'Diagnostics ready. No sensor telemetry has arrived yet.'
    });
  }

  static addListener(cb: (telemetry: ReflexTelemetry) => void): () => void {
    this.listeners.push(cb);
    return () => {
      this.listeners = this.listeners.filter(l => l !== cb);
    };
  }

  private static notifyListeners(): void {
    this.currentTelemetry.recentLogs = this.logs.slice(0, 15);
    if (this.bearingKnown) this.currentTelemetry.bearing = this.currentBearing;
    this.currentTelemetry.lastLatencyMs = this.lastLatencyMs;
    this.currentTelemetry.lastPayloadBytes = this.lastPayloadBytes;
    this.currentTelemetry.lastTokens = this.lastTokens;
    for (const listener of this.listeners) {
      listener({ ...this.currentTelemetry });
    }
  }

  static addLog(log: Omit<DiagnosticsLog, 'id' | 'timestamp'>): void {
    const item: DiagnosticsLog = {
      id: `${Date.now()}_${Math.random().toString(36).substring(2, 7)}`,
      timestamp: Date.now(),
      bearing: this.bearingKnown ? this.currentBearing : undefined,
      ...log
    };
    this.logs.unshift(item);
    if (this.logs.length > 50) this.logs.pop();
    this.notifyListeners();
  }

  static getLogs(): DiagnosticsLog[] {
    return [...this.logs];
  }

  static recordCapture(latencyMs: number, payloadBytes: number, tokenCount: number, model: string = 'Gemini 2.5 Flash'): void {
    this.lastLatencyMs = latencyMs;
    this.lastPayloadBytes = payloadBytes;
    this.lastTokens = tokenCount;
    this.addLog({
      type: 'capture',
      message: tokenCount > 0
        ? `Frame processed (${Math.round(payloadBytes / 1024)} KB, ${tokenCount} tokens, ${latencyMs}ms) via ${model}`
        : `Reply received in ${latencyMs}ms via ${model} (${Math.round(payloadBytes / 1024)} KB sent)`, 
      latencyMs,
      payloadBytes,
      tokenCount,
      modelUsed: model,
      bearing: this.currentBearing
    });
  }

  static recordFallback(reason: string, fallbackModel: string): void {
    this.addLog({
      type: 'fallback',
      // No marketing words: this records what actually happened.
      message: `Fallback: ${reason}. Retrying with ${fallbackModel}.`
    });
  }

  static getBearing(): number {
    return this.currentBearing;
  }

  static evaluateSensors(leftCm: number, centerCm: number, rightCm: number): ReflexTelemetry {
    // Reject nonsense instead of grading it: a NaN, zero or negative reading
    // used to fall straight through to "Path clear.".
    const readings = [leftCm, centerCm, rightCm];
    const allValid = readings.every((v) => Number.isFinite(v) && v > 0);
    if (!allValid) {
      const unknown: ReflexTelemetry = {
        leftCm,
        centerCm,
        rightCm,
        alert: 'unknown',
        message: 'Sensor data is invalid. Nothing can be confirmed.',
        timestamp: Date.now(),
        bearing: this.bearingKnown ? this.currentBearing : undefined,
        lastLatencyMs: this.lastLatencyMs || undefined,
        lastPayloadBytes: this.lastPayloadBytes || undefined,
        lastTokens: this.lastTokens || undefined,
        recentLogs: this.logs.slice(0, 15)
      };
      this.currentTelemetry = unknown;
      this.notifyListeners();
      return unknown;
    }

    const minDistance = Math.min(leftCm, centerCm, rightCm);
    let alert: ReflexAlert = 'clear';
    let message = 'Path clear.';
    let audioClip = '/audio/clear.wav';

    if (minDistance < 25) {
      alert = 'stop';
      message = 'Obstacle critical! Stop.';
      audioClip = '/audio/stop.wav';
    } else if (minDistance <= 45) {
      if (leftCm < rightCm) {
        alert = 'steer_right';
        message = 'Obstacle near left. Steer right.';
        audioClip = '/audio/right.wav';
      } else {
        alert = 'steer_left';
        message = 'Obstacle near right. Steer left.';
        audioClip = '/audio/left.wav';
      }
    } else if (minDistance < 100) {
      alert = 'careful';
      message = 'Obstacle ahead. Proceed carefully.';
      audioClip = '/audio/careful.wav';
    } else {
      alert = 'clear';
      message = 'Path clear.';
      audioClip = '/audio/clear.wav';
    }

    const telemetry: ReflexTelemetry = {
      leftCm,
      centerCm,
      rightCm,
      alert,
      message,
      audioClip,
      timestamp: Date.now(),
      bearing: this.bearingKnown ? this.currentBearing : undefined,
      // No fps: nothing measures a frame rate here, and a hardcoded 30 is a
      // performance claim the device never made.
      lastLatencyMs: this.lastLatencyMs || undefined,
      lastPayloadBytes: this.lastPayloadBytes || undefined,
      lastTokens: this.lastTokens || undefined,
      recentLogs: this.logs.slice(0, 15)
    };

    this.currentTelemetry = telemetry;
    this.notifyListeners();
    return telemetry;
  }

  static getTelemetry(): ReflexTelemetry {
    return { ...this.currentTelemetry };
  }

  static triggerReflexAudio(telemetry: ReflexTelemetry, force = false): void {
    const now = Date.now();
    if (!force && telemetry.alert === 'clear' && now - this.lastAlertTime < 6000) {
      return;
    }
    if (!force && telemetry.alert !== 'stop' && now - this.lastAlertTime < 3000) {
      return;
    }
    this.lastAlertTime = now;
    if (telemetry.audioClip) {
      AudioService.playAudioClip(telemetry.audioClip);
    }
  }
}

// Auto-initialize on import
ReflexService.init();
