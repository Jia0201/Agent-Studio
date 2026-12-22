// Shares the 88-unit skeleton with the creation workspaces.
export function CubFace({ id }: { id: string }) {
  return <>
    <defs>
      <radialGradient id={id + '-honey'} cx=".41" cy=".24" r=".81">
        <stop stopColor="#fff0b9"/><stop offset=".58" stopColor="#ffc276"/>
        <stop offset=".9" stopColor="#ee9450"/><stop offset="1" stopColor="#ce6e38"/>
      </radialGradient>
      <linearGradient id={id + '-eye'} x2="0" y2="1">
        <stop stopColor="#24172b"/><stop offset=".62" stopColor="#482324"/>
        <stop offset="1" stopColor="#995032"/>
      </linearGradient>
    </defs>
    {[17, 71].map(x => <g className="cub-ear" key={x}>
      <circle cx={x} cy="19" r="14.4"/>
      <circle cx={x} cy="20" r="9.5" fill="#bb5c3e" stroke="none"/>
      <circle cx={x} cy="21.7" r="8.6" fill="#ffac94" stroke="none"/>
      <path d={'M' + (x-8) + ' 14q1-4 7-5'} stroke="#fff3cb" strokeWidth="2.6" strokeLinecap="round" fill="none"/>
    </g>)}
    <path fill={'url(#' + id + '-honey)'} d="M6 49C6 30 17 16 34 13Q29 7 39 10C39 4 46 6 49 11Q59 7 55 13C73 17 82 31 82 49C86 64 69 73 44 73S2 64 6 49Z"/>
    <path d="M16 33Q20 24 29 21" stroke="#fff3c8" strokeWidth="3.5" strokeLinecap="round" fill="none"/>
    <g className="cub-face" stroke="none">
      <g className="cub-cheeks" fill="#ff806c">
        <ellipse cx="18" cy="53" rx="8.2" ry="4.8"/>
        <ellipse cx="70" cy="53" rx="8.2" ry="4.8"/>
      </g>
      <g className="cub-eyes">
        {[26, 62].map(x => <g key={x}>
          <g className="cub-open-eye">
            <ellipse cx={x} cy="43" rx="6.5" ry="7.7" fill={'url(#' + id + '-eye)'} stroke="#4a2220" strokeWidth="1.1"/>
            <circle cx={x-2.1} cy="40.4" r="2.55" fill="#fff"/>
            <circle cx={x+2.4} cy="45.6" r="1.25" fill="#fff9d1"/>
          </g>
          <path className="cub-smile-eye" d={'M' + (x-5.7) + ' 45q5.7-10 11.4 0'} fill="none" stroke="#482528" strokeWidth="3.4" strokeLinecap="round"/>
        </g>)}
      </g>
      <g className="cub-muzzle">
        <path d="M29 55C29 48 38 45 44 45S59 48 59 55Q59 66 44 66T29 55Z" fill="#fff6de"/>
        <path d="M39.5 51C38 47 50 47 48.5 51Q44 57 39.5 51Z" fill="#4b2725"/>
        <path d="M40 56Q44 54 48 56Q48 62 44 62T40 56Z" fill="#743337"/>
        <ellipse cx="44" cy="60" rx="3" ry="1.9" fill="#ff938a"/>
        <path d="M44 53V55M37.5 55Q41 59 44 55Q47 59 50.5 55" stroke="#532825" strokeWidth="1.9" strokeLinecap="round" fill="none"/>
      </g>
    </g>
  </>;
}

export function WavingPaw() {
  return <g className="cub-wave">
    <ellipse cx="21" cy="65" rx="10.4" ry="8.5"/>
    <path d="M18 69.5v3m6-3v3" stroke="#ab653d" strokeWidth="1.4" strokeLinecap="round"/>
    <g stroke="none" fill="#fa8b7b" className="cub-pads">
      <ellipse cx="21" cy="67" rx="4.8" ry="3.1"/>
      <circle cx="15.6" cy="63" r="1.65"/>
      <circle cx="21" cy="61" r="1.8"/>
      <circle cx="26.4" cy="63" r="1.65"/>
    </g>
  </g>;
}
