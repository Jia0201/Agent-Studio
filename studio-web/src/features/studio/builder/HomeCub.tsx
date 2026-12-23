// The home mascot shares the creation workspace's 88-unit walking rig.
const ink = '#282340';

export function CubPalette({ id }: { id: string }) {
  return <>
    <radialGradient id={id + '-fur'} cx=".38" cy=".18" r=".84">
      <stop stopColor="#ffedaf" />
      <stop offset=".58" stopColor="#ffb85c" />
      <stop offset="1" stopColor="#f4894c" />
    </radialGradient>
    <radialGradient id={id + '-honey'} cx=".34" cy=".13" r=".9">
      <stop stopColor="#fff1b9" />
      <stop offset=".54" stopColor="#ffc16b" />
      <stop offset=".84" stopColor="#ffa15a" />
      <stop offset="1" stopColor="#f48847" />
    </radialGradient>
    <linearGradient id={id + '-far-foot'} x2="0" y2="1">
      <stop stopColor="#e88348" />
      <stop offset=".74" stopColor="#ffa355" />
      <stop offset="1" stopColor="#ee8542" />
    </linearGradient>
    <linearGradient id={id + '-ear'} x2=".3" y2="1">
      <stop stopColor="#f57958" />
      <stop offset="1" stopColor="#ffb28a" />
    </linearGradient>
    <linearGradient id={id + '-blue'} x2=".25" y2="1">
      <stop stopColor="#86dbff" />
      <stop offset=".6" stopColor="#509aff" />
      <stop offset="1" stopColor="#5263e4" />
    </linearGradient>
  </>;
}

function Gloss({ x, y, radius }: { x: number; y: number; radius: number }) {
  return <ellipse cx={x} cy={y} rx={radius} ry={radius * .53} fill="white" opacity=".55"
    transform={'rotate(-36 ' + x + ' ' + y + ')'} />;
}

export function CubFace({ id }: { id: string }) {
  return <>
    {[17, 71].map(x => <g className="cub-ear" key={x}>
      <circle cx={x} cy="19" r="14.6" />
      <circle cx={x} cy="20" r="8.6" fill={'url(#' + id + '-ear)'} />
      <Gloss x={x - 7} y={11} radius={3.3} />
    </g>)}
    <path fill={'url(#' + id + '-honey)'}
      d="M5 46C5 24 22 11 44 11S83 24 83 46C83 64 68 71 44 71S5 64 5 46Z" />
    <Gloss x={24} y={23} radius={6.4} />
    <g className="cub-face">
      <g className="cub-cheeks" fill="#ff7977">
        <ellipse cx="21" cy="51" rx="6.5" ry="3.8" />
        <ellipse cx="67" cy="51" rx="6.5" ry="3.8" />
      </g>
      <g className="cub-eyes" fill={ink}>
        {[28, 60].map(x => <g key={x}>
          <g className="cub-open-eye">
            <rect x={x - 4.1} y="35.5" width="8.2" height="14.2" rx="4.1" />
            <circle cx={x - 1.1} cy="39" r="1.45" fill="white" />
          </g>
          <path className="cub-smile-eye" d={'M' + (x - 4.5) + ' 44q4.5-8 9 0'}
            fill="none" stroke={ink} strokeWidth="3.6" strokeLinecap="round" />
        </g>)}
      </g>
      <g className="cub-muzzle" fill={ink}>
        <ellipse cx="44" cy="52" rx="12" ry="9" fill="#fff3d7" />
        <path d="M40 49C40 45 48 45 48 49Q44 55 40 49Z" />
        <path d="M44 51V53M38.5 53Q41 57.5 44 53Q47 57.5 49.5 53" fill="none"
          stroke={ink} strokeWidth="2.2" strokeLinecap="round" />
      </g>
    </g>
  </>;
}

export function CubScarf({ id }: { id: string }) {
  return <g fill={'url(#' + id + '-blue)'}>
    <path className="cub-scarf" d="M27 72Q15 71 9 77L16 80L11 86Q22 87 32 78Z" />
    <path d="M49 77Q56 77 61 86Q64 91 57 90L51 89L45 79Z" />
    <path d="M21 67Q44 74 67 67Q71 73 65 77Q45 85 23 77Q18 74 21 67Z" />
    <path d="M51 72Q52 76 56 77Q52 78 51 82Q50 78 46 77Q50 76 51 72Z" fill="white" />
  </g>;
}

export function CubPaw({ wave = false }: { wave?: boolean }) {
  const x = wave ? 21 : 67;
  return <g className={wave ? 'cub-wave' : undefined}>
    <ellipse cx={x} cy="66.5" rx="10.8" ry="8.4" fill="#9b4429" opacity=".14" />
    <ellipse cx={x} cy="65" rx="10.5" ry="8.6" />
    <Gloss x={x - 4} y={61} radius={2.6} />
    <path d={'M' + (x - 3) + ' 70v2m6-2v2'} fill="none"
      stroke="#de7749" strokeWidth="1.3" strokeLinecap="round" />
    {wave && <g fill="#f17d6e" className="cub-pads">
      <ellipse cx="21" cy="67" rx="4.5" ry="3" />
      <circle cx="15.8" cy="63" r="1.6" />
      <circle cx="21" cy="61" r="1.7" />
      <circle cx="26.2" cy="63" r="1.6" />
    </g>}
  </g>;
}
