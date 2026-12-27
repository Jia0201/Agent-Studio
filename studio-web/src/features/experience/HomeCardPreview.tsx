import type { ReactNode } from 'react';
import { Menu, Plus } from 'lucide-react';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { HomeMark } from './MobileStyleMark';
import { PhoneStatusBar } from './PhoneStatusBar';
import './styles/mobile-home.css';

/** The two directories need only the visible top half, without a live H5 or nested controls. */
export function HomeCardPreview({ document, children, label, onOpen, loading, disabled }: {
  document?: MobileHome;
  children: ReactNode;
  label: string;
  onOpen: () => void;
  loading?: boolean;
  disabled?: boolean;
}) {
  return (
    <div className="mh-library-preview mh-card-preview">
      <div className="mh-card-badges">{children}</div>
      {loading ? (
        <div className="mh-phone ex-loading-thumbnail" aria-hidden="true" />
      ) : document ? (
        <div className={`mh-phone mh-phone--${document.style}`} aria-hidden="true">
          <PhoneStatusBar />
          <header>
            <span className="mh-phone-icon-space">{document.showHistory && <Menu />}</span>
            <strong className="mh-phone-title">{document.name || '未命名首页'}</strong>
            <span className="mh-phone-icon-space"><Plus /></span>
          </header>
          <div className="mh-phone-welcome">
            <HomeMark document={document} />
            <h2>{document.title}</h2>
          </div>
        </div>
      ) : <span className="ex-thumbnail-missing">首页信息未返回</span>}
      <button type="button" className="mh-library-preview--clickable"
        aria-label={label} onClick={onOpen} disabled={disabled} />
    </div>
  );
}
