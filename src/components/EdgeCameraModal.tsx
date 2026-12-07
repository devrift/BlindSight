import React, { useState, useEffect, useRef } from 'react';
import { X, Video, VideoOff, Save } from 'lucide-react';

/**
 * Live view of what the glasses' camera sees, served by the Raspberry Pi
 * edge server (GET {edge}/api/latest-frame, JPEG, CORS-open).
 *
 * Honesty rules (same contract as the rest of BlindSight):
 *  - every state is a REAL probe result; nothing is simulated;
 *  - 404 = "glasses have not sent a frame yet" (Pi is up, camera silent);
 *  - network failure = "edge server not reachable" with the exact URL tried;
 *  - polling only runs while the modal is open (battery + privacy).
 */

const URL_KEY = 'blindsight_edge_url';
// The gateway's optional BLINDSIGHT_API_TOKEN. Held in localStorage and never
// in a VITE_ build variable: Vite inlines those into the public JavaScript
// bundle, which is how the model key this project removed got exposed.
const TOKEN_KEY = 'blindsight_edge_token';
const DEFAULT_URL = 'http://192.168.1.100:5000';
const POLL_MS = 1200;
const FETCH_TIMEOUT_MS = 1500;

type CamState =
  | { kind: 'idle' }
  | { kind: 'connecting' }
  | { kind: 'live'; at: number }
  | { kind: 'noframe' }
  | { kind: 'unreachable'; detail: string };

interface Props {
  isOpen: boolean;
  onClose: () => void;
  isDarkMode: boolean;
}

export const EdgeCameraModal: React.FC<Props> = ({ isOpen, onClose, isDarkMode }) => {
  const [edgeUrl, setEdgeUrl] = useState<string>(
    () => localStorage.getItem(URL_KEY) || DEFAULT_URL,
  );
  const [draft, setDraft] = useState(edgeUrl);
  const [tokenDraft, setTokenDraft] = useState<string>(
    () => localStorage.getItem(TOKEN_KEY) || '',
  );
  const [state, setState] = useState<CamState>({ kind: 'idle' });
  const [frameUrl, setFrameUrl] = useState<string | null>(null);
  const imgRef = useRef<HTMLImageElement | null>(null);
  const objectUrlRef = useRef<string | null>(null);

  useEffect(() => {
    if (!isOpen) return undefined;
    let stopped = false;
    let timer: number | undefined;

    const poll = async () => {
      if (stopped) return;
      setState((s) => (s.kind === 'live' ? s : { kind: 'connecting' }));
      const controller = new AbortController();
      const to = window.setTimeout(() => controller.abort(), FETCH_TIMEOUT_MS);
      try {
        const res = await fetch(
          `${edgeUrl.replace(/\/$/, '')}/api/latest-frame?t=${Date.now()}`,
          { cache: 'no-store', signal: controller.signal },
        );
        window.clearTimeout(to);
        if (stopped) return;
        if (res.status === 404) {
          setState({ kind: 'noframe' });
        } else if (!res.ok) {
          setState({ kind: 'unreachable', detail: `HTTP ${res.status}` });
        } else {
          const blob = await res.blob();
          if (stopped) return;
          if (objectUrlRef.current) URL.revokeObjectURL(objectUrlRef.current);
          const url = URL.createObjectURL(blob);
          objectUrlRef.current = url;
          setFrameUrl(url);
          setState({ kind: 'live', at: Date.now() });
        }
      } catch (err) {
        window.clearTimeout(to);
        if (!stopped) {
          const detail =
            err instanceof DOMException && err.name === 'AbortError'
              ? 'timeout after 1.5s'
              : 'network refused / CORS';
          setState({ kind: 'unreachable', detail });
        }
      }
      timer = window.setTimeout(poll, POLL_MS);
    };

    poll();
    return () => {
      stopped = true;
      if (timer) window.clearTimeout(timer);
      if (objectUrlRef.current) {
        URL.revokeObjectURL(objectUrlRef.current);
        objectUrlRef.current = null;
      }
      setFrameUrl(null);
      setState({ kind: 'idle' });
    };
  }, [isOpen, edgeUrl]);

  if (!isOpen) return null;

  const panel = isDarkMode ? 'rgba(10, 20, 40, 0.92)' : 'rgba(255, 255, 255, 0.96)';
  const textColor = isDarkMode ? '#E8EEF7' : '#0A1934';
  const subColor = isDarkMode ? 'rgba(232, 238, 247, 0.65)' : 'rgba(10, 25, 52, 0.65)';

  const statusLine = (() => {
    switch (state.kind) {
      case 'connecting':
        return 'Connecting to the edge server…';
      case 'live':
        return `Live from the glasses camera — refreshed ${new Date(state.at).toLocaleTimeString()}`;
      case 'noframe':
        return 'Edge server reached, but the glasses have not sent a frame yet.';
      case 'unreachable':
        return `Edge server not reachable at ${edgeUrl} (${state.detail}). Is the Pi on and on the same Wi-Fi?`;
      default:
        return 'Starting…';
    }
  })();

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label="Glasses camera live view"
      style={{
        position: 'fixed',
        inset: 0,
        zIndex: 60,
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        backgroundColor: 'rgba(0, 0, 0, 0.55)',
        padding: 16,
      }}
    >
      <div
        style={{
          width: 'min(560px, 94vw)',
          maxHeight: '88vh',
          overflowY: 'auto',
          borderRadius: 20,
          backgroundColor: panel,
          color: textColor,
          border: '1px solid rgba(255, 255, 255, 0.18)',
          padding: 18,
          boxShadow: '0 24px 60px rgba(0, 0, 0, 0.45)',
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            {state.kind === 'live' ? (
              <Video size={18} color="#38E1A6" aria-hidden="true" />
            ) : (
              <VideoOff size={18} color={subColor} aria-hidden="true" />
            )}
            <strong>Glasses camera</strong>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="Close camera view"
            style={{
              background: 'transparent',
              border: 'none',
              color: subColor,
              cursor: 'pointer',
              padding: 4,
            }}
          >
            <X size={18} />
          </button>
        </div>

        <div
          style={{
            marginTop: 12,
            borderRadius: 14,
            overflow: 'hidden',
            backgroundColor: 'rgba(0, 0, 0, 0.35)',
            minHeight: 220,
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
          }}
        >
          {frameUrl && state.kind === 'live' ? (
            <img
              ref={imgRef}
              src={frameUrl}
              alt="Latest frame from the glasses camera"
              style={{ width: '100%', display: 'block' }}
            />
          ) : (
            <span style={{ color: subColor, padding: 24, textAlign: 'center' }}>
              {statusLine}
            </span>
          )}
        </div>

        <p aria-live="polite" style={{ color: subColor, fontSize: 13, marginTop: 10 }}>
          {statusLine}
        </p>

        <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
          <input
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            aria-label="Edge server URL"
            placeholder={DEFAULT_URL}
            style={{
              flex: 1,
              borderRadius: 10,
              border: `1px solid ${isDarkMode ? 'rgba(255,255,255,0.25)' : 'rgba(10,25,52,0.25)'}`,
              background: 'transparent',
              color: textColor,
              padding: '8px 10px',
              fontSize: 13,
            }}
          />
          <input
            type="password"
            value={tokenDraft}
            onChange={(e) => setTokenDraft(e.target.value)}
            placeholder="Gateway token (only if the Pi asks for one)"
            aria-label="Gateway access token"
            autoComplete="off"
            style={{
              width: 190,
              borderRadius: 10,
              border: `1px solid ${isDarkMode ? 'rgba(255,255,255,0.25)' : 'rgba(10,25,52,0.25)'}`,
              background: 'transparent',
              color: textColor,
              padding: '8px 10px',
              fontSize: 13,
            }}
          />
          <button
            type="button"
            onClick={() => {
              const clean = draft.trim().replace(/\/$/, '');
              setEdgeUrl(clean);
              localStorage.setItem(URL_KEY, clean);
              const cleanToken = tokenDraft.trim();
              if (cleanToken) localStorage.setItem(TOKEN_KEY, cleanToken);
              else localStorage.removeItem(TOKEN_KEY);
            }}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 6,
              borderRadius: 10,
              border: 'none',
              padding: '8px 12px',
              backgroundColor: 'rgba(56, 225, 166, 0.9)',
              color: '#06281C',
              fontWeight: 600,
              cursor: 'pointer',
            }}
          >
            <Save size={14} /> Save
          </button>
        </div>
        <p style={{ color: subColor, fontSize: 12, marginTop: 6 }}>
          The URL and the token are saved on this phone only. The Pi prints the URL
          when the edge server starts. Leave the token empty unless the gateway has
          BLINDSIGHT_API_TOKEN set - it starts on every boot saying whether it is
          open or protected.
        </p>
      </div>
    </div>
  );
};
