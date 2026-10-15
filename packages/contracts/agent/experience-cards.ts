import { z } from 'zod';
import type { ResultCard } from './design-documents';

export const experienceCardSchema=z.object({cardId:z.string().trim().min(1).max(120),cardData:z.record(z.string(),z.json())}).strict();
export type ExperienceCard=z.infer<typeof experienceCardSchema>;
export type ExperienceCardPresentation=ExperienceCard&{versionId:string;document:ResultCard};
/** 仅识别完整 JSON 或单个 JSON 代码块；不执行表达式，不扫描任意嵌套属性。 */
export function detectExperienceCards(text:string):ExperienceCard[]{
  if(text.length>200_000)return [];
  const source=text.trim().replace(/^```(?:json)?\s*\n([\s\S]*?)\n```$/,'$1');
  try{const value:unknown=JSON.parse(source);const result=z.array(experienceCardSchema).min(1).max(8).safeParse(Array.isArray(value)?value:[value]);return result.success?result.data:[];}catch{return [];}
}
