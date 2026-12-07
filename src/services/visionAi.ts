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

/**
 * Why the same-origin Vercel function did not produce an answer.
 *
 * The provider key lives only in that function's server environment. The browser
 * never receives it, so a direct provider URL and a VITE_* credential do not
 * exist in this client any more.
 */
export type ServerOutcome =
  | 'not-tried'
  | 'ok'
  | 'no-key'
  | 'no-vision-provider'
  | 'unavailable'
  | 'unreachable'
  | 'auth-failed'
  | 'rate-limited'
  | 'declined'
  | 'answered-without-looking'
  | 'empty';

export class VisionAiService {
  private static lastCapturedFrame: string | null = null;

  static setLatestFrame(dataUrl: string): void {
    this.lastCapturedFrame = dataUrl;
  }

  static getLatestFrame(): string | null {
    return this.lastCapturedFrame;
  }

  // --------------------------------------------------------- Vercel AI proxy
  private static readonly SERVER_AI_PATH = '/api/ai';
  private static readonly SERVER_TIMEOUT_MS = 12000;
  private static lastServerOutcome: ServerOutcome = 'not-tried';

  static lastServer(): ServerOutcome {
    return this.lastServerOutcome;
  }

  /**
   * Whether any answer path is available. The server is only reported after a
   * real health probe: a Vercel build with no provider key must not greet a
   * screen-reader user with a readiness claim for something that cannot run.
   */
  static keyAvailability(): 'server' | 'gateway' | 'none' {
    if (this.lastServerOutcome === 'ok') return 'server';
    if (this.gatewayStatus() === 'configured') return 'gateway';
    return 'none';
  }

  /** Ask the same-origin function whether its server environment has a key. */
  static async probeServer(): Promise<boolean> {
    if (typeof window === 'undefined') {
      this.lastServerOutcome = 'unavailable';
      return false;
    }
    const ctrl = new AbortController();
    const timer = window.setTimeout(() => ctrl.abort(), 3500);
    try {
      const res = await fetch(this.SERVER_AI_PATH, {
        method: 'GET',
        cache: 'no-store',
        signal: ctrl.signal,
      });
      window.clearTimeout(timer);
      const data = await res.json().catch(() => null);
      if (res.ok && data?.ok === true) {
        this.lastServerOutcome = 'ok';
        return true;
      }
      this.lastServerOutcome = res.status === 503 && data?.error === 'no_server_key'
        ? 'no-key'
        : 'unavailable';
      return false;
    } catch {
      window.clearTimeout(timer);
      this.lastServerOutcome = 'unreachable';
      return false;
    }
  }

  /**
   * Ask the Vercel function to answer, using the key it holds server-side.
   *
   * Returns null whenever there is nothing trustworthy to say. In particular, a
   * response to a request that carried a camera frame is only accepted when the
   * function says it actually attached that frame to a vision provider.
   */
  static async queryServer(
    prompt: string,
    langCode: LanguageCode,
    imageDataUrl?: string | null,
  ): Promise<string | null> {
    if (typeof window === 'undefined') {
      this.lastServerOutcome = 'unavailable';
      return null;
    }

    const askedAboutScene = Boolean(imageDataUrl);
    const ctrl = new AbortController();
    const timer = window.setTimeout(() => ctrl.abort(), this.SERVER_TIMEOUT_MS);
    try {
      const t0 = performance.now();
      const res = await fetch(this.SERVER_AI_PATH, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          prompt,
          lang: langCode,
          image: imageDataUrl || '',
        }),
        cache: 'no-store',
        signal: ctrl.signal,
      });
      window.clearTimeout(timer);
      const data = await res.json().catch(() => null);

      if (res.status === 503 && data?.error === 'no_server_key') {
        this.lastServerOutcome = 'no-key';
        return null;
      }
      if (res.status === 503 && data?.error === 'no_vision_provider') {
        this.lastServerOutcome = 'no-vision-provider';
        return null;
      }
      if (res.status === 401 || res.status === 403) {
        this.lastServerOutcome = 'auth-failed';
        return null;
      }
      if (res.status === 429) {
        this.lastServerOutcome = 'rate-limited';
        return null;
      }
      if (!res.ok) {
        const code = String(data?.error || '');
        this.lastServerOutcome =
          code === 'provider_empty' ? 'empty'
            : code === 'provider_unreachable' || code === 'provider_timeout' ? 'unreachable'
              : 'declined';
        return null;
      }
      if (askedAboutScene && data?.imageAttached !== true) {
        this.lastServerOutcome = 'answered-without-looking';
        return null;
      }
      const reply = String(data?.reply || '').trim();
      if (!reply) {
        this.lastServerOutcome = 'empty';
        return null;
      }
      this.lastServerOutcome = 'ok';
      const latency = Math.round(performance.now() - t0);
      const payloadBytes = imageDataUrl
        ? Math.round((imageDataUrl.split(',')[1] || '').length * 0.75)
        : 0;
      ReflexService.recordCapture(
        latency,
        payloadBytes,
        0,
        `${String(data?.provider || 'server')} ${String(data?.model || '')}`.trim(),
      );
      return reply;
    } catch {
      window.clearTimeout(timer);
      this.lastServerOutcome = 'unreachable';
      return null;
    }
  }

  // ------------------------------------------------- Raspberry Pi gateway path
  /**
   * The gateway the Pi runs. This is the fallback path when no provider key is
   * configured on Vercel (or when the deployment is offline): the credential
   * stays on the Pi and the phone sends the question instead.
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
   * The same-origin server function goes first, then the Pi. Neither path needs
   * a provider credential in this public bundle.
   */
  static async queryText(prompt: string, langCode: LanguageCode): Promise<string | null> {
    const serverReply = await this.queryServer(prompt, langCode);
    if (serverReply) return serverReply;
    return await this.queryGateway(prompt, langCode);
  }

  /**
   * Describes a visual scene through the server function, then the Pi.
   *
   * A scene reply is only returned by either path when the corresponding service
   * confirms it actually received the frame.
   */
  static async describeScene(imageDataUrl: string, langCode: LanguageCode, customPrompt?: string): Promise<string | null> {
    const prompt = customPrompt || (langCode === 'hi'
      ? 'आगे क्या दिख रहा है? बाधाओं और रास्ते का स्पष्ट 1-2 वाक्यों में वर्णन करें।'
      : 'Describe what is directly in front of the user in 1-2 clear, spatial sentences focusing on immediate obstacles, ground level, and clear walking paths.');
    const serverReply = await this.queryServer(prompt, langCode, imageDataUrl);
    if (serverReply) return serverReply;
    return await this.queryGateway(prompt, langCode, imageDataUrl);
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
   * Answers a multimodal or conversational prompt through the same two
   * credential-free paths, with the offline assistant brain as the last resort.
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
      'look into my camera',
      'look at my camera',
      'look through my camera',
      'look into the camera',
      'what do you see',
      'can you see',
      'could you see',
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

    const imageToUse = imageDataUrl || (isSceneQuery && useCamera ? this.lastCapturedFrame : null);

    const serverReply = await this.queryServer(prompt, langCode, imageToUse);
    if (serverReply) {
      return { reply: serverReply, ok: true, imageAttached: !!imageToUse };
    }
    const gatewayReply = await this.queryGateway(prompt, langCode, imageToUse);
    if (gatewayReply) {
      return { reply: gatewayReply, ok: true, imageAttached: !!imageToUse };
    }

    const localReply = AssistantBrain.answer(prompt, langCode);
    return { reply: localReply, ok: true, reason: 'local-fallback' };
  }
}
