import { LayoutTemplate } from 'lucide-react';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import type { HomeChoice } from './types';

export const homeStyleLabels: Record<MobileHome['style'], string> = {
  chatgpt: 'ChatGPT 风格',
  doubao: '豆包风格',
  gemini: 'Gemini 风格',
  qwen: '千问风格',
  deepseek: 'DeepSeek 风格',
};

/** 静态配置投影：列表和选择器中的微缩预览不挂载真实 H5 或发起会话。 */
export function HomeThumbnail({
  home,
  compact = false,
}: {
  home?: HomeChoice;
  compact?: boolean;
}) {
  const style = home?.document.style ?? 'unavailable';

  return (
    <div
      className={`ex-home-thumbnail${compact ? ' ex-home-thumbnail--compact' : ''}`}
      data-home-style={style}
      aria-hidden="true"
    >
      {home ? (
        <div className="ex-thumb-phone">
          {!compact && <div className="ex-thumb-notch" />}
          <div className="ex-thumb-header">
            <span className="ex-thumb-dot" />
            <span className="ex-thumb-appname">
              {home.document.name || '未命名首页'}
            </span>
            <span className="ex-thumb-dot" />
          </div>
          <div className="ex-thumb-body">
            <span className="ex-thumb-emblem" />
            <strong className="ex-thumb-title">
              {home.document.title || home.document.name || '有什么可以帮您？'}
            </strong>
            {!compact && home.document.description && (
              <span className="ex-thumb-desc">{home.document.description}</span>
            )}
            {!compact && home.document.questions.length > 0 && (
              <div className="ex-thumb-questions">
                {home.document.questions.slice(0, 2).map((question, index) => (
                  <span key={index}>{question}</span>
                ))}
              </div>
            )}
          </div>
          <div className="ex-thumb-input">
            <span>{home.document.inputPlaceholder || '输入消息'}</span>
            <span className="ex-thumb-send" />
          </div>
        </div>
      ) : (
        <div className="ex-thumbnail-missing">
          <LayoutTemplate />
          <span>首页信息未返回</span>
        </div>
      )}
    </div>
  );
}
