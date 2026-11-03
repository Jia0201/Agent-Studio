import { Tooltip } from '../workbench-ui';

/** Display only: every persisted and editable value remains complete. */
export function shortName(value:string,limit=12) {
  const parts=Array.from(new Intl.Segmenter('zh-CN',{granularity:'grapheme'}).segment(value),part=>part.segment);
  return parts.length>limit?parts.slice(0,limit).join('')+'…':value;
}
export function NameText({name,className='',focusable=true}:{name:string;className?:string;focusable?:boolean}) {
  const text=shortName(name);
  return text===name?<span className={`name-text ${className}`}>{name}</span>:<Tooltip content={name}><span className={`name-text ${className}`} tabIndex={focusable?0:undefined} aria-label={name}>{text}</span></Tooltip>;
}
