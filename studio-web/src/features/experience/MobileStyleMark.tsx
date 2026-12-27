import { useState } from 'react';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';

export function HomeMark({ document }: { document: MobileHome }) {
  const [unavailable, setUnavailable] = useState<string>();
  const id = document.iconAssetId;
  if (!id || id === unavailable) return <MobileStyleMark style={document.style} />;
  return <img key={id} className="mh-style-badge mh-uploaded-icon" alt="" loading="lazy"
    src={`/api/agent-icons/${encodeURIComponent(id)}`} onError={() => setUnavailable(id)} />;
}

export function MobileStyleMark({ style }: { style: MobileHome['style'] }) {
  if (style === 'chatgpt')
    return (
      <span
        className="mh-style-badge mh-style-badge--chatgpt"
        aria-hidden="true"
      >
        <svg
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.9"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <circle cx="12" cy="12" r="8.5" />
          <path d="M8.5 10.5c1-2 3-3 5-2s3 3 2 5-3 3-5 2" />
        </svg>
      </span>
    );
  if (style === 'doubao')
    return (
      <span className="mh-style-badge mh-style-badge--doubao" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="currentColor">
          <circle cx="9.5" cy="11" r="1.6" />
          <circle cx="14.5" cy="11" r="1.6" />
          <path
            d="M9 15c1.5 1.3 4.5 1.3 6 0"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.8"
            strokeLinecap="round"
          />
        </svg>
      </span>
    );
  if (style === 'gemini')
    return (
      <span className="mh-style-badge mh-style-badge--gemini" aria-hidden="true">
        <svg viewBox="0 0 24 24">
          <defs>
            <linearGradient id="mh-gem-g" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0%" stopColor="#4285f4" />
              <stop offset="52%" stopColor="#9b72cb" />
              <stop offset="100%" stopColor="#d96570" />
            </linearGradient>
          </defs>
          <path
            fill="url(#mh-gem-g)"
            d="M12 2c.7 5.2 4.8 9.3 10 10-5.2.7-9.3 4.8-10 10-.7-5.2-4.8-9.3-10-10 5.2-.7 9.3-4.8 10-10z"
          />
        </svg>
      </span>
    );
  if (style === 'qwen')
    return (
      <span className="mh-style-badge mh-style-badge--qwen" aria-hidden="true">
        <svg
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M12 3l7.5 4.3v9.4L12 21l-7.5-4.3V7.3L12 3z" />
          <path d="M12 8l3.5 2v4L12 16l-3.5-2v-4L12 8z" />
        </svg>
      </span>
    );
  return (
    <span
      className="mh-style-badge mh-style-badge--deepseek"
      aria-hidden="true"
    >
      <svg
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="1.9"
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        <path d="M4 14c2-4 5.5-6 9.5-6 3 0 5.5 1.5 6.5 4-1.5 2.5-4.5 4-8 4-3.2 0-6-1-8-2z" />
        <circle cx="15" cy="11.5" r="1" fill="currentColor" stroke="none" />
      </svg>
    </span>
  );
}
