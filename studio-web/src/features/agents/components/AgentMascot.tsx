import { useId, type ReactNode } from 'react';
import type { AGENT_BUILTIN_ICONS } from '@agent-studio/contracts/legacy/agent/applications';

export type BuiltinIcon = typeof AGENT_BUILTIN_ICONS[number];
type Character = {
  label: string;
  colors: [string, string, string];
  draw: (paint: string) => ReactNode;
};

const ink = '#202342';
const cream = '#fff9e9';
const white = '#fff';

// Keep the eyes large enough to read in a 24px avatar. Coordinates use a 64px canvas.
function Face({ x = 32, y = 34, tilt = 0, spacing = 8, mood = 'quiet', light = false, blush = false }: {
  x?: number;
  y?: number;
  tilt?: number;
  spacing?: number;
  mood?: 'quiet' | 'happy' | 'wink' | 'smile' | 'surprised' | 'cat';
  light?: boolean;
  blush?: boolean;
}) {
  const color = light ? white : ink;
  return (
    <g transform={`translate(${x} ${y}) rotate(${tilt})`} fill={color}>
      {[-1, 1].map(side => (
        <g key={side} transform={`translate(${side * spacing} 0)`}>
          {blush && <ellipse cx={side * 4} cy="5" rx="3.5" ry="2.2" fill="#ff7981" opacity=".65" />}
          {mood === 'happy' || (mood === 'wink' && side === 1)
            ? <path d="M-3 1Q0-5 3 1" fill="none" stroke={color} strokeWidth="3" strokeLinecap="round" />
            : <g className="as-mascot-eye">
                <rect x="-2.7" y="-5" width="5.4" height="10" rx="2.7" />
                {!light && <circle cx="-.65" cy="-2.6" r="1" fill="#fff" />}
              </g>}
        </g>
      ))}
      {mood === 'cat' && <path d="M-4 4Q-2 8 0 4Q2 8 4 4" stroke={color} strokeWidth="1.9" fill="none" strokeLinecap="round"/>}
      {mood === 'surprised' && <ellipse cy="5" rx="2" ry="2.5" />}
      {mood === 'happy' && <path d="M-4 4H4C4 11-4 11-4 4Z" />}
      {(mood === 'smile' || mood === 'wink') && <path d="M-3 4Q0 8 3 4" fill="none" stroke={color} strokeWidth="2" strokeLinecap="round" />}
    </g>
  );
}

function Shine({x, y, angle = -38}: {x:number; y:number; angle?:number}) {
  return <ellipse transform={`translate(${x} ${y}) rotate(${angle})`} rx="5" ry="2.4" fill={white} opacity=".52" />;
}

export const mascots: Record<BuiltinIcon, Character> = {
  bot: {
    label: '智能助手', colors: ['#a5e9ff', '#529cff', '#4651df'],
    draw: paint => <>
      <path fill={paint} d="M8 25C7 17 14 10 22 11C27 3 42 4 46 13C55 12 61 22 57 29C65 36 60 47 53 49C51 57 41 61 33 56C25 62 14 58 12 50C2 48 0 36 7 31Q6 28 8 25Z"/>
      <rect x="13" y="22" width="38" height="24" rx="12" fill="#26356c"/>
      <Face light spacing={7} />
      <Shine x={18} y={17}/>
    </>,
  },
  headset: {
    label: '客服', colors: ['#fff8ff', '#e3caff', '#9a79ef'],
    draw: paint => <>
      <path d="M8 34C6-1 58-1 56 34" stroke="#7051c3" strokeWidth="5" fill="none"/>
      <rect x="9" y="14" width="46" height="42" rx="20" fill={paint}/>
      <path d="M56 37Q60 55 36 52" fill="none" stroke="#5938a6" strokeWidth="3.5" />
      <g fill="#8253dc"><rect x="2" y="26" width="11" height="19" rx="5"/><rect x="51" y="26" width="11" height="19" rx="5"/><rect x="30" y="49" width="12" height="6" rx="3"/></g>
      <Face y={32} mood="smile" blush />
    </>,
  },
  sparkles: {
    label: '创作', colors: ['#fff8a5', '#ffce44', '#ff8a1e'],
    draw: paint => <>
      <path fill={paint} d="M25 9Q32-2 39 9L44 19L55 21Q67 23 59 33L50 42L51 53Q51 63 40 58L31 53L20 58Q9 62 12 50L14 40L5 31Q-2 21 11 20L20 18Z"/>
      <Face y={33} mood="wink" blush tilt={6} />
      <Shine x={30} y={13} angle={-57} />
    </>,
  },
  briefcase: {
    label: '办公', colors: ['#9ee3fc', '#4d9ec5', '#214088'],
    draw: paint => <>
      <rect x="9" y="6" width="46" height="53" rx="23" fill={paint}/>
      <path fill={cream} d="M15 31C15 19 26 16 32 23C38 16 49 19 49 31L51 43C54 61 10 61 13 43Z"/>
      <Face y={31} />
      <path d="M27 36L32 33L37 36L32 40Z" fill="#ffa13e"/>
      <path fill="#fa675d" d="M24 45L32 48L40 45V54L32 51L24 54Z"/>
      <Shine x={21} y={14}/>
    </>,
  },
  book: {
    label: '知识', colors: ['#ffd695', '#de8145', '#894734'],
    draw: paint => <>
      <path fill={paint} d="M7 8Q10 5 23 13Q32 10 41 13Q55 5 57 8L55 25C65 67-1 67 9 25Z"/>
      <circle cx="22" cy="31" r="12" fill={cream}/><circle cx="42" cy="31" r="12" fill={cream}/>
      <Face spacing={10} y={30}/>
      <path fill="#ffaf17" d="M27 38L32 34L37 38L32 44Z"/>
      <path stroke="#ffe39c" strokeWidth="3" strokeLinecap="round" fill="none" d="M23 47L26 49L29 47M35 47L38 49L41 47"/>
    </>,
  },
  code: {
    label: '代码', colors: ['#a6ffe8', '#38d6b8', '#14818e'],
    draw: paint => <>
      <path fill={paint} d="M6 35L8 12Q9 3 17 10L26 18Q32 16 39 18L50 9Q57 4 57 14L58 36C64 65 1 65 6 35Z"/>
      <path fill="#207e87" d="M13 15L21 21L12 25ZM51 15L52 25L43 21Z"/>
      <rect x="12" y="25" width="40" height="22" rx="10" fill="#153751"/>
      <path d="M22 32L27 36L22 40M32 40H40" stroke="#aeffe4" strokeWidth="3.5" strokeLinecap="round" strokeLinejoin="round" fill="none"/>
    </>,
  },
  heart: {
    label: '关怀', colors: ['#ffc9da', '#ff7794', '#e9365b'],
    draw: paint => <>
      <path fill={paint} d="M32 16C17-3-6 18 7 37Q13 47 28 56Q32 59 36 56C74 33 60 5 43 10Q37 10 32 16Z"/>
      <Face mood="happy" y={31} />
      <Shine x={16} y={18}/>
    </>,
  },
  globe: {
    label: '探索', colors: ['#dcd1ff', '#9772f8', '#4848c3'],
    draw: paint => <>
      <ellipse cx="32" cy="36" rx="31" ry="9" fill="none" stroke="#836cf4" strokeWidth="4" transform="rotate(-20 32 36)"/>
      <circle cx="32" cy="31" r="23" fill={paint}/>
      <path d="M3 44C4 59 65 33 60 25" stroke="#ffbf52" strokeWidth="5" strokeLinecap="round" fill="none"/>
      <Face x={29} y={28} tilt={-14} light />
      <Shine x={20} y={16}/>
      <circle cx="53" cy="9" r="4" fill="#ffbf52"/>
    </>,
  },
  chart: {
    label: '数据分析', colors: ['#a6e7ff', '#538dff', '#353ad3'],
    draw: paint => <>
      <path fill={paint} d="M6 39Q2 23 14 22Q22 21 24 30L24 20Q24 10 32 10Q41 10 41 22L41 16Q42 4 50 5Q59 5 59 18L58 37C57 65 9 65 6 39Z"/>
      <rect x="12" y="28" width="41" height="22" rx="11" fill="#1b2a65"/>
      <Face y={39} light spacing={8} />
      <Shine x={49} y={12} angle={-58} />
    </>,
  },
  database: {
    label: '数据库', colors: ['#fff3c1', '#ffb665', '#eb7254'],
    draw: paint => <>
      <rect x="8" y="37" width="48" height="21" rx="11" fill="#ce6550"/>
      <rect x="6" y="28" width="52" height="21" rx="11" fill="#ff9954"/>
      <rect x="6" y="8" width="52" height="33" rx="16" fill={paint}/>
      <Face y={25} mood="cat" blush />
      <Shine x={18} y={15} angle={-22}/>
    </>,
  },
  spreadsheet: {
    label: '表格', colors: ['#ecffb4', '#a0e766', '#4ea75e'],
    draw: paint => <>
      <path fill="#43ae71" d="M31 23Q11 23 14 6Q30 6 32 18Q33 2 51 4Q52 22 31 23Z"/>
      <rect x="8" y="19" width="48" height="39" rx="15" fill={paint}/>
      <g fill={cream} stroke="#277459" strokeWidth="2.5">
        <rect x="13" y="28" width="17" height="16" rx="6"/><rect x="34" y="28" width="17" height="16" rx="6"/>
        <path d="M30 35H34"/>
      </g>
      <Face y={36} spacing={10.5} />
      <path d="M29 47Q32 51 35 47" stroke={ink} strokeWidth="2" strokeLinecap="round" fill="none"/>
    </>,
  },
  calculator: {
    label: '计算', colors: ['#fffeaa', '#ffdb5a', '#fca22a'],
    draw: paint => <>
      <path fill="#ff9b32" d="M31 21Q12 5 24 4Q30 4 31 12Q35 1 41 6Q46 11 31 21Z"/>
      <path fill={paint} d="M9 30C12 7 51 7 55 30C71 65-7 65 9 30Z"/>
      <Face y={32} spacing={10} blush />
      <ellipse cx="32" cy="38" rx="7" ry="4" fill="#ff813b"/>
      <Shine x={21} y={21} angle={-25} />
    </>,
  },
  search: {
    label: '搜索', colors: ['#dcfaff', '#9bcced', '#5c7cc4'],
    draw: paint => <>
      <path fill="#405496" d="M9 25Q-2 1 23 13L40 13Q65 1 55 26Z"/>
      <path fill={paint} d="M6 33C9 4 56 4 58 34C60 63 4 64 6 33Z"/>
      <path d="M10 32Q12 22 23 25Q32 30 41 25Q52 22 54 32Q53 45 42 41L32 37L22 41Q10 45 10 32Z" fill="#425388"/>
      <Face y={33} spacing={11} light/>
      <ellipse cx="32" cy="42" rx="5" ry="3.5" fill={ink}/>
    </>,
  },
  microscope: {
    label: '研究', colors: ['#b5fdf3', '#2ad6cf', '#1681ae'],
    draw: paint => <>
      <path stroke="#19a2af" strokeWidth="3.5" d="M19 23L11 10M45 23L53 10"/>
      <circle cx="11" cy="10" r="5" fill="#2ed8cb"/><circle cx="53" cy="10" r="5" fill="#2ed8cb"/>
      <path fill={paint} d="M6 33C7 7 57 7 58 33Q57 48 39 56Q32 60 25 56Q6 47 6 33Z"/>
      <ellipse cx="21" cy="34" rx="6" ry="9" transform="rotate(-30 21 34)" fill={ink}/>
      <ellipse cx="43" cy="34" rx="6" ry="9" transform="rotate(30 43 34)" fill={ink}/>
      <g fill="white"><circle cx="19" cy="31" r="2"/><circle cx="41" cy="31" r="2"/></g>
      <Shine x={25} y={20} angle={-15} />
    </>,
  },
  graduation: {
    label: '教育', colors: ['#fffdeb', '#ffe5bd', '#ebac6e'],
    draw: paint => <>
      <circle cx="32" cy="36" r="22" fill={paint}/>
      <Face y={37} mood="smile" blush />
      <path fill="#363568" d="M15 15H49V28Q32 21 15 28Z"/>
      <path fill="#625bbc" d="M3 15L32 4L61 15L32 24Z"/>
      <path d="M55 17V32" stroke="#ffb928" strokeWidth="3"/>
      <rect x="52" y="29" width="6" height="10" rx="3" fill="#ffad21"/>
    </>,
  },
  languages: {
    label: '翻译', colors: ['#ffd8fe', '#ee95ff', '#ad4acd'],
    draw: paint => <>
      <path fill="#684eba" d="M12 34V23C12-1 59-3 59 23V42L47 37Z"/>
      <path fill={paint} d="M5 37C5 8 52 8 52 37Q52 54 26 55L11 60L13 51Q5 46 5 37Z"/>
      <Face x={28} y={35} mood="smile" tilt={-5} />
    </>,
  },
  pen: {
    label: '写作', colors: ['#d2f9ff', '#6acde5', '#3276b8'],
    draw: paint => <>
      <path fill={paint} d="M9 35C9 20 21 7 42 6L39 13L50 10L45 18Q57 20 55 37C54 65 8 65 9 35Z"/>
      <path fill={cream} d="M16 35Q16 22 32 29Q48 22 48 35C53 60 11 60 16 35Z"/>
      <Face y={36} spacing={9} />
      <path fill="#ff954c" d="M27 40Q32 35 37 40L32 46Z"/>
      <Shine x={22} y={18}/>
    </>,
  },
  palette: {
    label: '设计', colors: ['#fffdda', '#ffdd6c', '#ffab50'],
    draw: paint => <>
      {['#fb688d','#ff9550','#ffca49','#87de94','#4ed4de','#658dff','#a98df7','#f28bdd'].map((color,i) =>
        <ellipse key={color} cx="32" cy="14" rx="10" ry="12" fill={color} transform={`rotate(${45*i} 32 32)`}/>)}
      <circle cx="32" cy="32" r="18" fill={paint}/>
      <Face y={31} spacing={7} mood="smile" />
    </>,
  },
  camera: {
    label: '摄影', colors: ['#ffffff', '#f3f1ff', '#b9c6db'],
    draw: paint => <>
      <g fill={ink}><circle cx="14" cy="17" r="10"/><circle cx="50" cy="17" r="10"/></g>
      <path fill={paint} d="M6 36C9 3 55 3 58 36C62 65 2 65 6 36Z"/>
      <ellipse cx="21" cy="34" rx="7" ry="9" fill={ink} transform="rotate(29 21 34)"/>
      <ellipse cx="43" cy="34" rx="7" ry="9" fill={ink} transform="rotate(-29 43 34)"/>
      <circle cx="22" cy="32" r="2.6" fill={white}/><circle cx="42" cy="32" r="2.6" fill={white}/>
      <path fill={ink} d="M28 41Q32 39 36 41Q32 49 28 41Z"/>
    </>,
  },
  music: {
    label: '音乐', colors: ['#e2c0ff', '#a573ff', '#6240d8'],
    draw: paint => <>
      <path fill={paint} d="M37 5Q41 2 44 8C45 16 61 15 56 29C52 24 46 27 42 21L45 38C48 61 8 66 6 44C5 32 17 23 34 26Z"/>
      <Face x={25} y={41} tilt={-8} mood="happy" light />
      <Shine x={20} y={32} angle={-22}/>
    </>,
  },
  video: {
    label: '视频', colors: ['#ffcebd', '#ff7967', '#ef4563'],
    draw: paint => <>
      <path fill="#ff9368" d="M47 30L58 21Q62 19 61 25L60 33L62 43Q62 47 56 43L46 37Z"/>
      <path fill={paint} d="M3 34C3 24 13 14 24 14L36 7Q40 6 38 16Q52 22 52 34Q52 55 26 55C12 55 3 45 3 34Z"/>
      <Face x={24} y={34} mood="surprised" />
      <Shine x={15} y={24}/>
    </>,
  },
  newspaper: {
    label: '资讯', colors: ['#ffe594', '#ff9952', '#db512d'],
    draw: paint => <>
      <path fill={paint} d="M7 27L5 9Q5 3 11 7L26 17Q32 15 38 17L53 7Q59 3 59 9L57 27L61 41Q52 53 32 58Q12 53 3 41Z"/>
      <path fill={cream} d="M4 40Q20 33 32 43Q44 33 60 40Q56 52 32 58Q8 52 4 40Z"/>
      <path fill="#a63b37" d="M11 15L19 20L12 24ZM53 15L52 24L45 20Z"/>
      <Face y={33} spacing={10} />
      <path fill={ink} d="M27 43Q32 40 37 43Q32 52 27 43Z"/>
    </>,
  },
  megaphone: {
    label: '营销', colors: ['#ffdbfa', '#ff8ed4', '#cd4c98'],
    draw: paint => <>
      <path fill={paint} d="M9 35C9 4 55 4 55 35C55 44 62 44 59 50Q54 59 45 52Q39 64 32 54Q22 63 17 52Q6 59 4 50C2 44 9 44 9 35Z"/>
      <Face y={31} spacing={10} />
      <circle cx="32" cy="39" r="7" fill="#e34c92"/><circle cx="32" cy="39" r="3.3" fill="#742a5c"/>
      <Shine x={21} y={20}/>
    </>,
  },
  shopping: {
    label: '电商', colors: ['#fff9a7', '#ffc346', '#ea7324'],
    draw: paint => <>
      <path fill="#b9eafa" d="M30 32C-4 35-2 3 15 9Q25 13 30 32M34 32C68 35 66 3 49 9Q39 13 34 32"/>
      <rect x="9" y="16" width="46" height="42" rx="21" fill={paint}/>
      <path fill={ink} d="M11 45H53L49 51H15ZM19 54H45Q32 63 19 54Z"/>
      <Face y={30} mood="wink" blush />
    </>,
  },
  calendar: {
    label: '日程', colors: ['#fff2f2', '#ffbed0', '#ed7198'],
    draw: paint => <>
      <path fill={paint} d="M13 27C3 1 21-6 26 18L27 22H36C41-9 60 0 49 27C82 67-17 69 13 27Z"/>
      <path d="M17 10L20 20M46 10L43 20" stroke="#ed729b" strokeWidth="4" strokeLinecap="round"/>
      <Face y={38} mood="cat" blush />
    </>,
  },
  checklist: {
    label: '任务', colors: ['#c9ffd6', '#60dd85', '#1b9471'],
    draw: paint => <>
      <path fill="#178964" d="M26 15Q28 0 40 12Q54 6 54 23Q62 23 60 36L50 42Z"/>
      <path fill={paint} d="M9 33Q11 12 32 12C50 12 55 25 55 40C58 65 1 62 5 40Q5 35 9 33Z"/>
      <Face x={28} y={29} spacing={9} />
      <path fill="#eaffe4" d="M7 44Q10 40 20 42L45 42Q41 55 24 55Q8 54 7 44Z"/>
      <path fill="#208d72" d="M14 37a2 1.5 0 1 0 0-3a2 1.5 0 1 0 0 3M25 37a2 1.5 0 1 0 0-3a2 1.5 0 1 0 0 3"/>
    </>,
  },
  mail: {
    label: '邮件', colors: ['#ecf5ff', '#b9dbff', '#6b93eb'],
    draw: paint => <>
      <path fill="#74a8f2" d="M5 21L21 29L15 46Q0 45 5 36Q-4 20 5 21M59 21L43 29L49 46Q64 45 59 36Q68 20 59 21"/>
      <ellipse cx="32" cy="10" rx="13" ry="5" fill="none" stroke="#ffbd2d" strokeWidth="4"/>
      <rect x="12" y="17" width="40" height="40" rx="20" fill={paint}/>
      <Face y={35} mood="happy" blush />
    </>,
  },
  messages: {
    label: '对话', colors: ['#b5fff9', '#46d4dd', '#1788c5'],
    draw: paint => <>
      <path fill={paint} d="M6 32C6 1 58 1 58 32V51Q57 60 48 54L41 50Q37 57 32 57Q26 57 23 50L16 54Q6 62 6 51Z"/>
      <Face y={30} mood="wink" tilt={6} />
      <Shine x={18} y={19}/>
    </>,
  },
  users: {
    label: '团队', colors: ['#d9ccff', '#9684fa', '#6550d3'],
    draw: paint => <>
      <rect x="3" y="9" width="37" height="40" rx="18" fill={paint} transform="rotate(-8 21 29)"/>
      <Face x={20} y={26} spacing={6.5} light tilt={-8}/>
      <rect x="24" y="22" width="37" height="36" rx="17" fill="#ffbd6a" transform="rotate(10 42 40)"/>
      <Face x={43} y={39} spacing={7} mood="smile" tilt={10} />
    </>,
  },
  workflow: {
    label: '工作流', colors: ['#ffbea9', '#ff6e50', '#d52b40'],
    draw: paint => <>
      <rect x="13" y="24" width="38" height="35" rx="15" fill="#ffe2bd"/>
      <path fill={paint} d="M4 28Q12 5 32 5Q52 5 60 28Q64 37 50 37H14Q0 37 4 28Z"/>
      <g fill={cream}><circle cx="32" cy="18" r="7"/><circle cx="14" cy="28" r="4"/><circle cx="50" cy="28" r="4"/></g>
      <Face y={46} mood="smile" />
    </>,
  },
  terminal: {
    label: '终端', colors: ['#888eaf', '#3d4164', '#181e38'],
    draw: paint => <>
      <path fill={paint} d="M6 39C6 24 10 9 15 6Q19 4 25 15Q31 13 39 15Q47 4 50 6Q58 17 58 38C59 67 5 66 6 39Z"/>
      <path d="M14 16L19 20L13 23ZM50 16L51 23L45 20Z" fill="#ffa8c5"/>
      <Face light y={36} spacing={10} mood="cat"/>
      <path d="M8 36L13 38M8 43L13 42M56 36L51 38M56 43L51 42" stroke="#b6c1ec" strokeWidth="2.5" strokeLinecap="round"/>
    </>,
  },
  shield: {
    label: '安全', colors: ['#fff2c0', '#ffcd7f', '#e68144'],
    draw: paint => <>
      <rect x="9" y="12" width="46" height="44" rx="21" fill={paint}/>
      <path fill="#a05c46" d="M22 16C22 8 13 7 7 16C-6 40 9 48 14 34ZM42 16C42 8 51 7 57 16C70 40 55 48 50 34Z"/>
      <ellipse cx="32" cy="44" rx="13" ry="10" fill={cream}/>
      <Face y={31} spacing={10}/>
      <path d="M27 40Q32 38 37 40Q32 49 27 40Z" fill={ink}/>
      <path fill="#fb8090" d="M29 46H35V50A3 3 0 0 1 29 50Z"/>
    </>,
  },
};

export function AgentMascot({ name }: { name: BuiltinIcon }) {
  const id = useId();
  const { colors, draw } = mascots[name] ?? mascots.bot;
  return (
    <svg className="as-agent-mascot" viewBox="0 0 64 64" aria-hidden="true" focusable="false">
      <defs>
        <radialGradient id={id} cx="31%" cy="14%" r="90%">
          <stop stopColor={colors[0]} />
          <stop offset=".58" stopColor={colors[1]} />
          <stop offset="1" stopColor={colors[2]} />
        </radialGradient>
      </defs>
      {draw(`url(#${id})`)}
    </svg>
  );
}
