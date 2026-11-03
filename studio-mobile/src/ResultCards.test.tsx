import {describe,it,expect} from 'vitest';
import {renderToStaticMarkup} from 'react-dom/server';
import {CardView} from './ResultCards';
import type {ExperienceCardPresentation} from '@agent-studio/contracts/legacy/agent/experience-cards';
describe('consumer card presentation',()=>{
 it('keeps zero and false, escapes hostile content and denies prototype paths',()=>{
  const card:ExperienceCardPresentation={cardId:'summary',versionId:'fixed',cardData:{count:0,enabled:false,text:'<script>alert(1)</script>'},document:{kind:'result_card',name:'结果',description:'',type:'fields',tone:'neutral',sampleData:{count:99},fields:[{label:'数值',path:'count'},{label:'状态',path:'enabled'},{label:'内容',path:'text'},{label:'禁止',path:'constructor.prototype'}]}};
  const html=renderToStaticMarkup(<CardView card={card}/>);expect(html).toContain('>0<');expect(html).toContain('>false<');expect(html).toContain('&lt;script&gt;');expect(html).not.toContain('<script>');expect(html).not.toContain('>99<');expect(html).not.toContain('[object Object]');
 });
});
