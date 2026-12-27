/** Static illustration for desktop previews. */
export function PhoneStatusBar() {
  return (
    <div className="mh-phone-status" aria-hidden="true">
      <span>9:41</span>
      <i />
      <svg viewBox="0 0 70 16" fill="currentColor">
        <rect x="1" y="9" width="3.6" height="5" rx="1" />
        <rect x="6" y="6.5" width="3.6" height="7.5" rx="1" />
        <rect x="11" y="4" width="3.6" height="10" rx="1" />
        <rect x="16" y="1.5" width="3.6" height="12.5" rx="1" />
        <path d="M23 5a13.7 13.7 0 0 1 19 0l-2.2 2.3a10.6 10.6 0 0 0-14.6 0zm3.6 3.8a8.6 8.6 0 0 1 11.8 0l-2.2 2.3a5.5 5.5 0 0 0-7.4 0zm3.5 3.8a3.6 3.6 0 0 1 4.8 0l-2.4 2.6z" />
        <rect x="46" y="2" width="21" height="12" rx="3.5" stroke="currentColor" strokeOpacity=".46" fill="none" />
        <rect x="47.5" y="3.5" width="18" height="9" rx="2" />
        <path d="M68.5 6q2.7 2 0 4z" opacity=".55" />
      </svg>
    </div>
  );
}
