import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  Volume2,
  VolumeX,
  Camera,
  Moon,
  Sun,
  Smartphone,
  Video
} from 'lucide-react';
import { VisionAiService, GatewayOutcome, ServerOutcome } from './services/visionAi';
import { AudioService } from './services/audioService';
import { ReflexService } from './services/reflexService';
import { LanguageCode } from './types';
import { LANGUAGES } from './services/companionState';
import { AllyFaceOrb, AllyOrbState } from './components/AllyFaceOrb';
import { ApkQrModal } from './components/ApkQrModal';
import { EdgeCameraModal } from './components/EdgeCameraModal';

const LOCKED_LANGUAGES: LanguageCode[] = ['en', 'hi', 'pa', 'bn'];

/**
 * BlindSight True Liquid Glass Companion Experience.
 *
 * Implements:
 * - Authentic VisionOS liquid glass styling with multi-layer depth and specular reflections.
 * - Animated Ally Smiley Companion Face.
 * - Robust Pause / Resume audio state machine (STANDBY_PAUSED gate).
 * - Minimal functional telemetry chips (Glasses & Lens) without robotic filler strings.
 * - Animated spring-physics theme switch (Dark Oceanic Obsidian / Light Porcelain Ice).
 * - 1.15x brisk conversational speech cadence.
 */
/**
 * What to say when the vision service returns nothing.
 *
 * A null reply has several different causes, and only one of them is the user's
 * speech. The secure path is the same-origin /api/ai function, which holds the
 * provider key in Vercel's server environment; the Raspberry Pi gateway is the
 * fallback and holds its own key. Neither path puts a credential in the public
 * bundle. Saying "I'm not clear, can you speak again?" for any of these failures
 * makes someone repeat a question that could never have been answered.
 *
 * The server and gateway may each be unset, unreachable, rate-limited, missing a
 * key, blocked by mixed-content rules, or have answered without a frame to look
 * at. Each case is worded separately below because each needs a different fix.
 */
function unavailableReply(
  lang: LanguageCode,
  availability: 'server' | 'gateway' | 'none',
  gateway: {
    status: 'unset' | 'blocked' | 'configured';
    outcome: GatewayOutcome;
  } = { status: VisionAiService.gatewayStatus(), outcome: VisionAiService.lastGateway() },
  server: { outcome: ServerOutcome } = { outcome: VisionAiService.lastServer() },
): string {
  const hi = lang === 'hi';

  // The browser refused to send it at all. Retrying cannot help, and "please try
  // again" would send the user round a fault they cannot fix from here.
  if (gateway.status === 'blocked' || gateway.outcome === 'blocked') {
    return hi
      ? 'यह पेज HTTPS पर है और आपका BlindSight गेटवे HTTP पर, इसलिए ब्राउज़र अनुरोध रोक देता है। कुछ भी भेजा नहीं गया। गेटवे को HTTPS पर चलाएँ, या ऐप को गेटवे के अपने पते से खोलें।'
      : 'This page is served over HTTPS and your BlindSight gateway is HTTP, so the browser blocks the request. Nothing was sent. Serve the gateway over HTTPS, or open this app from the gateway\'s own address.';
  }

  // The server answered a question about the path ahead without a frame to look
  // at. Speaking that reply would describe a scene nobody examined.
  if (server.outcome === 'answered-without-looking' || gateway.outcome === 'answered-without-looking') {
    return hi
      ? 'सेवा के पास देखने के लिए कोई कैमरा फ़्रेम नहीं था, इसलिए मैं रास्ते का वर्णन नहीं करूँगा। मैंने कुछ भी गढ़ा नहीं है।'
      : 'The AI service had no camera frame to look at, so I will not describe the path ahead. I have not invented anything.';
  }

  if (server.outcome === 'no-vision-provider') {
    return hi
      ? 'सर्वर पर दृश्य समझने वाला AI प्रदाता सेट नहीं है, इसलिए मैं इस चित्र का वर्णन नहीं कर सकता।'
      : 'The server has no vision-capable AI provider configured, so I cannot describe this image.';
  }

  if (server.outcome === 'rate-limited') {
    return hi
      ? 'AI सेवा ने बहुत अधिक अनुरोधों के कारण कुछ देर के लिए उत्तर देना रोक दिया है। थोड़ी देर में फिर कोशिश करें।'
      : 'The AI service has paused answers for a moment because too many requests were sent. Please wait and try again.';
  }

  if (server.outcome === 'auth-failed') {
    return hi
      ? 'AI सेवा ने सर्वर पर सहेजी गई कुंजी स्वीकार नहीं की। कुंजी कभी ब्राउज़र को नहीं भेजी जाती; सर्वर की सेटिंग जाँचें।'
      : 'The AI service did not accept the key saved on the server. The key is never sent to the browser; check the server configuration.';
  }

  if (gateway.outcome === 'gateway-has-no-key') {
    return hi
      ? 'आपका Raspberry Pi गेटवे जवाब दे रहा है, लेकिन उसमें कोई GROQ_API_KEY सेट नहीं है, इसलिए वह मॉडल से नहीं पूछ सकता। गेटवे की .env फ़ाइल में कुंजी डालें।'
      : 'Your Raspberry Pi gateway answered, but it has no GROQ_API_KEY set, so it cannot ask the model for you. Put a key in the gateway\'s .env file.';
  }

  if (gateway.outcome === 'gateway-engine-missing') {
    return hi
      ? 'गेटवे जवाब दे रहा है, लेकिन उसका सहायक इंजन लोड नहीं हुआ, इसलिए वह उत्तर नहीं दे सकता।'
      : 'The gateway answered, but its assistant engine is not loaded, so it cannot reply.';
  }

  if (gateway.outcome === 'unreachable') {
    return hi
      ? 'आपका BlindSight गेटवे जवाब नहीं दे रहा। जाँचें कि Raspberry Pi चालू है और इसी नेटवर्क पर है।'
      : 'Your BlindSight gateway is not answering. Check that the Raspberry Pi is switched on and on this same network.';
  }

  if (server.outcome === 'unreachable') {
    return hi
      ? 'इस साइट की सुरक्षित AI सेवा तक नहीं पहुँचा जा सका। कुछ भी provider को नहीं भेजा गया।'
      : 'The secure AI service on this site could not be reached. Nothing was sent to a provider.';
  }

  // The gateway is there and protecting itself. The fix is a token, not a reboot,
  // and "the gateway is not answering" would send the visitor to check the wrong thing.
  if (gateway.outcome === 'auth-failed') {
    return hi
      ? 'आपका गेटवे सुरक्षित है और इस ऐप के पास सही टोकन नहीं है। कैमरा मोडल में वही टोकन सहेजें जो गेटवे की .env में BLINDSIGHT_API_TOKEN के रूप में है।'
      : 'Your gateway is protected and this app does not have the right token. Save the same token in the camera modal that the gateway has as BLINDSIGHT_API_TOKEN in its .env.';
  }

  if (gateway.outcome === 'rate-limited') {
    return hi
      ? 'गेटवे ने कुछ देर के लिए अनुरोध रोक दिए हैं, क्योंकि एक मिनट में बहुत अधिक पूछा गया। थोड़ी देर में फिर कोशिश करें।'
      : 'The gateway has paused requests from this device for a moment, because too many were sent in a minute. Please wait and try again.';
  }

  if (gateway.outcome === 'gateway-declined') {
    return hi
      ? 'गेटवे ने अनुरोध अस्वीकार कर दिया - संभवतः प्रश्न या चित्र उसके आकार की सीमा से बड़ा है।'
      : 'The gateway refused the request - possibly the question or image is larger than its limits allow.';
  }

  if (server.outcome === 'declined') {
    return hi
      ? 'AI सेवा इस अनुरोध का उत्तर नहीं दे सकी। प्रश्न या चित्र बड़ा हो सकता है।'
      : 'The AI service could not answer this request - possibly the question or image was too large.';
  }

  if (availability === 'none') {
    return gateway.status === 'unset'
      ? (hi
        ? 'इस वेब ऐप के सर्वर में कोई AI कुंजी सेट नहीं है और कोई Raspberry Pi गेटवे सहेजा नहीं गया, इसलिए मैं दृश्य नहीं बता सकता और सवालों के जवाब नहीं दे सकता। कुछ भी कहीं भेजा नहीं गया। कैमरा मोडल में गेटवे का पता सहेजें, या ऐप को गेटवे के पते से खोलें।'
        : 'This web app\'s server has no AI key set and no Raspberry Pi gateway saved, so I cannot describe scenes or answer questions. Nothing was sent anywhere. Save your gateway address in the camera modal, or open this app from the gateway itself.')
      : (hi
        ? 'कोई उत्तर नहीं मिला। कुछ भी भेजा नहीं गया।'
        : 'No answer came back. Nothing was sent.');
  }

  return hi
    ? 'माफ़ कीजिए, सेवा से कोई उत्तर नहीं मिला। क्या आप दोबारा कोशिश कर सकते हैं?'
    : 'Sorry, the service returned nothing. Please try again.';
}

export const App: React.FC = () => {
  const [orbState, setOrbState] = useState<AllyOrbState>('idle');
  const [isStandbyPaused, setIsStandbyPaused] = useState<boolean>(false);
  const [isDarkMode, setIsDarkMode] = useState<boolean>(true);
  const [currentLang, setCurrentLang] = useState<LanguageCode>('en');
  const [isCameraActive, setIsCameraActive] = useState<boolean>(true);
  // Real edge-gateway liveness, polled from the Pi's own /api/health. The chip
  // used to read telemetry.isHardwareConnected, which nothing on the web ever
  // set - so it announced "Glasses Disconnected" forever, true or not.
  const [edgeLink, setEdgeLink] = useState<'unknown' | 'live' | 'nofeed' | 'offline'>('unknown');
  const [edgeFrameAge, setEdgeFrameAge] = useState<number>(-1);
  const isGlassesConnected = edgeLink === 'live';
  const [isQrModalOpen, setIsQrModalOpen] = useState(false);
  const [isEdgeCamOpen, setIsEdgeCamOpen] = useState(false);
  const [aiResponse, setAiResponse] = useState<string>(
    // Honest placeholder: nothing has been analysed yet. A fabricated scene
    // description here would be read aloud by screen readers as if it were real.
    // The server probe is asynchronous, so the first words never claim readiness;
    // the effect below replaces them only after a real answer from /api/ai.
    () => VisionAiService.keyAvailability() === 'none'
      ? "BlindSight is running, but no AI service has answered yet. If the server has no key and no Raspberry Pi gateway is saved, describing a scene will not work yet. Nothing has been analysed."
      : "BlindSight ready. Double-tap to describe what is in front of you. Nothing has been analysed yet."
  );
  const [statusSubtitle, setStatusSubtitle] = useState<string>(
    "Single-tap: Speak  •  Double-tap: Describe  •  2 fingers: Silence"
  );

  const videoRef = useRef<HTMLVideoElement>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const recognitionRef = useRef<any>(null);
  const silenceTimerRef = useRef<number | null>(null);
  const lastTapTimeRef = useRef<number>(0);
  const singleTapTimerRef = useRef<number | null>(null);

  // Check the same-origin function once at startup. The greeting is read by
  // screen readers, so it may only say "ready" after the server really reports a
  // configured provider. No provider key or private response is involved.
  useEffect(() => {
    let active = true;
    const checkingMessage = "BlindSight is running, but no AI service has answered yet.";

    VisionAiService.probeServer().then(() => {
      if (!active) return;
      const availability = VisionAiService.keyAvailability();
      setAiResponse((current) => {
        if (!current.startsWith(checkingMessage)) return current;
        if (availability !== 'none') {
          return "BlindSight ready. Double-tap to describe what is in front of you. Nothing has been analysed yet.";
        }
        return "BlindSight is running, but its server has no AI key and no Raspberry Pi gateway is saved, so describing a scene will not work yet. Save your gateway address in the camera modal, or open this app from the gateway itself. Nothing has been analysed.";
      });
    });

    return () => {
      active = false;
    };
  }, []);

  // Initialize ReflexService for telemetry & obstacle awareness
  useEffect(() => {
    ReflexService.init();
    const unsub = ReflexService.addListener((telemetry) => {
      // Only a genuinely measured distance may trigger caution.
      if (telemetry.centerCm > 0 && telemetry.centerCm < 45) {
        setOrbState('caution');
        if (typeof navigator !== 'undefined' && 'vibrate' in navigator) {
          navigator.vibrate([0, 100, 80, 100]);
        }
      }
    });

    return () => {
      unsub();
    };
  }, []);

  // Poll the Pi gateway so the status chip reports something real: whether the
  // edge server answers and how old the last camera frame is.
  useEffect(() => {
    let cancelled = false;

    const probe = async () => {
      const base =
        (typeof localStorage !== 'undefined' && localStorage.getItem('blindsight_edge_url')) ||
        'http://192.168.1.100:5000';
      const ctrl = new AbortController();
      const timer = window.setTimeout(() => ctrl.abort(), 4000);
      try {
        const res = await fetch(`${base}/api/health`, { cache: 'no-store', signal: ctrl.signal });
        window.clearTimeout(timer);
        if (cancelled) return;
        if (!res.ok) {
          setEdgeLink('offline');
          setEdgeFrameAge(-1);
          return;
        }
        const data = await res.json().catch(() => null);
        const age = typeof data?.frame_age_seconds === 'number' ? data.frame_age_seconds : -1;
        if (cancelled) return;
        setEdgeFrameAge(age);
        setEdgeLink(age >= 0 && age < 60 ? 'live' : 'nofeed');
      } catch {
        window.clearTimeout(timer);
        if (!cancelled) {
          setEdgeLink('offline');
          setEdgeFrameAge(-1);
        }
      }
    };

    probe();
    const id = window.setInterval(probe, 8000);
    return () => {
      cancelled = true;
      window.clearInterval(id);
    };
  }, []);

  // Background camera stream lifecycle
  useEffect(() => {
    let isMounted = true;

    async function initCamera() {
      if (!isCameraActive) {
        if (streamRef.current) {
          streamRef.current.getTracks().forEach((t) => t.stop());
          streamRef.current = null;
        }
        return;
      }

      try {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
          setIsCameraActive(false);
          return;
        }

        const stream = await navigator.mediaDevices.getUserMedia({
          video: {
            facingMode: 'environment',
            width: { ideal: 640 },
            height: { ideal: 480 }
          }
        });

        if (isMounted) {
          streamRef.current = stream;
          if (videoRef.current) {
            videoRef.current.srcObject = stream;
            videoRef.current.play().catch(() => {});
          }
        }
      } catch (e) {
        console.warn('Camera access denied or unavailable.', e);
        if (isMounted) {
          setIsCameraActive(false);
        }
      }
    }

    initCamera();

    return () => {
      isMounted = false;
      if (streamRef.current) {
        streamRef.current.getTracks().forEach((t) => t.stop());
        streamRef.current = null;
      }
    };
  }, [isCameraActive]);

  // Haptic feedback helper
  const triggerHaptic = useCallback((pattern: number | number[] = 25) => {
    if (typeof navigator !== 'undefined' && 'vibrate' in navigator) {
      try {
        navigator.vibrate(pattern);
      } catch {}
    }
  }, []);

  // Stop speaking immediately
  const handleStopSpeaking = useCallback(() => {
    AudioService.stopSpeaking();
    if (isStandbyPaused) {
      setOrbState('paused');
    } else {
      setOrbState('idle');
    }
    triggerHaptic(30);
  }, [isStandbyPaused, triggerHaptic]);

  // Pause / Resume Audio State Machine
  const handlePauseStandby = useCallback(() => {
    AudioService.stopSpeaking();
    setIsStandbyPaused(true);
    setOrbState('paused');
    setStatusSubtitle("Paused. Say 'Resume' to continue.");
    triggerHaptic(40);
  }, [triggerHaptic]);

  const handleResumeStandby = useCallback(() => {
    setIsStandbyPaused(false);
    setOrbState('idle');
    setStatusSubtitle("Single-tap: Speak  •  Double-tap: Describe  •  2 fingers: Silence");
    AudioService.playEarcon('ok');
    triggerHaptic([30, 40]);
    const resumeNotice = currentLang === 'hi' ? 'दोबारा शुरू किया गया।' : 'Resumed.';
    setAiResponse(resumeNotice);
    AudioService.speak(
      resumeNotice,
      currentLang,
      undefined,
      () => setOrbState('speak'),
      () => setOrbState('idle')
    );
  }, [currentLang, triggerHaptic]);

  // Toggle Dark/Light Theme with smooth transition
  const handleToggleTheme = useCallback(() => {
    setIsDarkMode((prev) => !prev);
    triggerHaptic(20);
  }, [triggerHaptic]);

  // Trigger web torch if supported
  const setWebTorch = useCallback(async (enabled: boolean) => {
    if (!streamRef.current) return;
    const track = streamRef.current.getVideoTracks()[0];
    if (track && 'applyConstraints' in track) {
      try {
        await (track as any).applyConstraints({
          advanced: [{ torch: enabled }]
        });
      } catch {}
    }
  }, []);

  // Immediate Scene Description (Double Tap)
  const handleDescribeScene = useCallback(async (isReadingText = false) => {
    if (isStandbyPaused) {
      handleResumeStandby();
      return;
    }

    triggerHaptic([50, 70, 50]);
    setOrbState('think');
    const promptText = isReadingText
      ? "Read all text, signs, labels, or numbers visible in this view. If no text is visible, say 'No text visible'."
      : "Describe what is directly in front of me with immediate directional anchors.";
    setStatusSubtitle(isReadingText ? "Reading visible text…" : "Capturing scene snapshot…");

    let capturedDataUrl: string | null = null;
    if (videoRef.current && isCameraActive) {
      capturedDataUrl = VisionAiService.captureFrameFromVideo(videoRef.current);
    }

    try {
      const reply = capturedDataUrl
        ? await VisionAiService.describeScene(capturedDataUrl, currentLang, promptText)
        : await VisionAiService.queryText(promptText, currentLang);

      const cleanedReply = (reply || "")
        .replace(/\[ACTION:[^\]]+\]/gi, '').trim();

      // An empty reply means the model returned nothing usable. Never invent a
      // clear-path claim: a mobility aid must fail loudly, not optimistically.
      if (!cleanedReply) {
        const emptyMsg = unavailableReply(currentLang, VisionAiService.keyAvailability());
        setAiResponse(emptyMsg);
        setOrbState('speak');
        AudioService.playEarcon('error');
        AudioService.speak(emptyMsg, currentLang, undefined, () => setOrbState('speak'), () => setOrbState(isStandbyPaused ? 'paused' : 'idle'));
        return;
      }

      setAiResponse(cleanedReply);
      setOrbState('speak');

      AudioService.speak(
        cleanedReply,
        currentLang,
        undefined,
        () => setOrbState('speak'),
        () => {
          setOrbState('idle');
          triggerHaptic(20);
        }
      );
    } catch {
      // The request FAILED, so we know nothing about the path. The previous
      // message claimed it was open - dangerously optimistic for a blind user.
      const fallback = "Scene description failed. I could not reach the assistant, so I cannot tell you what is ahead. Your path is unverified. Please try again or rely on the glasses reflex.";
      setAiResponse(fallback);
      setOrbState('speak');
      AudioService.playEarcon('error');
      AudioService.speak(fallback, currentLang, undefined, () => setOrbState('speak'), () => setOrbState(isStandbyPaused ? 'paused' : 'idle'));
    }
  }, [isStandbyPaused, currentLang, isCameraActive, triggerHaptic, handleResumeStandby]);

  // Process Action tags cleanly
  const executeAppActions = useCallback((rawReply: string): string => {
    let text = rawReply;

    // 1. Navigation Action: [ACTION:NAVIGATE <destination>] or NAVIGATE_TO: <destination>
    const navRegex = /\[ACTION:NAVIGATE\s+([^\]]+)\]|NAVIGATE_TO:\s*(.+)/i;
    const navMatch = navRegex.exec(rawReply);
    if (navMatch) {
      const dest = (navMatch[1] || navMatch[2] || '').trim();
      text = text.replace(navMatch[0], '').trim();
      setOrbState('confirming');
      triggerHaptic([50, 70, 90]);
      window.open(`https://www.google.com/maps/dir/?api=1&destination=${encodeURIComponent(dest)}&travelmode=walking`, '_blank');
      const notice = currentLang === 'hi'
        ? `${dest} के लिए गूगल मैप्स पर पैदल नेविगेशन शुरू हो रहा है।`
        : `Starting walking navigation to ${dest} on Google Maps.`;
      return text ? `${text} ${notice}` : notice;
    }

    // 2. Pause Action: [ACTION:PAUSE]
    if (/\[ACTION:PAUSE\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:PAUSE\]/i, '').trim();
      handlePauseStandby();
      return text || (currentLang === 'hi' ? 'पॉज़ किया गया। जारी रखने के लिए रेज़्यूम कहें।' : 'Paused. Say resume to continue.');
    }

    // 3. Resume Action: [ACTION:RESUME]
    if (/\[ACTION:RESUME\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:RESUME\]/i, '').trim();
      handleResumeStandby();
      return text || (currentLang === 'hi' ? 'दोबारा शुरू किया गया।' : 'Resumed.');
    }

    // 4. Flashlight Action: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
    if (/\[ACTION:TORCH_?ON\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:TORCH_?ON\]/i, '').trim();
      setWebTorch(true);
      setOrbState('confirming');
      triggerHaptic(50);
    } else if (/\[ACTION:TORCH_?OFF\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:TORCH_?OFF\]/i, '').trim();
      setWebTorch(false);
      setOrbState('confirming');
      triggerHaptic(50);
    }

    // 5. Text Reading Action: [ACTION:READ_TEXT]
    if (/\[ACTION:READ_TEXT\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:READ_TEXT\]/i, '').trim();
      setTimeout(() => handleDescribeScene(true), 400);
      return text || (currentLang === 'hi' ? 'पाठ पढ़ा जा रहा है…' : 'Reading text in view…');
    }

    // 6. Surroundings / Describe Action: [ACTION:DESCRIBE_SCENE]
    if (/\[ACTION:DESCRIBE_SCENE\]/i.test(rawReply)) {
      text = text.replace(/\[ACTION:DESCRIBE_SCENE\]/i, '').trim();
      setTimeout(() => handleDescribeScene(false), 400);
      return text || (currentLang === 'hi' ? 'सामने का दृश्य देखा जा रहा है…' : 'Inspecting scene…');
    }

    // 7. Make Call: [ACTION:CALL:target]
    const callMatch = /\[ACTION:CALL:([^\]]+)\]/i.exec(rawReply);
    if (callMatch) {
      const target = callMatch[1].trim();
      text = text.replace(callMatch[0], '').trim();
      const digits = target.replace(/[^0-9+]/g, '');
      if (digits) {
        window.location.href = `tel:${digits}`;
      }
    }

    // 8. Open App: [ACTION:OPEN_APP:name]
    const openAppMatch = /\[ACTION:OPEN_APP:([^\]]+)\]/i.exec(rawReply);
    if (openAppMatch) {
      const appName = openAppMatch[1].trim().toLowerCase();
      text = text.replace(openAppMatch[0], '').trim();
      if (appName.includes('whatsapp')) {
        window.open('https://api.whatsapp.com', '_blank');
      } else if (appName.includes('map')) {
        window.open('https://maps.google.com', '_blank');
      }
    }

    // Strip any remaining [ACTION:...] tags
    text = text.replace(/\[ACTION:[^\]]+\]/gi, '').trim();
    return text;
  }, [currentLang, triggerHaptic, setWebTorch, handleDescribeScene, handlePauseStandby, handleResumeStandby]);

  // Process text or visual query
  const handleQuery = useCallback(async (queryText: string) => {
    const clean = queryText.trim();
    if (!clean) return;

    triggerHaptic([30, 40, 30]);
    setOrbState('think');
    setStatusSubtitle(`Heard: "${clean}"`);

    // Keep user's explicitly selected language strictly locked; do not flip on quiet speech
    let detectedLang = currentLang;
    const lowerClean = clean.toLowerCase();
    if (lowerClean.includes('switch language to hindi') || lowerClean.includes('speak in hindi')) {
      detectedLang = 'hi';
      setCurrentLang('hi');
    } else if (lowerClean.includes('switch language to english') || lowerClean.includes('speak in english')) {
      detectedLang = 'en';
      setCurrentLang('en');
    } else if (lowerClean.includes('switch language to punjabi')) {
      detectedLang = 'pa';
      setCurrentLang('pa');
    } else if (lowerClean.includes('switch language to bengali')) {
      detectedLang = 'bn';
      setCurrentLang('bn');
    }

    const isVisual = /\b(describe|look|see|holding|in front|ahead|around|path|obstacle|what is|सामने|रास्ता|ਸਾਹਮਣੇ|সামনে)\b/i.test(clean);
    let capturedDataUrl: string | null = null;

    if (isVisual && videoRef.current && isCameraActive) {
      capturedDataUrl = VisionAiService.captureFrameFromVideo(videoRef.current);
    }

    try {
      let reply: string | null = null;
      if (capturedDataUrl) {
        reply = await VisionAiService.describeScene(capturedDataUrl, detectedLang, clean);
      } else {
        reply = await VisionAiService.queryText(clean, detectedLang);
      }

      // Say "I did not catch that" only when a request could actually have been
      // answered. With no key nothing was ever sent, so name that instead.
      const rawReply = reply || unavailableReply(detectedLang, VisionAiService.keyAvailability());

      const finalReply = executeAppActions(rawReply);
      setAiResponse(finalReply);
      setOrbState('speak');

      AudioService.speak(
        finalReply,
        detectedLang,
        undefined,
        () => setOrbState('speak'),
        () => {
          setOrbState(isStandbyPaused ? 'paused' : 'idle');
          triggerHaptic(20);
        }
      );
    } catch {
      // A thrown exception means the request failed to send or receive. That is
      // not unclear speech, and blaming the user here just makes them repeat
      // themselves into an error that will fail the same way again.
      const fallbackMsg = detectedLang === 'hi'
        ? 'माफ़ कीजिए, वह अनुरोध भेजा नहीं जा सका। कृपया दोबारा कोशिश कीजिए।'
        : 'Sorry, that request could not be sent. Please try again.';
      setAiResponse(fallbackMsg);
      setOrbState('speak');
      AudioService.speak(
        fallbackMsg,
        detectedLang,
        undefined,
        () => setOrbState('speak'),
        () => setOrbState('idle')
      );
    }
  }, [currentLang, isCameraActive, isStandbyPaused, triggerHaptic, executeAppActions]);

  // Voice Recognition Start / Stop with 1.5s silence gap buffer and Standby Filter
  const handleStartListening = useCallback(() => {
    if (orbState === 'speak') {
      handleStopSpeaking();
      return;
    }

    if (orbState === 'listen') {
      if (silenceTimerRef.current) {
        clearTimeout(silenceTimerRef.current);
        silenceTimerRef.current = null;
      }
      if (recognitionRef.current) {
        try {
          recognitionRef.current.stop();
        } catch {}
      }
      setOrbState(isStandbyPaused ? 'paused' : 'idle');
      return;
    }

    if (orbState === 'think') return;

    // Start Listening
    triggerHaptic(35);
    AudioService.unlockAudio();
    // NO earcon here on purpose: any sound in the ~300 ms before the
    // recognizer opens steals Android audio focus and kills recognition
    // (the v1/v2 field failure). Haptic + orb state are the cue instead.
    setOrbState('listen');

    const win = typeof window !== 'undefined' ? (window as any) : null;
    const SpeechRecognitionClass = win?.SpeechRecognition || win?.webkitSpeechRecognition;

    if (!SpeechRecognitionClass) {
      // Spoken, never a visual alert: the user may not be able to see a popup.
      // (There is no typed question box in this app, so never claim one.)
      const unsupported = "This browser cannot listen. Voice input needs Chrome, or the BlindSight Android app.";
      setStatusSubtitle(unsupported);
      setAiResponse(unsupported);
      setOrbState('idle');
      AudioService.playEarcon('error');
      AudioService.speak(unsupported, currentLang);
      return;
    }

    try {
      const recog = new SpeechRecognitionClass();
      // One tap captures one utterance. Continuous browser recognition would
      // keep the microphone alive after the user finished and would make the
      // page listen without being asked again.
      recog.continuous = false;
      recog.interimResults = true;

      const langConfig = LANGUAGES[currentLang] || LANGUAGES.en;
      recog.lang = langConfig.speechLang;

      let accumulated = '';

      const finalizeAndSend = () => {
        if (silenceTimerRef.current) {
          clearTimeout(silenceTimerRef.current);
          silenceTimerRef.current = null;
        }
        try {
          recog.stop();
        } catch {}

        const phrase = accumulated.trim();
        if (phrase) {
          if (isStandbyPaused) {
            // Check if resume intent was spoken while in STANDBY_PAUSED
            if (/\b(?:resume|continue|start|chalo|shuru\s*karo|wake\s*up|unpause|shuru|chal)\b/i.test(phrase)) {
              handleResumeStandby();
            }
            return;
          }
          handleQuery(phrase);
        } else {
          setOrbState(isStandbyPaused ? 'paused' : 'idle');
          // "I listened, I heard nothing" - without this the user cannot tell
          // whether the mic worked at all.
          AudioService.playEarcon('tick');
        }
      };

      recog.onstart = () => {
        setOrbState('listen');
        setStatusSubtitle(isStandbyPaused ? "Listening for 'Resume'..." : "Listening to you… Speak your question.");
      };

      recog.onresult = (ev: any) => {
        let interim = '';
        for (let i = ev.resultIndex; i < ev.results.length; ++i) {
          const trans = ev.results[i][0].transcript;
          if (ev.results[i].isFinal) {
            accumulated += ' ' + trans;
          } else {
            interim += trans;
          }
        }
        const full = (accumulated + ' ' + interim).trim();
        if (full) {
          setStatusSubtitle(`Listening: "${full}"`);
          // 1.5s Silence Gap Buffer
          if (silenceTimerRef.current) clearTimeout(silenceTimerRef.current);
          silenceTimerRef.current = window.setTimeout(() => {
            finalizeAndSend();
          }, 1500);
        }
      };

      recog.onerror = (ev: any) => {
        if (silenceTimerRef.current) clearTimeout(silenceTimerRef.current);
        setOrbState(isStandbyPaused ? 'paused' : 'idle');
        const code = String(ev?.error || '');
        // 'no-speech' just means silence: a short tick is enough, no nagging.
        if (code === 'no-speech' || code === 'aborted') {
          AudioService.playEarcon('tick');
          return;
        }
        let msg: string;
        if (code === 'not-allowed' || code === 'service-not-allowed') {
          msg = "Microphone permission is blocked. Allow the microphone in your browser settings, then tap again.";
        } else if (code === 'network') {
          msg = "Speech service could not be reached. Listening needs internet. Check your connection and tap again.";
        } else if (code === 'audio-capture') {
          msg = "No microphone was found. Connect one and tap again.";
        } else {
          msg = "Microphone error. Tap again to retry.";
        }
        setStatusSubtitle(msg);
        setAiResponse(msg);
        AudioService.playEarcon('error');
        AudioService.speak(msg, currentLang);
      };

      recog.onend = () => {
        if (recognitionRef.current) {
          if (accumulated.trim()) {
            finalizeAndSend();
          } else {
            setOrbState(isStandbyPaused ? 'paused' : 'idle');
            AudioService.playEarcon('tick');
          }
        }
      };

      recognitionRef.current = recog;
      recog.start();
    } catch {
      setOrbState(isStandbyPaused ? 'paused' : 'idle');
      const startFail = "I could not start listening. Tap again to retry.";
      setStatusSubtitle(startFail);
      AudioService.playEarcon('error');
      AudioService.speak(startFail, currentLang);
    }
  }, [orbState, currentLang, isStandbyPaused, handleStopSpeaking, handleQuery, handleResumeStandby, triggerHaptic]);

  // Touch & Blind Ergonomics Gesture Dispatcher
  const handleTouchStart = (e: React.TouchEvent) => {
    // Two-finger tap: instantly silence speech
    if (e.touches.length >= 2) {
      e.preventDefault();
      if (singleTapTimerRef.current) {
        clearTimeout(singleTapTimerRef.current);
        singleTapTimerRef.current = null;
      }
      lastTapTimeRef.current = 0;
      handleStopSpeaking();
    }
  };

  const handlePadTap = () => {
    if (isStandbyPaused) {
      handleResumeStandby();
      return;
    }

    const now = Date.now();
    if (now - lastTapTimeRef.current < 380) {
      // Double-tap detected: describe scene immediately!
      if (singleTapTimerRef.current) {
        clearTimeout(singleTapTimerRef.current);
        singleTapTimerRef.current = null;
      }
      lastTapTimeRef.current = 0;
      handleDescribeScene(false);
    } else {
      // Single tap: start delayed timer for talk
      lastTapTimeRef.current = now;
      if (singleTapTimerRef.current) {
        clearTimeout(singleTapTimerRef.current);
      }
      singleTapTimerRef.current = window.setTimeout(() => {
        handleStartListening();
        singleTapTimerRef.current = null;
      }, 340);
    }
  };

  const stateHeadline = {
    idle: 'Tap Lower Glass to Talk',
    listen: 'Listening to you…',
    think: 'Thinking…',
    speak: 'BlindSight Guiding…',
    confirming: 'Understood',
    caution: 'Caution',
    paused: 'Paused (Standby)'
  }[orbState];

  const canvasBackground = isDarkMode ? '#060B14' : '#EAF2FF';
  const textPrimaryColor = isDarkMode ? '#FFFFFF' : '#0F172A';
  const textSecondaryColor = isDarkMode ? '#94A3B8' : '#475569';

  return (
    <div
      style={{
        backgroundColor: canvasBackground,
        color: textPrimaryColor,
        minHeight: '100dvh',
        width: '100vw',
        display: 'flex',
        flexDirection: 'column',
        alignItems: 'center',
        justifyContent: 'space-between',
        overflow: 'hidden',
        userSelect: 'none',
        transition: 'background-color 0.4s ease, color 0.4s ease',
        fontFamily: 'Inter, system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif'
      }}
      onTouchStart={handleTouchStart}
    >
      {/* =================================================================
          1. TOP HEADER: Functional Connection Chips & Animated Theme Switch
          ================================================================= */}
      <header
        style={{
          width: '100%',
          maxWidth: 640,
          padding: '12px 20px 6px 20px',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          zIndex: 20
        }}
      >
        {/* Left: Functional Real-world Chips ONLY */}
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          {/* Glasses Connection Chip */}
          <div
            onClick={() => {
              // Honest report of what this page can actually verify. It cannot
              // see the glasses' radio; it can see the Pi and its frame age. The
              // glasses use laser time-of-flight sensors, not radar.
              const report =
                edgeLink === 'live'
                  ? `The Pi gateway is live. The last camera frame arrived ${Math.round(edgeFrameAge)} seconds ago. Your laser distance sensors warn you independently of this screen.`
                  : edgeLink === 'nofeed'
                  ? 'The Pi gateway answered, but no camera frame has arrived. Check that the glasses camera is powered and on the same network.'
                  : edgeLink === 'unknown'
                  ? 'Still checking the Pi gateway.'
                  : 'Cannot reach the Pi gateway, so there is no camera feed here. The phone camera fallback is active.';
              setAiResponse(report);
              AudioService.speak(report, currentLang);
              triggerHaptic(30);
            }}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 7,
              background: isGlassesConnected
                ? 'linear-gradient(135deg, #1E6FFF 0%, #00D2FF 100%)'
                : isDarkMode
                ? 'rgba(10, 25, 52, 0.65)'
                : 'rgba(255, 255, 255, 0.75)',
              backdropFilter: 'blur(28px) saturate(180%)',
              WebkitBackdropFilter: 'blur(28px) saturate(180%)',
              border: '1px solid rgba(255, 255, 255, 0.22)',
              borderRadius: 20,
              padding: '7px 13px',
              fontSize: 12,
              fontWeight: 700,
              cursor: 'pointer',
              color: isGlassesConnected ? '#FFFFFF' : textSecondaryColor
            }}
            role="button"
            tabIndex={0}
            aria-label={`Pi gateway status: ${edgeLink === 'live' ? `camera feed live, last frame ${Math.round(edgeFrameAge)} seconds ago` : edgeLink === 'nofeed' ? 'reachable, no camera feed' : edgeLink === 'unknown' ? 'checking' : 'offline'}`}
          >
            <span
              style={{
                width: 7,
                height: 7,
                borderRadius: '50%',
                backgroundColor: isGlassesConnected ? '#00D2FF' : '#64748B'
              }}
            />
            <span>
              {edgeLink === 'live'
                ? `Camera feed live · ${Math.round(edgeFrameAge)}s`
                : edgeLink === 'nofeed'
                ? 'Edge reachable · no feed'
                : edgeLink === 'unknown'
                ? 'Checking edge…'
                : 'Edge offline'}
            </span>
          </div>

          {/* Active Sensor Source Chip */}
          <div
            onClick={() => setIsCameraActive((prev) => !prev)}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 6,
              background: isDarkMode ? 'rgba(10, 25, 52, 0.65)' : 'rgba(255, 255, 255, 0.75)',
              backdropFilter: 'blur(28px) saturate(180%)',
              WebkitBackdropFilter: 'blur(28px) saturate(180%)',
              border: '1px solid rgba(255, 255, 255, 0.22)',
              borderRadius: 20,
              padding: '7px 12px',
              fontSize: 11,
              fontWeight: 600,
              color: textSecondaryColor,
              cursor: 'pointer'
            }}
            role="button"
            tabIndex={0}
            aria-label="Active sensor camera source"
          >
            <Camera size={14} color="#1E6FFF" />
            <span>{isCameraActive ? 'Back Camera' : 'Camera Off'}</span>
          </div>
        </div>

        {/* Right Action Icons: Mic Indicator Dot, Animated Spring Theme Switch, APK QR */}
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          {/* Subtle Mic Audio Indicator Dot */}
          <span
            style={{
              width: 9,
              height: 9,
              borderRadius: '50%',
              backgroundColor: orbState === 'listen' ? '#00D2FF' : '#334155',
              transition: 'background-color 0.25s ease'
            }}
            title={orbState === 'listen' ? 'Mic Active' : 'Mic Standby'}
          />

          {orbState === 'speak' && (
            <button
              type="button"
              onClick={handleStopSpeaking}
              style={{
                width: 34,
                height: 34,
                borderRadius: '50%',
                backgroundColor: 'rgba(239, 68, 68, 0.2)',
                border: '1px solid #EF4444',
                color: '#EF4444',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                cursor: 'pointer'
              }}
              aria-label="Silence audio"
            >
              <VolumeX size={17} />
            </button>
          )}

          {/* Animated Spring Physics Theme Switch */}
          <div
            onClick={handleToggleTheme}
            style={{
              width: 48,
              height: 28,
              borderRadius: 14,
              backgroundColor: isDarkMode ? '#0F2752' : '#C7DEFF',
              border: '1px solid rgba(255, 255, 255, 0.25)',
              padding: 2,
              display: 'flex',
              alignItems: 'center',
              cursor: 'pointer',
              position: 'relative'
            }}
            role="button"
            tabIndex={0}
            aria-label="Toggle Dark and Light theme"
          >
            <div
              style={{
                width: 24,
                height: 24,
                borderRadius: '50%',
                backgroundColor: '#1E6FFF',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                transform: isDarkMode ? 'translateX(20px)' : 'translateX(0px)',
                transition: 'transform 0.35s cubic-bezier(0.34, 1.56, 0.64, 1)'
              }}
            >
              {isDarkMode ? <Moon size={13} color="#FFFFFF" /> : <Sun size={13} color="#FFFFFF" />}
            </div>
          </div>

          {/* Glasses camera (edge server) trigger */}
          <button
            type="button"
            onClick={() => setIsEdgeCamOpen(true)}
            aria-label="Open glasses camera view"
            style={{
              width: 34,
              height: 34,
              borderRadius: '50%',
              backgroundColor: isDarkMode ? 'rgba(10, 25, 52, 0.65)' : 'rgba(255, 255, 255, 0.75)',
              border: '1px solid rgba(255, 255, 255, 0.22)',
              color: textSecondaryColor,
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              cursor: 'pointer',
              marginRight: 8,
            }}
          >
            <Video size={15} />
          </button>

          {/* APK QR Modal trigger */}
          <button
            type="button"
            onClick={() => setIsQrModalOpen(true)}
            style={{
              width: 34,
              height: 34,
              borderRadius: '50%',
              backgroundColor: isDarkMode ? 'rgba(10, 25, 52, 0.65)' : 'rgba(255, 255, 255, 0.75)',
              border: '1px solid rgba(255, 255, 255, 0.22)',
              color: textSecondaryColor,
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              cursor: 'pointer'
            }}
            aria-label="Download BlindSight Android APK"
          >
            <Smartphone size={16} />
          </button>
        </div>
      </header>

      {/* =================================================================
          2. TOP 40%: VIEWPORT HUD (TRUE LIQUID GLASS)
          ================================================================= */}
      <section
        style={{
          width: '100%',
          maxWidth: 600,
          height: '24vh',
          minHeight: 140,
          maxHeight: 190,
          margin: '2px 16px',
          padding: '0 16px',
          boxSizing: 'border-box',
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'center',
          position: 'relative'
        }}
        aria-label="Camera Viewport HUD"
      >
        <div
          style={{
            width: '100%',
            height: '100%',
            borderRadius: 32,
            overflow: 'hidden',
            position: 'relative',
            background: isDarkMode
              ? 'linear-gradient(135deg, rgba(255, 255, 255, 0.18) 0%, rgba(255, 255, 255, 0.03) 100%), rgba(8, 20, 44, 0.65)'
              : 'linear-gradient(135deg, rgba(255, 255, 255, 0.8) 0%, rgba(255, 255, 255, 0.3) 100%), rgba(234, 242, 255, 0.75)',
            boxShadow: 'inset 0 1px 1px 0 rgba(255, 255, 255, 0.35), inset 0 -1px 2px 0 rgba(0, 0, 0, 0.4), 0 20px 50px rgba(0, 0, 0, 0.4)',
            backdropFilter: 'blur(40px) saturate(210%)',
            WebkitBackdropFilter: 'blur(40px) saturate(210%)',
            border: '1px solid rgba(255, 255, 255, 0.22)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center'
          }}
        >
          {isCameraActive ? (
            <video
              ref={videoRef}
              playsInline
              muted
              autoPlay
              style={{
                width: '100%',
                height: '100%',
                objectFit: 'cover',
                display: 'block'
              }}
            />
          ) : (
            <div
              style={{
                display: 'flex',
                flexDirection: 'column',
                alignItems: 'center',
                gap: 8,
                color: textSecondaryColor
              }}
            >
              <Video size={28} color="#1E6FFF" />
              <span style={{ fontSize: 13, fontWeight: 700, letterSpacing: 0.5, color: '#1E6FFF' }}>
                Back Camera Inactive
              </span>
              <span style={{ fontSize: 11, fontWeight: 500, color: textSecondaryColor }}>
                Tap camera icon to activate video stream
              </span>
            </div>
          )}

          {/* Liquid HUD Overlay Ribbon */}
          <div
            style={{
              position: 'absolute',
              top: 10,
              left: 12,
              display: 'flex',
              alignItems: 'center',
              gap: 6,
              backgroundColor: isDarkMode ? 'rgba(6, 11, 20, 0.8)' : 'rgba(234, 242, 255, 0.85)',
              backdropFilter: 'blur(12px)',
              borderRadius: 12,
              padding: '4px 10px',
              fontSize: 10,
              fontWeight: 700,
              letterSpacing: 0.8,
              color: isCameraActive ? '#00D2FF' : textSecondaryColor,
              border: '1px solid rgba(255, 255, 255, 0.15)'
            }}
          >
            <span
              style={{
                width: 6,
                height: 6,
                borderRadius: '50%',
                backgroundColor: isCameraActive ? '#00D2FF' : '#64748b'
              }}
            />
            {isCameraActive ? 'UPRIGHT 640x480' : 'STANDBY'}
          </div>
        </div>
      </section>

      {/* =================================================================
          3. CENTER: ANIMATED ALLY SMILEY COMPANION FACE
          ================================================================= */}
      <main
        style={{
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'center',
          flex: '0 0 auto',
          padding: '2px 0'
        }}
      >
        <AllyFaceOrb
          state={orbState}
          onClick={handlePadTap}
          size={215}
          isDarkMode={isDarkMode}
        />
      </main>

      {/* =================================================================
          4. BOTTOM 50%: MASSIVE TACTILE TOUCH GLASS SURFACE
          ================================================================= */}
      <section
        onClick={handlePadTap}
        style={{
          width: '100%',
          maxWidth: 640,
          flex: '1 1 auto',
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'space-between',
          background: isDarkMode
            ? 'linear-gradient(135deg, rgba(255, 255, 255, 0.18) 0%, rgba(255, 255, 255, 0.03) 100%), rgba(8, 20, 44, 0.65)'
            : 'linear-gradient(135deg, rgba(255, 255, 255, 0.85) 0%, rgba(255, 255, 255, 0.35) 100%), rgba(234, 242, 255, 0.80)',
          boxShadow: 'inset 0 1px 1px 0 rgba(255, 255, 255, 0.35), inset 0 -1px 2px 0 rgba(0, 0, 0, 0.4), 0 20px 50px rgba(0, 0, 0, 0.5)',
          backdropFilter: 'blur(40px) saturate(210%)',
          WebkitBackdropFilter: 'blur(40px) saturate(210%)',
          borderTop: '1px solid rgba(255, 255, 255, 0.22)',
          borderTopLeftRadius: 32,
          borderTopRightRadius: 32,
          padding: '22px 20px',
          boxSizing: 'border-box',
          cursor: 'pointer',
          touchAction: 'manipulation'
        }}
        role="button"
        tabIndex={0}
        aria-label={`Tactile Talk and Sense surface. Current state: ${stateHeadline}. Single tap to speak, double tap to describe scene, or tap with two fingers to silence.`}
        onKeyDown={(e) => {
          if (e.key === ' ' || e.key === 'Enter') {
            e.preventDefault();
            handlePadTap();
          }
        }}
      >
        <div style={{ textAlign: 'center', maxWidth: 540 }}>
          {/* Big State Heading (26px–30px) */}
          <h1
            style={{
              fontSize: '1.75rem',
              fontWeight: 800,
              margin: '0 0 10px 0',
              color:
                orbState === 'caution'
                  ? '#EF4444'
                  : orbState === 'paused'
                  ? '#64748B'
                  : orbState === 'confirming'
                  ? '#00D2FF'
                  : orbState === 'listen'
                  ? '#00D2FF'
                  : textPrimaryColor
            }}
          >
            {stateHeadline}
          </h1>

          {/* Spoken Guidance / AI Response */}
          <p
            role="status"
            aria-live="polite"
            aria-atomic="true"
            style={{
              fontSize: '1.3rem',
              fontWeight: 500,
              lineHeight: 1.45,
              color: textPrimaryColor,
              margin: 0,
              padding: '0 8px'
            }}
          >
            "{aiResponse}"
          </p>
        </div>

        {/* Blind Ergonomics Gesture Hint Pill */}
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 8,
            backgroundColor: isDarkMode ? 'rgba(6, 11, 20, 0.8)' : 'rgba(234, 242, 255, 0.85)',
            border: '1px solid rgba(255, 255, 255, 0.18)',
            borderRadius: 18,
            padding: '8px 16px',
            fontSize: 12,
            fontWeight: 600,
            color: textSecondaryColor
          }}
        >
          <Volume2 size={15} color="#1E6FFF" />
          <span>{statusSubtitle}</span>
        </div>
      </section>

      {/* APK QR Modal */}
      {isQrModalOpen && (
        <ApkQrModal isOpen={isQrModalOpen} onClose={() => setIsQrModalOpen(false)} />
      )}

      {/* Glasses camera (edge server) modal */}
      {isEdgeCamOpen && (
        <EdgeCameraModal
          isOpen={isEdgeCamOpen}
          onClose={() => setIsEdgeCamOpen(false)}
          isDarkMode={isDarkMode}
        />
      )}
    </div>
  );
};
