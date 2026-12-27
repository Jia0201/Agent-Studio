type UpdateEvents = Pick<NonNullable<ImportMeta['hot']>, 'on' | 'off'>;

// An HMR error can concern an unrelated page. Keep the current UI and its drafts.
export function watchUpdates(hot: UpdateEvents, notice: HTMLElement) {
  const show = () => {
    if (!window.__aiStudioRoot || document.querySelector('.studio-render-error')) return;
    notice.dataset.notice = '';
    notice.hidden = false;
  };
  const hide = () => {
    if (!notice.hasAttribute('data-notice')) return;
    notice.hidden = true;
    delete notice.dataset.notice;
  };
  const close = notice.querySelector('button');
  close?.addEventListener('click', hide);
  hot.on('vite:error', show);
  hot.on('vite:afterUpdate', hide);
  return () => {
    hide();
    close?.removeEventListener('click', hide);
    hot.off('vite:error', show);
    hot.off('vite:afterUpdate', hide);
  };
}
