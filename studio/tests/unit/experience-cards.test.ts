import { describe, expect, it } from 'vitest';
import { detectExperienceCards } from '../../packages/contracts/agent/experience-cards';
import { mobileHomeSchema, readCardField } from '../../packages/contracts/agent/design-documents';
import { mobileRunInputSchema } from '../../packages/contracts/agent/mobile-home';
import { mobileHomeTemplateSeeds } from '../../packages/domain/mobile-home-templates';

describe('智能体验卡片识别与独立首页合同',()=>{
  const card={cardId:'logistics-order card',cardData:{title:'物流',nameList:['A','B'],test:{count:0,enabled:false}}};
  it('识别固定信封，保留不同卡片的嵌套业务结构和零值',()=>{
    expect(detectExperienceCards(JSON.stringify(card))).toEqual([card]);
    expect(detectExperienceCards('```json\n'+JSON.stringify(card)+'\n```')).toEqual([card]);
    expect(detectExperienceCards(JSON.stringify([card,{cardId:'second',cardData:{x:1}}]))).toHaveLength(2);
    expect(readCardField(card.cardData,'test.count')).toBe('0');
    expect(readCardField(card.cardData,'test.enabled')).toBe('false');
  });
  it('普通文字、无效结构和超量内容不伪装成卡片',()=>{
    for(const value of ['普通回复','null','42','[]','{"cardId":"x","cardData":[]}',JSON.stringify({...card,script:'alert(1)'}),JSON.stringify(Array(9).fill(card)),'x'.repeat(200001)])expect(detectExperienceCards(value)).toEqual([]);
    expect(readCardField(JSON.parse('{"__proto__":{"x":1}}'),'__proto__.x')).toBe('未提供');
  });
  it('三套独立首页不需要场景，不含卡片绑定及伪造结果',()=>{
    expect(mobileHomeTemplateSeeds).toHaveLength(3);
    for(const seed of mobileHomeTemplateSeeds){const doc=mobileHomeSchema.parse(seed.document);expect(doc.applicationId).toBeNull();expect(doc.cardVersionIds).toEqual([]);}
  });
  it('可在首次提交选择智能体，旧会话不能切换智能体',()=>{
    const id='11111111-1111-4111-8111-111111111111';
    expect(mobileRunInputSchema.safeParse({input:'消息',applicationId:id}).success).toBe(true);
    expect(mobileRunInputSchema.safeParse({input:'消息',sessionId:id,applicationId:id}).success).toBe(false);
  });
});
