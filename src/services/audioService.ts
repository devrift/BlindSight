import { LanguageCode, VoiceOption } from '../types';
import { LANGUAGES } from './companionState';

// SpeechRecognition interfaces for browser compatibility
interface IWindow extends Window {
  SpeechRecognition?: any;
  webkitSpeechRecognition?: any;
  AudioContext?: any;
  webkitAudioContext?: any;
}

const win = typeof window !== 'undefined' ? (window as unknown as IWindow) : null;
const SpeechRecognitionClass = win ? (win.SpeechRecognition || win.webkitSpeechRecognition) : null;
const AudioContextClass = win ? (win.AudioContext || win.webkitAudioContext) : null;

export const WAKE_PHRASES = [
  'hey blindsight',
  'hey blind sight',
  'hey blind site',
  'hey blindside',
  'hey blind side',
  'ok blindsight',
  'okay blindsight',
  'ok blind sight',
  'okay blind sight',
  'ok blind side',
  'okay blind side',
  'blindsight',
  'blind sight',
  'blind site',
  'blindside',
  'blind side',
  'hi blindsight',
  'hi blind sight',
  'hello blindsight',
  'hello blind sight',
  'yo blindsight',
  'jarvis',
  'hey jarvis',
  'hi jarvis',
  'hello jarvis',
  'ok jarvis',
  'okay jarvis'
];

export const STOP_WORDS = ['stop', 'be quiet', 'quiet', 'cancel', 'shush'];
export const SCENE_WORDS = ['describe', 'describe the scene', 'what is around me', "what's around me", 'what is in front of me', 'look for me'];

export function cleanSpeech(text: string): string {
  return text.toLowerCase().replace(/[^a-z0-9\s]/g, ' ').replace(/\s+/g, ' ').trim();
}

export class AudioService {
  private static audioCtx: AudioContext | null = null;
  private static audioUnlocked = false;
  private static currentWavAudio: HTMLAudioElement | null = null;

  static getAudioContext(): AudioContext | null {
    if (!AudioContextClass) return null;
    if (!this.audioCtx) {
      try {
        this.audioCtx = new AudioContextClass();
      } catch {
        return null;
      }
    }
    if (this.audioCtx && this.audioCtx.state === 'suspended') {
      this.audioCtx.resume().catch(() => {});
    }
    return this.audioCtx;
  }

  static unlockAudio(): void {
    if (this.audioUnlocked) return;
    this.audioUnlocked = true;
    const ctx = this.getAudioContext();
    if (ctx && ctx.state === 'suspended') {
      ctx.resume().catch(() => {});
    }
    if (typeof window !== 'undefined' && window.speechSynthesis) {
      try {
        const warm = new SpeechSynthesisUtterance(' ');
        warm.volume = 0;
        window.speechSynthesis.speak(warm);
      } catch {}
    }
  }

  // --- Earcons Synthesizer ---
  static playEarcon(kind: 'wake' | 'listen' | 'think' | 'ok' | 'error' | 'tick'): void {
    try {
      const ctx = this.getAudioContext();
      if (!ctx) return;

      const sequences: Record<string, [number, number][]> = {
        wake: [[880, 0.09], [1320, 0.12]],
        listen: [[660, 0.1]],
        think: [[520, 0.08], [520, 0.08]],
        ok: [[740, 0.08], [980, 0.12]],
        error: [[330, 0.12], [220, 0.16]],
        tick: [[990, 0.04]]
      };

      const seq = sequences[kind] || [[990, 0.04]];
      let at = ctx.currentTime;

      for (const [freq, dur] of seq) {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.frequency.value = freq;
        osc.type = 'sine';
        gain.gain.setValueAtTime(0.0001, at);
        gain.gain.exponentialRampToValueAtTime(0.18, at + 0.015);
        gain.gain.exponentialRampToValueAtTime(0.0001, at + dur);
        osc.connect(gain).connect(ctx.destination);
        osc.start(at);
        osc.stop(at + dur + 0.02);
        at += dur + 0.03;
      }
    } catch {
      // Audio is a nicety, never a fatal dependency
    }
  }

  // --- Hardware Sound Clips ---
  static playAudioClip(url: string, onEnded?: () => void): void {
    this.stopSpeaking();
    try {
      const audio = new Audio(url);
      this.currentWavAudio = audio;
      audio.onended = () => {
        this.currentWavAudio = null;
        if (onEnded) onEnded();
      };
      audio.onerror = () => {
        this.currentWavAudio = null;
        if (onEnded) onEnded();
      };
      audio.play().catch(() => {
        if (onEnded) onEnded();
      });
    } catch {
      if (onEnded) onEnded();
    }
  }


  private static cachedVoices: SpeechSynthesisVoice[] = [];
  private static selectedVoiceCache: Map<string, SpeechSynthesisVoice> = new Map();
  private static preferredVoiceNames = [
    'Google US English',
    'en-us-x-sfg',
    'Microsoft Jenny Natural',
    'Natural',
    'Samantha',
    'Google UK English Female',
    'Google हिन्दी'
  ];

  static initVoices(): void {
    if (typeof window === 'undefined' || !window.speechSynthesis) return;
    const populate = () => {
      const v = window.speechSynthesis.getVoices();
      if (v && v.length > 0) {
        this.cachedVoices = v;
        this.selectedVoiceCache.clear();
      }
    };
    populate();
    if (window.speechSynthesis.onvoiceschanged !== undefined) {
      window.speechSynthesis.onvoiceschanged = populate;
    }
  }

  static getBestVoice(langCode: LanguageCode, voiceURI?: string): SpeechSynthesisVoice | null {
    if (this.cachedVoices.length === 0 && typeof window !== 'undefined' && window.speechSynthesis) {
      this.cachedVoices = window.speechSynthesis.getVoices() || [];
    }
    const cacheKey = `${langCode}_${voiceURI || 'default'}`;
    if (this.selectedVoiceCache.has(cacheKey)) {
      return this.selectedVoiceCache.get(cacheKey) || null;
    }

    const voices = this.cachedVoices;
    if (voices.length === 0) return null;

    if (voiceURI) {
      const match = voices.find(v => v.voiceURI === voiceURI);
      if (match) {
        this.selectedVoiceCache.set(cacheKey, match);
        return match;
      }
    }

    const langConfig = LANGUAGES[langCode] || LANGUAGES.en;
    const prefix = langConfig.speechLang.split('-')[0].toLowerCase();
    const langVoices = voices.filter(v => v.lang.toLowerCase().startsWith(prefix));

    let chosen: SpeechSynthesisVoice | null = null;
    for (const name of this.preferredVoiceNames) {
      chosen = langVoices.find(v => v.name.toLowerCase().includes(name.toLowerCase())) || null;
      if (chosen) break;
    }

    if (!chosen) {
      chosen = langVoices.find(v => /natural|neural|online|google/i.test(v.name)) || null;
    }

    if (!chosen && langVoices.length > 0) {
      chosen = langVoices[0];
    }

    if (!chosen && voices.length > 0) {
      chosen = voices.find(v => v.default) || voices[0];
    }

    if (chosen) {
      this.selectedVoiceCache.set(cacheKey, chosen);
    }
    return chosen;
  }

  // --- Speech Synthesis Router ---
  static speak(
    text: string,
    langCode: LanguageCode,
    voiceURI?: string,
    onStart?: () => void,
    onEnd?: () => void
  ): void {
    // 1. Forcefully suspend the microphone the exact millisecond TTS speech begins (Mutex)
    this.stopAdaptiveRecording();
    this.stopSpeaking();

    const wrappedOnEnd = () => {
      // 2. Mandatory 450ms guard buffer after speech finishes before opening mic
      window.setTimeout(() => {
        if (onEnd) onEnd();
      }, 450);
    };

    // Browser speech synthesis. An experimental local TTS server branch used to
    // sit here, POSTing to a localhost URL - an address only correct on the
    // machine running that server, never on a phone, which is where this app is
    // actually used. Nothing could switch it on any more, and a stale preference
    // would have added up to four seconds of failed fetch before falling back to
    // the voice below. Neural voices live on the Android app and the Pi gateway;
    // the web app speaks with the browser's own.
    this.speakNative(text, langCode, voiceURI, onStart, wrappedOnEnd);
  }

  private static speakNative(
    text: string,
    langCode: LanguageCode,
    voiceURI?: string,
    onStart?: () => void,
    onEnd?: () => void
  ): void {
    if (typeof window === 'undefined' || !window.speechSynthesis) {
      if (onEnd) onEnd();
      return;
    }

    try {
      if (window.speechSynthesis.paused) {
        try { window.speechSynthesis.resume(); } catch {}
      }

      const utter = new SpeechSynthesisUtterance(text);
      const langConfig = LANGUAGES[langCode] || LANGUAGES.en;
      utter.lang = langConfig.speechLang;

      const bestVoice = this.getBestVoice(langCode, voiceURI);
      if (bestVoice) {
        utter.voice = bestVoice;
      }

      utter.rate = 1.15;
      utter.pitch = 1.0;

      let finished = false;
      const finishOnce = () => {
        if (finished) return;
        finished = true;
        if (onEnd) onEnd();
      };

      utter.onstart = () => {
        if (onStart) onStart();
      };
      utter.onend = () => finishOnce();
      utter.onerror = () => finishOnce();

      const maxDuration = Math.max(3500, text.length * 80);
      window.setTimeout(() => {
        if (!finished) {
          finishOnce();
        }
      }, maxDuration);

      window.speechSynthesis.speak(utter);
    } catch {
      if (onEnd) onEnd();
    }
  }

  static stopSpeaking(): void {
    if (this.currentWavAudio) {
      try {
        this.currentWavAudio.pause();
        this.currentWavAudio.currentTime = 0;
      } catch {}
      this.currentWavAudio = null;
    }
    if (typeof window !== 'undefined' && window.speechSynthesis) {
      try {
        window.speechSynthesis.cancel();
      } catch {}
    }
  }

  // --- Direct Adaptive PCM WAV Recorder with VAD (Zero Browser Cloud Dependencies) ---
  private static wavStream: MediaStream | null = null;
  private static wavAudioCtx: AudioContext | null = null;
  private static stopRecordingSignal: (() => void) | null = null;

  static stopAdaptiveRecording(): void {
    if (this.stopRecordingSignal) {
      this.stopRecordingSignal();
      this.stopRecordingSignal = null;
    }
    if (this.wavStream) {
      try { this.wavStream.getTracks().forEach(t => t.stop()); } catch {}
      this.wavStream = null;
    }
    if (this.wavAudioCtx) {
      try { this.wavAudioCtx.close(); } catch {}
      this.wavAudioCtx = null;
    }
  }
}

// Global eager initialization of high-fidelity voices. This ran at module load
// before the dead-code removal and is the reason getBestVoice and the voice
// caches are populated; removing it would have silently degraded every reply.
AudioService.initVoices();
