import { CompanionStateService, LANGUAGES } from './companionState';
import { LanguageCode } from '../types';
import { AssistantBrain } from './assistantBrain';
import { ReflexService } from './reflexService';

export interface VisionResult {
  reply: string;
  ok: boolean;
  reason?: string;
  imageAttached?: boolean;
}

/**
 * Why the Raspberry Pi gateway did not produce an answer.
 *
 * These are kept apart because they need saying differently. 'unreachable' is a
 * network fault the user might fix by checking the Pi; 'blocked' is a browser rule
 * that retrying can never overcome; 'answered-without-looking' is the gateway
 * answering a question about the path ahead without a frame to look at, which must
 * never be spoken as though it had seen anything.
 */
export type GatewayOutcome =
  | 'not-tried'
  | 'ok'
  | 'unset'
  | 'blocked'
  | 'unreachable'
  | 'gateway-has-no-key'
  | 'gateway-declined'
  | 'gateway-engine-missing'
  | 'answered-without-looking'
  | 'auth-failed'
  | 'rate-limited'
  | 'empty';

export class VisionAiService {
  private static lastCapturedFrame: string | null = null;

  static setLatestFrame(dataUrl: string): void {
    this.lastCapturedFrame = dataUrl;
  }

  static getLatestFrame(): string | null {
    return this.lastCapturedFrame;
  }

  static getGeminiApiKey(): string {
    const envKey = (import.meta as any).env?.VITE_GEMINI_API_KEY || (import.meta as any).env?.GEMINI_API_KEY || "";
    if (envKey && String(envKey).trim()) return String(envKey).trim();
    if (typeof window !== 'undefined') {
      const stored = localStorage.getItem('blindsight_gemini_api_key');
      if (stored && stored.trim()) return stored.trim();
    }
    return '';
  }

  static setGeminiApiKey(key: string): void {
    if (typeof window !== 'undefined') {
      localStorage.setItem('blindsight_gemini_api_key', key.trim());
    }
  }

  static getGroqApiKey(): string {
    if (typeof window !== 'undefined') {
      const stored = localStorage.getItem('blindsight_groq_api_key');
      if (stored && stored.trim()) return stored.trim();
    }
    const envKey = (import.meta as any).env?.VITE_GROQ_API_KEY || (import.meta as any).env?.GROQ_API_KEY;
    return (envKey && String(envKey).trim()) || '';
  }

  static setGroqApiKey(key: string): void {
    if (typeof window !== 'undefined') {
      localStorage.setItem('blindsight_groq_api_key', key.trim());
    }
  }

  /**
   * Whether any key is available at all, so a caller can tell "nothing was ever
   * sent" apart from "the service was asked and returned nothing".
   *
   * Both direct paths below return null immediately when their key is blank, and
   * in this web app that is the normal state: the two setters above have no
   * caller anywhere in src, there is no key-entry field in the UI, and the
   * deployed build has no VITE_GROQ_API_KEY - Vercel inlines that into the public
   * bundle, which is exactly where a key must not live. So a null reply here is
   * almost never the user mumbling, and reporting it as such sends them back to
   * repeat a question that could not have been answered.
   */
  static keyAvailability(): 'gemini' | 'groq' | 'gateway' | 'none' {
    if (this.getGeminiApiKey()) return 'gemini';
    if (this.getGroqApiKey()) return 'groq';
    // No credential in the browser, but a Pi the user has pointed this app at can
    // still answer using the key it holds. 'gateway' therefore means "there is a
    // path that could work", and a failure after that should be explained from
    // lastGateway() rather than as a missing key.
    if (this.gatewayStatus() === 'configured') return 'gateway';
    return 'none';
  }

  // ------------------------------------------------- Raspberry Pi gateway path
  /**
   * The gateway the Pi runs. This is the only path that can work in the deployed
   * web app, because it is the only one that does not need a key in the browser:
   * the credential stays on the Pi and the phone sends the question instead.
   *
   * Same storage key as EdgeCameraModal, so an address saved in the camera modal
   * also enables answers. There is deliberately NO default address here even
   * though App.tsx's health probe falls back to 192.168.1.100: a GET to a guessed
   * host is harmless, but POSTing someone's spoken question and camera frame to an
   * address nobody configured would send it to whatever device happens to answer
   * on their network. Asking is different from probing, so asking needs an
   * address the user actually typed.
   */
  private static readonly EDGE_URL_KEY = 'blindsight_edge_url';
  /**
   * The gateway's optional BLINDSIGHT_API_TOKEN, saved by the camera modal.
   * Read from localStorage only - never from a VITE_ build variable, because Vite
   * inlines those into the public JavaScript bundle and anyone could read the
   * token out of the deployed site.
   */
  private static readonly EDGE_TOKEN_KEY = 'blindsight_edge_token';
  private static readonly GATEWAY_TIMEOUT_MS = 20000;

  /** Why the last gateway attempt did not produce an answer, for honest wording. */
  private static lastGatewayOutcome: GatewayOutcome = 'not-tried';
  static lastGateway(): GatewayOutcome {
    return this.lastGatewayOutcome;
  }

  static getGatewayUrl(): string {
    const envUrl = (import.meta as any).env?.VITE_EDGE_URL;
    if (envUrl && String(envUrl).trim()) return String(envUrl).trim().replace(/\/+$/, '');
    if (typeof window !== 'undefined') {
      const stored = localStorage.getItem(this.EDGE_URL_KEY);
      if (stored && stored.trim()) return stored.trim().replace(/\/+$/, '');
    }
    return '';
  }

  /**
   * 'unset' - no address saved. 'blocked' - the page is HTTPS and the gateway is
   * HTTP, which the browser forbids, so the request can never be sent. That is the
   * state of the Vercel-hosted app against a home Pi, and it is not something the
   * user can fix by retrying, so saying "please try again" would be a lie.
   */
  static getGatewayToken(): string {
    if (typeof window === 'undefined') return '';
    const stored = localStorage.getItem(this.EDGE_TOKEN_KEY);
    return (stored || '').trim();
  }

  static gatewayStatus(): 'unset' | 'blocked' | 'configured' {
    const url = this.getGatewayUrl();
    if (!url) return 'unset';
    if (typeof window !== 'undefined'
        && window.location.protocol === 'https:'
        && url.startsWith('http://')) {
      return 'blocked';
    }
    return 'configured';
  }

  /**
   * Ask the Pi to answer, using the key the Pi holds.
   *
   * Returns null whenever there is nothing trustworthy to say. The important case
   * is not a network error: the gateway answers 200 with a reply even when it had
   * no frame to look at, and for a blind pedestrian a confident description of a
   * scene nobody examined is worse than silence. So a reply is only returned when
   * the gateway says it was actually looking - either it attached an image, or the
   * question was not about the scene in the first place.
   */
  static async queryGateway(
    prompt: string,
    langCode: LanguageCode,
    imageDataUrl?: string | null,
  ): Promise<string | null> {
    if (this.gatewayStatus() !== 'configured') {
      this.lastGatewayOutcome = this.gatewayStatus() === 'blocked' ? 'blocked' : 'unset';
      return null;
    }
    const base = this.getGatewayUrl();
    const askedAboutScene = Boolean(imageDataUrl);
    const ctrl = new AbortController();
    const timer = window.setTimeout(() => ctrl.abort(), this.GATEWAY_TIMEOUT_MS);
    try {
      const token = this.getGatewayToken();
      const res = await fetch(`${base}/api/chat`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          // Sent only when the visitor saved one. A gateway with no token ignores
          // the header, so this is safe to include unconditionally when present.
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
        },
        // lang is what the gateway replies in; image may be a data URL, which
        // /api/chat strips the prefix from itself.
        body: JSON.stringify({ prompt, lang: langCode, image: imageDataUrl || '' }),
        cache: 'no-store',
        signal: ctrl.signal,
      });
      window.clearTimeout(timer);
      const data = await res.json().catch(() => null);

      // Distinct from a refusal: the gateway is there and protecting itself, so the
      // fix is a token, not a reboot.
      if (res.status === 401) {
        this.lastGatewayOutcome = 'auth-failed';
        return null;
      }
      if (res.status === 429) {
        this.lastGatewayOutcome = 'rate-limited';
        return null;
      }
      if (res.status === 503 && data?.error === 'no_groq_key') {
        this.lastGatewayOutcome = 'gateway-has-no-key';
        return null;
      }
      if (!res.ok) {
        this.lastGatewayOutcome = 'gateway-declined';
        return null;
      }
      // ok:false means the gateway's own assistant engine is not loaded. It says
      // so honestly, but that is a configuration fault on the Pi, not an answer.
      if (data && data.ok === false) {
        this.lastGatewayOutcome = 'gateway-engine-missing';
        return null;
      }
      // The safety-critical refusal. We sent a frame, or the question was about
      // what is ahead, and the gateway reports it answered without attaching one.
      if (askedAboutScene && data && data.image_attached === false) {
        this.lastGatewayOutcome = 'answered-without-looking';
        return null;
      }
      const reply = String(data?.reply || '').trim();
      if (!reply) {
        this.lastGatewayOutcome = 'empty';
        return null;
      }
      this.lastGatewayOutcome = 'ok';
      return reply;
    } catch {
      window.clearTimeout(timer);
      this.lastGatewayOutcome = 'unreachable';
      return null;
    }
  }

  /**
   * Answer a typed or spoken question that is not about a captured frame.
   *
   * Same order as describeScene, minus the image. This exists because two call
   * sites in App.tsx called queryGroqDirect directly, which returns null on its
   * first line whenever the browser has no key - so a question that the Pi could
   * perfectly well answer never reached it.
   */
  static async queryText(prompt: string, langCode: LanguageCode): Promise<string | null> {
    const geminiReply = await this.queryGeminiDirect(prompt, null, langCode);
    if (geminiReply) return geminiReply;
    const groqReply = await this.queryGroqDirect(prompt, langCode);
    if (groqReply) return groqReply;
    return await this.queryGateway(prompt, langCode);
  }

  /**
   * Describes visual scene using Gemini multimodal vision with Groq fallback
   */
  static async describeScene(imageDataUrl: string, langCode: LanguageCode, customPrompt?: string): Promise<string | null> {
    const prompt = customPrompt || (langCode === 'hi'
      ? 'आगे क्या दिख रहा है? बाधाओं और रास्ते का स्पष्ट 1-2 वाक्यों में वर्णन करें।'
      : 'Describe what is directly in front of the user in 1-2 clear, spatial sentences focusing on immediate obstacles, ground level, and clear walking paths.');
    const geminiReply = await this.queryGeminiDirect(prompt, imageDataUrl, langCode);
    if (geminiReply) return geminiReply;
    const groqReply = await this.queryGroqDirect(prompt, langCode, imageDataUrl);
    if (groqReply) return groqReply;
    // No key in the browser, which is the normal state of this app. The gateway is
    // the path that can still work, and the only one that never puts a credential
    // in a public bundle.
    return await this.queryGateway(prompt, langCode, imageDataUrl);
  }

  /**
   * Directly queries Groq ultra-fast 120B parameter model
   */
  static async queryGroqDirect(prompt: string, langCode: LanguageCode, imageDataUrl?: string | null): Promise<string | null> {
    const key = this.getGroqApiKey();
    if (!key) return null;

    const langName = langCode === 'hi' ? 'Hindi' : langCode === 'pa' ? 'Punjabi' : langCode === 'bn' ? 'Bengali' : 'English';
    const sysPrompt = `You are BlindSight, a warm, observant, and dependable visual guide for a visually impaired user.

LANGUAGE CONSISTENCY & RECOVERY:
- The user's active session language is strictly: ${langName}.
- ALWAYS respond strictly in ${langName}.
- NEVER translate or switch languages when user input is quiet, whispered, or muffled.
- If user input is muffled, completely ambiguous, or incomprehensible, say strictly:
  ${langCode === 'hi' ? '"माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?"' : '"Sorry, I\'m not clear. Can you speak again?"'}
- Speak at a natural, lively conversational speed.
- Never lecture the user about language rules or list supported languages.
- Keep observations clear, spatial, and conversational. Describe immediate surroundings, distances, and visible text naturally.
- Absolutely no robotic lists, bullets, markdown asterisks, or emojis.

APP CONTROL COMMAND TOKENS:
Append actions cleanly when requested:
- Pause playback and enter standby: [ACTION:PAUSE]
- Resume active conversation: [ACTION:RESUME]
- Open settings: [ACTION:GO_TO_SETTINGS]
- Return to home: [ACTION:GO_TO_HOME]
- Toggle flashlight: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
- Switch lens: [ACTION:SWITCH_CAMERA]
- Read text: [ACTION:READ_TEXT]
- Walking navigation: [ACTION:NAVIGATE <destination>]
- Set Alarm: [ACTION:SET_ALARM:hour:minute:label]
- Set Timer: [ACTION:SET_TIMER:seconds:label]
- Make Call: [ACTION:CALL:number_or_name]
- Set Reminder: [ACTION:SET_REMINDER:text]
- Open App: [ACTION:OPEN_APP:name]`;

    const models = ['openai/gpt-oss-120b', 'qwen/qwen3.8-27b', 'openai/gpt-oss-20b'];
    for (const model of models) {
      try {
        const ctrl = new AbortController();
        const timeout = setTimeout(() => ctrl.abort(), 6000);

        let messages: any[];
        if (imageDataUrl && model === 'qwen/qwen3.8-27b') {
          const base64 = imageDataUrl.includes(',') ? imageDataUrl.split(',')[1] : imageDataUrl;
          messages = [
            { role: 'system', content: sysPrompt },
            {
              role: 'user',
              content: [
                { type: 'text', text: prompt },
                { type: 'image_url', image_url: { url: `data:image/jpeg;base64,${base64}` } }
              ]
            }
          ];
        } else {
          messages = [
            { role: 'system', content: sysPrompt },
            { role: 'user', content: prompt }
          ];
        }

        const t0 = performance.now();
        const res = await fetch('https://api.groq.com/openai/v1/chat/completions', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Authorization': `Bearer ${key}`
          },
          body: JSON.stringify({
            model,
            messages,
            temperature: 0.2,
            max_tokens: 40
          }),
          signal: ctrl.signal
        });
        clearTimeout(timeout);
        if (res.ok) {
          const data = await res.json();
          const content = data?.choices?.[0]?.message?.content?.trim();
          const latency = Math.round(performance.now() - t0);
          if (content) {
            // 0 tokens: Groq's reply is not inspected for usage here, and a made-up
            // number would be presented to the user as a measurement.
            ReflexService.recordCapture(latency, imageDataUrl ? Math.round(imageDataUrl.length * 0.75) : 800, 0, `Groq ${model}`);
            return content;
          }
        }
      } catch (e) {
        console.warn('Groq direct query attempt notice:', e);
      }
    }
    return null;
  }

  /**
   * Captures a single image frame from an active video element
   * with automatic 90-degree matrix rotation check and 640x480 (0.65 quality) downscale.
   */
  static captureFrameFromVideo(videoEl: HTMLVideoElement, forceRotate90?: boolean): string | null {
    try {
      if (!videoEl.videoWidth || !videoEl.videoHeight) return null;
      const canvas = document.createElement('canvas');
      
      const isScreenPortrait = typeof window !== 'undefined' ? window.innerHeight > window.innerWidth : true;
      const isVideoLandscape = videoEl.videoWidth > videoEl.videoHeight;
      const shouldRotate = forceRotate90 ?? (isScreenPortrait && isVideoLandscape);

      const targetWidth = 640;
      const targetHeight = 480;

      if (shouldRotate) {
        // Rotates landscape sensor feed to upright portrait frame
        canvas.width = targetHeight; // 480
        canvas.height = targetWidth; // 640
        const ctx = canvas.getContext('2d');
        if (!ctx) return null;
        ctx.translate(canvas.width / 2, canvas.height / 2);
        ctx.rotate((90 * Math.PI) / 180);
        ctx.drawImage(videoEl, -targetWidth / 2, -targetHeight / 2, targetWidth, targetHeight);
      } else {
        canvas.width = targetWidth;
        canvas.height = targetHeight;
        const ctx = canvas.getContext('2d');
        if (!ctx) return null;
        ctx.drawImage(videoEl, 0, 0, targetWidth, targetHeight);
      }

      // Strict 640x480 JPEG (0.65 quality)
      const dataUrl = canvas.toDataURL('image/jpeg', 0.65);
      this.lastCapturedFrame = dataUrl;
      return dataUrl;
    } catch {
      return null;
    }
  }

  /**
   * Directly queries Google Gemini Multimodal API with strict parameters:
   * maxOutputTokens: 40, temperature: 0.2
   */
  static async queryGeminiDirect(
    prompt: string,
    imageDataUrl: string | null,
    langCode: LanguageCode,
    isVisionQuery: boolean = false
  ): Promise<string | null> {
    const key = this.getGeminiApiKey();
    if (!key) return null;

    try {
      const parts: any[] = [];
      const langName = langCode === 'hi' ? 'Hindi' : langCode === 'pa' ? 'Punjabi' : langCode === 'bn' ? 'Bengali' : 'English';
      const sysInstruction = `You are BlindSight, a warm, observant, and dependable visual guide for a visually impaired user.

LANGUAGE CONSISTENCY & RECOVERY:
- The user's active session language is strictly: ${langName}.
- ALWAYS respond strictly in ${langName}.
- NEVER translate or switch languages when user input is quiet, whispered, or muffled.
- If user input is muffled, completely ambiguous, or incomprehensible, say strictly:
  ${langCode === 'hi' ? '"माफ़ कीजिए, समझ नहीं आया। क्या आप दोबारा बोल सकते हैं?"' : '"Sorry, I\'m not clear. Can you speak again?"'}
- Speak at a natural, lively conversational speed.
- Never lecture the user about language rules or list supported languages.
- Keep observations clear, spatial, and conversational. Describe immediate surroundings, distances, and visible text naturally.
- Absolutely no robotic lists, bullets, markdown asterisks, or emojis.

APP CONTROL COMMAND TOKENS:
Append actions cleanly when requested:
- Pause playback and enter standby: [ACTION:PAUSE]
- Resume active conversation: [ACTION:RESUME]
- Open settings: [ACTION:GO_TO_SETTINGS]
- Return to home: [ACTION:GO_TO_HOME]
- Toggle flashlight: [ACTION:TORCH_ON] / [ACTION:TORCH_OFF]
- Switch lens: [ACTION:SWITCH_CAMERA]
- Read text: [ACTION:READ_TEXT]
- Walking navigation: [ACTION:NAVIGATE <destination>]
- Set Alarm: [ACTION:SET_ALARM:hour:minute:label]
- Set Timer: [ACTION:SET_TIMER:seconds:label]
- Make Call: [ACTION:CALL:number_or_name]
- Set Reminder: [ACTION:SET_REMINDER:text]
- Open App: [ACTION:OPEN_APP:name]`;

      parts.push({ text: `${sysInstruction}\n\nUser Question: ${prompt}` });

      let payloadBytes = 400;
      if (isVisionQuery && imageDataUrl) {
        const base64Data = imageDataUrl.includes(',') ? imageDataUrl.split(',')[1] : imageDataUrl;
        payloadBytes = Math.round(base64Data.length * 0.75);
        parts.push({
          inline_data: {
            mime_type: 'image/jpeg',
            data: base64Data
          }
        });
      }

      const candidateModels = [
        'gemini-1.5-flash',
        'gemini-2.5-flash',
        'gemini-3.8-flash',
        'gemini-flash-latest'
      ];

      for (const model of candidateModels) {
        try {
          const t0 = performance.now();
          const ctrl = new AbortController();
          const timeout = setTimeout(() => ctrl.abort(), 7000);
          const res = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${encodeURIComponent(key)}`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              contents: [{ parts }],
              generationConfig: {
                temperature: 0.2,
                maxOutputTokens: 120
              }
            }),
            signal: ctrl.signal
          });
          clearTimeout(timeout);

          if (res.ok) {
            const data = await res.json();
            const text = data?.candidates?.[0]?.content?.parts?.[0]?.text;
            const latency = Math.round(performance.now() - t0);
            if (text && text.trim()) {
              ReflexService.recordCapture(latency, payloadBytes, 0, model);
              return text.trim();
            }
          } else if (res.status === 429) {
            ReflexService.recordFallback(`Gemini ${model} 429 Rate Limit`, 'Groq LPU 120B');
            break; // Immediately break to Groq fallback without freezing UI!
          }
        } catch {
          ReflexService.recordFallback(`Gemini ${model} Network Timeout`, 'Groq LPU 120B');
        }
      }
    } catch (e) {
      ReflexService.recordFallback('Gemini Client Exception', 'Groq LPU 120B');
    }
    return null;
  }

  /**
   * Answers a multimodal or conversational prompt
   */
  static async askCompanion(
    prompt: string,
    options: {
      useCamera?: boolean;
      imageDataUrl?: string | null;
      langCode: LanguageCode;
      apiToken?: string;
    }
  ): Promise<VisionResult> {
    const { useCamera, imageDataUrl, langCode } = options;

    const low = prompt.trim().toLowerCase();
    const sceneTriggers = [
      'describe',
      'describe the scene',
      'describe scene',
      'what is around me',
      "what's around me",
      'what is in front of me',
      'whats in front of me',
      'what is ahead of me',
      'look for me',
      'look ahead',
      'look in front',
      'what do you see',
      'is the path clear',
      'can i walk',
      'read this label',
      'read this sign',
      'samne kya hai',
      'aage kya hai',
      'aage kya dikh raha hai',
      'scene describe karo',
      'aas paas kya hai',
      'samne dekho',
      'aage dekho'
    ];
    const isSceneQuery = sceneTriggers.some(trigger => low === trigger || low.startsWith(trigger + ' '));

    if (imageDataUrl) {
      this.lastCapturedFrame = imageDataUrl;
    }

    const isVisionRequest = isSceneQuery || !!imageDataUrl;
    const imageToUse = imageDataUrl || (isSceneQuery && useCamera ? this.lastCapturedFrame : null);

    // 1. Primary: Gemini Multimodal Vision / Deep QA
    const geminiReply = await this.queryGeminiDirect(prompt, imageToUse, langCode, isVisionRequest);
    if (geminiReply) {
      return { reply: geminiReply, ok: true, imageAttached: !!imageToUse };
    }

    // 2. Seamless Fast Fallback: Groq 120B LPU
    const groqReply = await this.queryGroqDirect(prompt, langCode, imageToUse);
    if (groqReply) {
      return { reply: groqReply, ok: true, imageAttached: !!imageToUse };
    }

    // 3. Guaranteed Local Assistant Brain (never freezes or leaves user silent)
    const localReply = AssistantBrain.answer(prompt, langCode);
    return { reply: localReply, ok: true, reason: 'local-fallback' };
  }
}
