// Draw at twice the intended card size. The surrounding card supplies the sky / backdrop.
function mix(from: string, to: string, amount: number) {
  return '#' + [1, 3, 5].map(i => {
    const a = parseInt(from.slice(i, i + 2), 16);
    const b = parseInt(to.slice(i, i + 2), 16);
    return Math.round(a + (b - a) * amount).toString(16).padStart(2, '0');
  }).join('');
}

function gradient(id: string, colors: string[], direction = 'x2="0" y2="1"') {
  const stops = colors.map((color, i) =>
    `<stop offset="${i / (colors.length - 1)}" stop-color="${color}"/>`).join('');
  return `<linearGradient id="${id}" ${direction}>${stops}</linearGradient>`;
}

function glint(x: number, y: number, r: number, color = '#ffffff') {
  return `<path transform="translate(${x} ${y}) scale(${r / 10})" fill="${color}"
    d="M0 -12Q1 -1 10 0Q1 1 0 12Q-1 1 -10 0Q-1 -1 0 -12Z"/>`;
}

function shadow(x: number, y: number, rx: number, ry: number, color: string) {
  return `<defs><radialGradient id="shade${x}">
    <stop stop-color="${color}" stop-opacity=".33"/>
    <stop offset="1" stop-color="${color}" stop-opacity="0"/>
  </radialGradient></defs>
  <path transform="translate(${x} ${y}) scale(${rx} ${ry})" d="M-1 0a1 1 0 1 1 2 0a1 1 0 1 1-2 0" fill="url(#shade${x})"/>`;
}

function delivery(primary: string, accent: string) {
  const blue = mix(primary, '#1464f8', .47);
  const sky = mix(blue, '#bdecff', .7);
  const deep = mix(blue, '#0c2368', .54);
  const glass = mix(accent, '#aafaff', .83);
  const wheel = (x: number, y: number) => `
    <g transform="translate(${x} ${y}) rotate(-6) scale(.94 1)">
      <rect x="-1" y="-23" width="31" height="46" rx="18" fill="#182c59"/>
      <circle r="23" fill="url(#tire)"/>
      <circle r="15" fill="#192a57"/>
      <circle cx="-1" r="12.5" fill="url(#rim)"/>
      <circle r="7" fill="#749cec"/>
      <circle cx="1" cy="1" r="5" fill="url(#rim)"/>
    </g>`;
  return `
    <defs>
      ${gradient('box', [sky, mix(blue, '#4eacff', .58), blue], 'x2=".22" y2="1"')}
      ${gradient('cab', [mix(blue, '#8fdcff', .73), blue, deep])}
      ${gradient('nose', [blue, deep])}
      ${gradient('glass', [glass, '#4d9ae9', '#224595'], 'x2=".3" y2=".96"')}
      ${gradient('gold', ['#fff699', '#ffb724', '#ff8a18'])}
      ${gradient('orange', ['#ffad20', '#fa6c15', '#ec4514'])}
      ${gradient('rim', ['#ffffff', '#daedff', '#91baff'])}
      ${gradient('tire', ['#456498', '#1e3462', '#101d44'])}
    </defs>
    <path fill="${sky}" opacity=".42" d="M6 135v-34h12V80h17v18h8V67h25v65h151V48h14V32h22v41h10V50h18v33h7V64h13v60Z"/>
    <g fill="white" opacity=".88">
      <path d="M4 51q0-10 12-10a16 16 0 0 1 31 0q13-1 13 11Z"/>
      <path d="M196 29q0-9 12-9a15 15 0 0 1 28-1q17-3 18 10Z"/>
      <path d="M256 48q1-9 10-8a11 11 0 0 1 22-1q12 0 12 9Z"/>
    </g>
    ${shadow(167, 164, 152, 29, deep)}
    <g fill="none" stroke-linecap="round">
      <path d="M44 172l207 12M19 161l38 2M277 171h24" stroke="${blue}" stroke-width="3" opacity=".22"/>
      <path d="M12 86h64M32 103h65M4 129h98" stroke="#fff" stroke-width="5"/>
      <path d="M24 75h79m-96 39h93M45 63h31" stroke="${blue}" opacity=".52" stroke-width="4"/>
    </g>
    <ellipse cx="271" cy="144" rx="16" ry="22" fill="#142245"/>
    <path fill="#152a58" d="M66 122l207 4 3 28-39 9-172-12Z"/>
    <path fill="${sky}" d="M60 41q1-6 8-8l32-10q4-1 14 0l110 7q9 1 9 10l-37 20Z"/>
    <path fill="${deep}" d="M190 42l39-11q6 1 6 10v85l-41 20Z"/>
    <path fill="url(#box)" d="M59 44q0-10 11-10l117 7q11 1 11 12v94L56 138Z"/>
    <path fill="none" stroke="white" opacity=".52" stroke-width="2" d="M60 93l2-49q1-8 10-8l113 7q10 1 11 9"/>
    <path fill="${deep}" opacity=".45" d="M57 122l141 9v17l-142-9Z"/>
    <path fill="url(#rim)" d="M55 130l140 9v7l-140-9Z"/>
    <path fill="#fff" opacity=".9" d="M75 77l26-1v5L75 80Zm13 12h16v5l-16-2Z"/>
    <g transform="translate(132 85) rotate(4)">
      <path fill="${deep}" opacity=".28" d="M-28-8L3-20 33-9v30L4 35l-32-14Z"/>
      <path fill="#ffed89" d="M-30-15L-2-26 30-15 2-2Z"/>
      <path fill="url(#gold)" d="M-30-15L2-3v32l-29-12q-3-1-3-5Z"/>
      <path fill="url(#orange)" d="M2-3l28-12v27q0 4-3 5L2 29Z"/>
      <path fill="#fff7d9" d="M-19-19l8-3L20-11l-8 4Z"/>
      <path fill="#ffdc7e" d="M12-7l8-4V2l-8 4Z"/>
      <path stroke="#fff6cc" stroke-width="3" d="M-24 9l11 4"/>
    </g>
    <path fill="#aacdff" d="M199 67l24-12q4-2 13-1l21 2q10 1 13 9l-24 11Z"/>
    <path fill="url(#nose)" d="M242 68l22-10q6 1 11 10l17 31 3 36q0 9-6 13l-32 13Z"/>
    <path fill="url(#cab)" d="M195 75q0-11 10-11l27 2q11 1 15 11l12 29 2 50q0 6-6 6l-64-4Z"/>
    <path fill="url(#glass)" d="M205 80q0-5 5-5l21 1q6 0 8 6l8 22-42-3Z"/>
    <path fill="url(#glass)" d="M246 74l19-9q3 0 6 6l16 28-27 8Z"/>
    <path fill="#fff" opacity=".4" d="M208 77l20 1-20 21Zm54-8l6-2 4 7-14 21-4-10Z"/>
    <path fill="none" stroke="${deep}" opacity=".55" stroke-width="2" d="M205 107v24l8 1m-1-19h9" stroke-linecap="round"/>
    <path fill="#243a66" d="M265 117l26-9v11l-26 9Z"/>
    <path fill="#ffda68" d="M261 124l10-3v11l-10 3Zm28-10l5-2v11l-5 2Z"/>
    <path fill="url(#rim)" d="M251 141l11 1 33-11 1 8q0 6-7 8l-26 10-12-1Z"/>
    <rect x="243" y="92" width="12" height="17" rx="5" fill="${deep}"/>
    <path fill="${deep}" d="M67 146a28 28 0 0 1 56 1Zm130 12a30 30 0 0 1 60 4Z"/>
    <rect x="50" y="129" width="15" height="13" rx="4" fill="#ff9641"/>
    ${wheel(93, 149)}
    ${wheel(224, 160)}
    ${glint(179, 33, 11)}
    ${glint(50, 59, 7, '#ffbd31')}
    ${glint(287, 58, 8, '#ffbf29')}`;
}

function receipt(primary: string, accent: string) {
  const green = mix(primary, '#00ad72', .68);
  const mint = mix(accent, '#77ffbf', .74);
  const forest = mix(green, '#004a41', .67);
  const paper = mix(green, '#ffffff', .85);
  const coin = (x: number, y: number, tilt: number, size: number) => `
    <g transform="translate(${x} ${y}) rotate(${tilt}) scale(${size})">
      <rect x="-22" y="-24" width="50" height="48" rx="21" fill="url(#edge)"/>
      <circle r="24" fill="url(#coin)"/>
      <circle r="18" fill="url(#edge)" stroke="#fff2a5" stroke-width="2"/>
      <circle cy="1" r="16" fill="url(#coin)"/>
      ${glint(0, 0, 11, '#ffef9c')}
    </g>`;
  return `
    <defs>
      ${gradient('coin', ['#fff6b3', '#ffd052', '#ff981b'], 'x2=".4" y2=".95"')}
      ${gradient('edge', ['#ffba31', '#f68317', '#ffc85c', '#e26a0f'])}
      ${gradient('paper', ['#ffffff', '#ffffff', paper], 'x2=".25" y2=".97"')}
      ${gradient('curl', [paper, '#ffffff', '#d6f3e5'])}
      ${gradient('seal', [mint, green, forest], 'x2=".5" y2=".95"')}
      ${gradient('bevel', ['#d5ffef', mint, green, '#f0fff6'], 'x2=".22" y2="1"')}
    </defs>
    ${shadow(164, 178, 129, 23, green)}
    <path fill="${mint}" opacity=".22" d="M68 165C-8 95 99 62 144 58c82-7 127 21 131 62q3 45-30 50Z"/>
    <path fill="none" stroke="${green}" opacity=".26" stroke-width="2" stroke-dasharray="5 8"
      d="M39 128C2 65 220 6 280 74Q303 102 242 141"/>
    <g transform="rotate(10 154 100)">
      <path fill="${forest}" opacity=".14" d="M94 42q0-21 20-21h117q18 0 18 27H104v130H80Z"/>
      <path fill="url(#seal)" d="M105 16h121q20 0 20 28H121Z"/>
      <path fill="${forest}" d="M211 39q4-20 18-19 10 2 13 19Z"/>
      <path fill="url(#paper)" stroke="${paper}" stroke-width="2"
        d="M83 41q0-25 23-25h119q-18 2-18 23v114q0 19-16 19H58q25 0 25-24Z"/>
      <path fill="${green}" opacity=".12" d="M84 128h102l-8 4H84Z"/>
      <path fill="url(#curl)" stroke="${paper}" stroke-width="2"
        d="M43 137h125q1 35 23 35H66q-23 0-23-35Z"/>
      <g fill="${green}" opacity=".38">
        <circle cx="108" cy="70" r="4"/><circle cx="108" cy="88" r="4"/><circle cx="108" cy="106" r="4"/>
        <rect x="120" y="67" width="63" height="6" rx="3"/>
        <rect x="120" y="85" width="41" height="6" rx="3"/>
        <rect x="120" y="103" width="52" height="6" rx="3"/>
      </g>
      <rect x="102" y="37" width="49" height="11" rx="5.5" fill="${green}"/>
      <path stroke="${green}" stroke-width="3" opacity=".32" stroke-dasharray="6 5" d="M101 57h85"/>
      <circle cx="172" cy="43" r="9" fill="#ffbd35"/>
      ${glint(172, 43, 5)}
    </g>
    ${coin(68, 151, 21, 1.1)}
    ${coin(265, 65, -36, .69)}
    <g transform="translate(211 133) rotate(-12)">
      <path fill="${forest}" opacity=".13" d="M-55-34Q-24-40-5-54q24 16 47 21 8 70-47 92-57-18-50-93Z"/>
      <path fill="${forest}" d="M-46-31Q-17-38 6-53q25 16 50 22 5 65-49 86-58-17-53-86Z"/>
      <path fill="url(#bevel)" d="M-51-35Q-21-42 0-57q22 16 50 22 5 64-50 87-56-18-51-87Z"/>
      <path fill="url(#seal)" d="M-44-30Q-17-36 0-49q17 13 43 19 3 53-43 74-47-18-44-74Z"/>
      <path fill="white" opacity=".14" d="M-42-29Q-15-36 0-47v89q-44-18-42-71Z"/>
      <path fill="none" stroke="${forest}" opacity=".35" stroke-width="12" stroke-linecap="round" stroke-linejoin="round" d="M-20 1l14 15 29-30"/>
      <path fill="none" stroke="#fff" stroke-width="11" stroke-linecap="round" stroke-linejoin="round" d="M-21-2l14 15 29-30"/>
    </g>
    ${glint(75, 40, 11, '#ffb528')}
    ${glint(43, 104, 7, green)}
    ${glint(248, 105, 12)}
    ${glint(276, 137, 8, '#ffbd32')}`;
}

function spotlight(primary: string, accent: string) {
  const indigo = mix(primary, '#6447ff', .54);
  const cyan = mix(primary, '#69f8ff', .83);
  const pink = mix(accent, '#ff60c0', .63);
  const coral = mix(accent, '#ffa549', .76);
  // Paint the near edge of the first ring again to weave it through the second.
  const ring = (id: string, transform: string) => `
    <g transform="${transform}" fill="none">
      <path transform="translate(0 9)" d="M-78 0a78 50 0 1 1 156 0a78 50 0 1 1-156 0Z"
        stroke="url(#${id}Edge)" stroke-width="24"/>
      <path d="M-78 0a78 50 0 1 1 156 0a78 50 0 1 1-156 0Z"
        stroke="url(#${id})" stroke-width="24"/>
      <path d="M-86 0a86 58 0 0 1 140-45M-59 25a70 42 0 0 0 114 1"
        stroke="#fff" stroke-opacity=".6" stroke-width="2.6" stroke-linecap="round"/>
    </g>`;
  const first = ring('violet', 'translate(128 100) rotate(-30)');
  return `
    <defs>
      ${gradient('violet', [cyan, '#86aeff', '#bd91ff', indigo, '#6763ff'], 'x2=".7" y2="1"')}
      ${gradient('violetEdge', [indigo, '#6323d7', '#2935c3', '#3d1ca8'])}
      ${gradient('peach', ['#fff0a5', coral, pink, '#e780ff', '#ffbaba'], 'x2=".4" y2="1"')}
      ${gradient('peachEdge', ['#f65077', '#b53ed3', '#982fa9', '#611593'])}
      ${gradient('star', ['#ffffff', '#ffe783', '#ff8a26'], 'x2=".4" y2=".95"')}
      <radialGradient id="orb" cx=".23" cy=".2" r=".8">
        <stop stop-color="#fff"/><stop offset=".38" stop-color="${cyan}"/>
        <stop offset=".84" stop-color="${indigo}"/><stop offset="1" stop-color="#be91ff"/>
      </radialGradient>
      <clipPath id="near"><path d="M0 107l320-18v124H0Z"/></clipPath>
    </defs>
    <g fill="none" stroke="${cyan}" opacity=".28">
      <path d="M26 123C64 227 321 126 288 67"/>
      <path d="M126 26C205-4 313 33 298 110" stroke-dasharray="4 9" stroke-width="2"/>
    </g>
    ${first}
    ${ring('peach', 'translate(197 104) rotate(29)')}
    <g clip-path="url(#near)">${first}</g>
    <circle cx="45" cy="90" r="12" fill="url(#orb)"/>
    <circle cx="267" cy="151" r="16" fill="url(#orb)"/>
    <circle cx="204" cy="184" r="5" fill="${pink}"/>
    <circle cx="253" cy="33" r="4" fill="${cyan}"/>
    <path transform="translate(237 54) rotate(12)" fill="url(#star)"
      d="M0-34Q4-4 30 0Q4 5 0 34Q-5 4-30 0Q-4-4 0-34Z"/>
    ${glint(71, 48, 10)}
    ${glint(114, 144, 13)}
    ${glint(286, 75, 7, cyan)}
    ${glint(50, 166, 6, '#ffe899')}`;
}


function calendar(primary: string, accent: string) {
  const ink = mix(primary, '#27375d', .48);
  const tint = mix(primary, '#ffffff', .8);
  const bright = mix(accent, '#ffbc31', .78);
  const grid = Array.from({ length: 13 }, (_, i) => {
    const x = 89 + i % 5 * 26, y = 81 + Math.floor(i / 5) * 23;
    if (i === 7) return `<circle cx="${x + 8}" cy="${y + 7}" r="11" fill="${bright}"/>`;
    return `<rect x="${x}" y="${y}" width="16" height="14" rx="4" fill="${tint}"/>`;
  });
  return `
    <defs>
      ${gradient('head', [mix(primary, '#ffffff', .42), primary, ink], 'x2=".25" y2=".95"')}
      ${gradient('paper', ['#ffffff', '#ffffff', tint])}
      ${gradient('wire', [ink, '#ffffff', '#adbce3', ink], 'x2="1" y2="0"')}
      ${gradient('edge', [bright, '#fa8126', '#f15916'])}
    </defs>
    ${shadow(164, 177, 136, 23, ink)}
    <g transform="rotate(-9 144 100)">
      <rect x="74" y="38" width="169" height="135" rx="19" fill="${ink}"/>
      <rect x="66" y="32" width="169" height="136" rx="19" fill="${tint}"/>
      <rect x="66" y="26" width="169" height="136" rx="19" fill="url(#paper)" stroke="${tint}" stroke-width="2"/>
      <path fill="url(#head)" d="M66 68V46q0-20 20-20h129q20 0 20 20v22Z"/>
      ${[98, 150, 202].map(x => `
        <circle cx="${x}" cy="44" r="10" fill="${ink}"/>
        <rect x="${x - 6}" y="10" width="12" height="38" rx="6" fill="url(#wire)"/>`).join('')}
      ${grid.join('')}
    </g>
    <g transform="translate(223 136)">
      <circle cx="5" cy="4" r="47" fill="url(#edge)"/>
      <circle r="47" fill="${bright}"/>
      <circle r="39" fill="url(#paper)" stroke="#fff6c4" stroke-width="3"/>
      <path d="M0-25V0l18 9" stroke="${ink}" stroke-linecap="round" stroke-linejoin="round" stroke-width="7" fill="none"/>
      <circle r="6" fill="${bright}"/>
    </g>
    ${glint(50, 73, 12, bright)}${glint(272, 80, 10, primary)}${glint(256, 105, 9)}`;
}

function ticket(primary: string, accent: string) {
  const amber = mix(accent, '#ffd457', .78);
  const orange = mix(primary, '#ff612a', .76);
  const shadowColor = mix(primary, '#150d41', .66);
  const outline = 'M-101-37q0-14 14-14H85q16 0 16 16v20a15 15 0 0 0 0 30v20q0 16-16 16H-86q-15 0-15-15V15a15 15 0 0 0 0-30Z';
  return `
    <defs>
      ${gradient('gold', ['#fff8b4', amber, '#ffb428', '#ffe693'], 'x2=".85" y2=".65"')}
      ${gradient('back', [mix(accent, '#ffffff', .6), accent, primary])}
      ${gradient('orange', [orange, '#e44c29'])}
    </defs>
    ${shadow(165, 178, 138, 21, shadowColor)}
    <g transform="translate(166 92) rotate(13)">
      <path d="${outline}" fill="${shadowColor}" transform="translate(0 6)"/>
      <path d="${outline}" fill="url(#back)"/>
      <path d="M-80-38H79" stroke="#ffffff" stroke-width="2" opacity=".65"/>
    </g>
    <g transform="translate(158 112) rotate(-16)">
      <path d="${outline}" fill="${orange}" transform="translate(0 7)"/>
      <path d="${outline}" fill="url(#gold)"/>
      <path d="M-88-21v-8q0-10 11-10H26M-88 21v8q0 10 11 10H26" fill="none" stroke="#fff9c4" stroke-width="3"/>
      <path d="M42-49v98" stroke="${orange}" stroke-width="3" stroke-dasharray="6 5"/>
      <path d="M55-26v52m14-52v52m9-52v52" stroke="${orange}" stroke-width="3"/>
      <path d="M62-26v52" stroke="${orange}" stroke-width="6"/>
      <path d="M-26-31l10 20 23 3-17 16 4 23-20-11-20 11 4-23-17-16 23-3Z" fill="url(#orange)"/>
      <path d="M-56-8l20-3 10-20 10 20" stroke="white" stroke-width="2" opacity=".6" fill="none"/>
    </g>
    ${glint(41, 57, 13)}${glint(268, 42, 9, amber)}${glint(246, 156, 12)}
    <circle cx="289" cy="65" r="5" fill="${accent}"/>`;
}

function profile(primary: string, accent: string) {
  const dusk = mix(primary, '#102656', .47);
  const pale = mix(primary, '#ffffff', .84);
  const mint = mix(accent, '#c3fffc', .58);
  return `
    <defs>
      ${gradient('disc', ['#fff', pale, mint], 'x2=".65" y2="1"')}
      ${gradient('avatar', [mix(primary, '#98dfff', .59), primary, dusk], 'x2=".4" y2=".95"')}
      ${gradient('chat', [mint, mix(accent, '#038298', .36), dusk], 'x2=".55" y2=".99"')}
      <clipPath id="portrait"><circle cx="146" cy="103" r="72"/></clipPath>
    </defs>
    ${shadow(152, 182, 112, 16, dusk)}
    <circle cx="151" cy="107" r="80" fill="${dusk}" opacity=".45"/>
    <circle cx="146" cy="103" r="76" fill="url(#disc)" stroke="white" stroke-width="9"/>
    <g clip-path="url(#portrait)">
      <circle cx="146" cy="83" r="33" fill="url(#avatar)"/>
      <path d="M88 184q1-60 57-60t60 60Z" fill="url(#avatar)"/>
      <path d="M103 141q31-31 80-7M124 68q5-11 21-12" stroke="white" opacity=".6" fill="none" stroke-width="3" stroke-linecap="round"/>
    </g>
    <g transform="translate(238 66) rotate(9)">
      <path d="M-38 7q0-26 36-26T38 7T-3 36l-20 11 1-15Q-38 24-38 7Z" fill="${dusk}"/>
      <path d="M-38 1q0-26 36-26T38 1T-3 30l-20 11 1-15Q-38 18-38 1Z" fill="url(#chat)"/>
      <g fill="white"><circle cx="-15" cy="3" r="4"/><circle cy="3" r="4"/><circle cx="15" cy="3" r="4"/></g>
    </g>
    ${glint(58, 60, 11, accent)}${glint(227, 135, 14, '#ffbd46')}
    <circle cx="50" cy="133" r="6" fill="${mint}"/>`;
}

function notice(primary: string, accent: string) {
  const warm = mix(accent, '#ffc224', .76);
  const deep = mix(primary, '#fb5920', .69);
  const plum = mix(primary, '#671845', .66);
  return `
    <defs>
      ${gradient('bell', [deep, warm, '#fff8a5', warm, deep], 'x2=".97" y2=".18"')}
      ${gradient('rim', ['#fff49f', warm, deep])}
      ${gradient('clapper', [warm, deep, plum])}
    </defs>
    ${shadow(161, 181, 107, 18, deep)}
    <g transform="translate(155 105) rotate(14)">
      <circle cy="-67" r="17" fill="url(#clapper)"/>
      <path fill="url(#bell)" d="M-72 31q19-14 19-46 0-46 53-49 53 3 53 49 0 32 19 46Z"/>
      <path d="M-34-26q4-14 21-19" fill="none" stroke="#fffbc1" stroke-width="6" stroke-linecap="round"/>
      <path d="M-72 31q3-9 72-9t72 9v11q-1 14-72 14t-72-14Z" fill="url(#rim)"/>
      <path d="M-67 42q1-9 67-9t67 9q-1 10-67 10t-67-10Z" fill="${plum}"/>
      <circle cy="51" r="19" fill="url(#clapper)"/>
      <circle cx="-6" cy="44" r="5" fill="#fff3af"/>
    </g>
    <g fill="none" stroke="${deep}" stroke-width="6" stroke-linecap="round">
      <path d="M84 51q-15 9-20 30m7-48Q45 50 42 75M241 66q16 15 15 35m3-47q24 20 20 49"/>
    </g>
    ${glint(96, 136, 14)}${glint(249, 138, 12, warm)}${glint(113, 34, 9, deep)}`;
}

const painters = { delivery, receipt, spotlight, calendar, ticket, profile, notice };

export function cardArtwork(kind: keyof typeof painters, primary: string, accent: string): string {
  const valid = (input: string) => typeof input === 'string' && /^#[0-9a-f]{6}$/i.test(input);
  const main = valid(primary) ? primary : '#2456c9';
  const second = valid(accent) ? accent : main;
  if (!Object.hasOwn(painters, kind)) return 'none';
  const draw = painters[kind];
  const body = draw(main, second).replace(/>\s+</g, '><').replace(/\s+/g, ' ').trim();
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 208">${body}</svg>`;
  return `url("data:image/svg+xml,${encodeURIComponent(svg)}")`;
}
