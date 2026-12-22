import { useId } from 'react';

// Each illustration uses its card's palette. Keep paint servers local even
// when two workspaces are mounted at once.
type Paint = { body: string; edge: string; pearl: string; gold: string; glass: string };

function Chat({ body, edge, pearl }: Paint) {
  return <>
    <g className="home-art-back">
      <g transform="rotate(9 92 37)">
        <path fill={edge} opacity=".25" d="M67 38a28 23 0 1 1 49 15l3 12-15-6C87 65 67 56 67 38Z"/>
        <path fill={pearl} stroke="white" strokeWidth="1.5" d="M65 34a28 23 0 1 1 49 15l3 12-15-6C85 61 65 52 65 34Z"/>
        <g className="home-art-dots" fill="var(--mid)">
          {[84, 94, 104].map(x => <circle key={x} cx={x} cy="33" r="3.5"/>)}
        </g>
      </g>
    </g>
    <g className="home-art-front">
      <g transform="rotate(-8 55 56)">
        <path fill={edge} d="M22 58C22 40 38 27 60 27S98 40 98 58C98 78 78 92 53 88L31 94Q28 94 30 89L33 81Q22 71 22 58"/>
        <path fill={body} d="M20 54C20 36 36 23 58 23S96 36 96 54C96 74 77 88 52 84L31 92Q28 93 30 88L33 77Q20 68 20 54"/>
        <path d="M25 45Q33 26 58 26Q77 26 87 38" stroke="white" strokeOpacity=".62" strokeWidth="2.4" fill="none"/>
        <ellipse cx="35" cy="39" rx="5" ry="2.8" fill="white" opacity=".65" transform="rotate(-30 35 39)"/>
        <g fill="#fff">
          <rect x="42" y="48" width="6.5" height="11" rx="3.25"/>
          <rect x="66" y="48" width="6.5" height="11" rx="3.25"/>
          <path d="M52 61Q57 68 63 61" stroke="white" strokeWidth="3.4" fill="none"/>
        </g>
        <path d="M36 62h5m32 0h5" stroke="#ffb2a1" strokeWidth="4"/>
      </g>
    </g>
  </>;
}

function Cards({ body, edge, pearl, gold }: Paint) {
  return <>
    <g className="home-art-back">
      <g transform="rotate(17 86 49)">
        <rect x="58" y="15" width="54" height="68" rx="10" fill={edge}/>
        <rect x="57" y="12" width="54" height="68" rx="10" fill={body} stroke="white" strokeOpacity=".65"/>
        <path d="M68 21h29" stroke="#fff" strokeWidth="3" opacity=".65"/>
      </g>
    </g>
    <g className="home-art-front">
      <g transform="rotate(-12 60 56)">
        <rect x="26" y="26" width="69" height="63" rx="11" fill={edge}/>
        <rect x="24" y="22" width="69" height="63" rx="11" fill={pearl} stroke="white" strokeWidth="1.7"/>
        <rect x="30" y="28" width="57" height="34" rx="7" fill={gold}/>
        <circle cx="73" cy="38" r="5" fill="#fffbe3"/>
        <path d="M30 55L45 40Q49 36 53 41L71 62H37Q30 62 30 55" fill="#fff1be"/>
        <path d="M45 62L63 46Q67 43 71 47L87 56Q87 62 80 62Z" fill={body}/>
        <circle cx="37" cy="73" r="5" fill={body}/>
        <path d="M48 71h27m-27 5h17" stroke="var(--mid)" opacity=".7" strokeWidth="2.8"/>
      </g>
    </g>
    <g transform="translate(96 71)">
      <circle r="14" cy="2" fill={edge}/>
      <circle r="14" fill={body} stroke="#fff" strokeWidth="1.6"/>
      <path d="M-5 0H5M0-5V5" stroke="white" strokeWidth="3.8"/>
    </g>
  </>;
}

function Bot({ body, edge, pearl, glass, gold }: Paint) {
  return <>
    <ellipse cx="70" cy="92" rx="32" ry="4" fill="var(--mid)" opacity=".22"/>
    <ellipse cx="70" cy="92" rx="22" ry="2.5" fill="white" opacity=".88"/>
    <g className="home-art-front">
      <path d="M48 64Q48 86 68 86Q87 86 91 64Z" fill={body} stroke="var(--mid)"/>
      <path d="M55 70Q57 85 70 83Q79 81 81 70" fill={pearl}/>
      <ellipse cx="41" cy="76" rx="6.8" ry="10" fill={pearl} transform="rotate(32 41 76)"/>
      <ellipse cx="97" cy="75" rx="6.8" ry="10" fill={pearl} transform="rotate(-32 97 75)"/>
      <g transform="rotate(-7 68 44)">
        <path d="M71 28L76 12" stroke="var(--deep)" strokeWidth="4"/>
        <circle cx="76" cy="12" r="6" fill={gold}/>
        <circle cx="74" cy="10" r="2.2" fill="#fffad2"/>
        <rect x="28" y="35" width="84" height="25" rx="11" fill={edge}/>
        <rect x="35" y="20" width="69" height="52" rx="23" fill={body}/>
        <rect x="34" y="19" width="67" height="50" rx="22" fill={pearl} stroke="white" strokeWidth="1.5"/>
        <rect x="39" y="28" width="55" height="35" rx="16" fill={glass} stroke="var(--mid)" strokeWidth="1.5"/>
        <path d="M45 39Q48 32 57 32H78" opacity=".32" stroke="white" strokeWidth="2.6" fill="none"/>
        <g className="home-art-eyes" fill="#86fff7">
          <rect x="52" y="39" width="6" height="12" rx="3"/>
          <rect x="74" y="39" width="6" height="12" rx="3"/>
          <path d="M62 50Q66 55 70 50" fill="none" stroke="#86fff7" strokeWidth="2.5"/>
        </g>
        <path d="M47 51h3m32 0h3" stroke="#ffa4c7" strokeWidth="3"/>
        <rect x="98" y="33" width="14" height="26" rx="7" fill={body}/>
        <path d="M102 45V40Q102 37 106 37" fill="none" stroke="white" strokeWidth="2" opacity=".7"/>
      </g>
    </g>
  </>;
}

function Monitor({ body, edge, pearl, gold, glass }: Paint) {
  return <>
    <ellipse cx="71" cy="90" rx="29" ry="6" fill={edge}/>
    <ellipse cx="71" cy="87" rx="29" ry="6" fill={body}/>
    <path d="M59 72V86Q69 91 81 86V72" fill={edge}/>
    <g className="home-art-front">
      <g transform="rotate(6 67 50)">
        <rect x="29" y="19" width="86" height="59" rx="16" fill={edge}/>
        <rect x="24" y="16" width="87" height="59" rx="16" fill={body} stroke="#fff" strokeWidth="1.4"/>
        <rect x="30" y="22" width="74" height="44" rx="11" fill={glass} stroke="var(--deep)" strokeWidth="1.6"/>
        <path d="M35 35H99M35 45H99M35 55H99M46 28V62M59 28V62M72 28V62M85 28V62" fill="none" stroke="white" opacity=".15"/>
        <path className="home-art-signal" pathLength="1" strokeDasharray="1 1" d="M38 46H50L56 36L64 56L75 30L82 46H96" stroke="#83fff4" strokeWidth="3.6" fill="none"/>
        <circle cx="95" cy="46" r="3.5" fill="#fff"/>
        <path d="M37 32Q38 26 46 26H67" stroke="white" strokeOpacity=".44" strokeWidth="2" fill="none"/>
        <rect x="61" y="69" width="11" height="2.5" rx="1.2" fill={pearl}/>
      </g>
    </g>
    <g className="home-art-back">
      <circle cx="103" cy="27" r="13" fill={gold} stroke="#fff" strokeWidth="1.8"/>
      <path d="M97 27l4 4 8-9" stroke="#fff" strokeWidth="3.5" fill="none"/>
    </g>
  </>;
}

const drawings = {chat: Chat, cards: Cards, bot: Bot, monitor: Monitor};
export function HomeLinkArt({ art }: {art: keyof typeof drawings}) {
  const id = useId();
  const Drawing = drawings[art];
  const url = (name: string) => 'url(#' + id + name + ')';
  return <svg className="home-art" viewBox="0 0 140 106" aria-hidden="true" strokeLinecap="round" strokeLinejoin="round">
    <defs>
      <linearGradient id={id+'body'} x2=".32" y2="1">
        <stop stopColor="var(--light)"/><stop offset=".56" stopColor="var(--mid)"/><stop offset="1" stopColor="var(--dark)"/>
      </linearGradient>
      <linearGradient id={id+'edge'} x2="0" y2="1">
        <stop stopColor="var(--mid)"/><stop offset="1" stopColor="var(--deep)"/>
      </linearGradient>
      <linearGradient id={id+'pearl'} x2=".35" y2="1">
        <stop stopColor="white"/><stop offset=".56" stopColor="#fcfdff"/><stop offset="1" stopColor="var(--light)"/>
      </linearGradient>
      <linearGradient id={id+'glass'} x2=".38" y2="1">
        <stop stopColor="var(--dark)"/><stop offset=".38" stopColor="var(--deep)"/><stop offset="1" stopColor="#163558"/>
      </linearGradient>
      <linearGradient id={id+'gold'} x2=".4" y2="1">
        <stop stopColor="#fffcb2"/><stop offset=".55" stopColor="#ffca46"/><stop offset="1" stopColor="#ff9027"/>
      </linearGradient>
      <radialGradient id={id+'shadow'}>
        <stop stopColor="var(--deep)" stopOpacity=".26"/><stop offset="1" stopColor="var(--deep)" stopOpacity="0"/>
      </radialGradient>
    </defs>
    <ellipse cx="70" cy="93" rx="52" ry="8" fill={url('shadow')}/>
    <Drawing body={url('body')} edge={url('edge')} pearl={url('pearl')} gold={url('gold')} glass={url('glass')}/>
    <g className="home-art-sparks">
      <path fill={url('gold')} d="M22 12Q24 22 31 22Q24 23 22 32Q20 23 13 22Q21 20 22 12Z"/>
      <path fill="var(--mid)" d="M121 61Q122 68 128 68Q122 69 121 76Q120 69 114 68Q120 67 121 61Z"/>
      <circle fill="white" cx="13" cy="69" r="3.2"/>
      <circle fill="var(--mid)" opacity=".55" cx="35" cy="11" r="2.1"/>
    </g>
  </svg>;
}
