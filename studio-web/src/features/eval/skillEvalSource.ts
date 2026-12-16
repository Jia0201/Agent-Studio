import { skillVersion } from '@/features/resources/api/skillApi';
import { readText } from '@/features/resources/lib/skillFiles';

export type SkillEvalSource = { id: string; version: string; digest?: string };

const hash = /^[0-9a-f]{64}$/;
export function isPublishedSkill(id: string, version: string) {
  return typeof id === 'string' && /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(id)
    && typeof version === 'string' && /^[1-9][0-9]{0,17}$/.test(version);
}

/** An incomplete link must never silently fall back to the editable workspace. */
export function skillEvalSource(params: URLSearchParams): SkillEvalSource | 'invalid' | null {
  const keys = ['skillId', 'skillVersion', 'skillDigest'];
  if (params.get('mode') !== 'skills' || !keys.some(key => params.has(key))) return null;
  if (['mode', ...keys].some(key => params.getAll(key).length > 1)) return 'invalid';
  const id = params.get('skillId') ?? '';
  const version = params.get('skillVersion') ?? '';
  const digest = params.get('skillDigest') ?? undefined;
  if (!isPublishedSkill(id, version) || (digest !== undefined && !hash.test(digest))) return 'invalid';
  return { id, version, digest };
}

export async function readSkillEvalSource(source: SkillEvalSource, signal: AbortSignal) {
  const { id, version, digest } = source;
  const detail = await skillVersion(id, version, signal);
  if (detail.id !== id || detail.version !== version || detail.readOnly !== true ||
      typeof detail.contentDigest !== 'string' || !hash.test(detail.contentDigest) ||
      (digest && detail.contentDigest !== digest) || typeof detail.name !== 'string' || !detail.name.trim() ||
      typeof detail.description !== 'string' || !['instruction', 'script'].includes(detail.skillType) ||
      !Array.isArray(detail.files)) throw new Error('SKILL_SNAPSHOT_MISMATCH');
  const main = detail.files.filter(file => file.path === 'SKILL.md');
  const markdown = main.length === 1 ? readText(main[0]) : null;
  if (!markdown?.trim() || markdown.includes('\0') || markdown.length > 50_000) {
    throw new Error('SKILL_MARKDOWN_INVALID');
  }
  const label = detail.name + ' · v' + version;
  return {
    sourceLabel: label,
    name: label + ' 功能评测',
    description: '来源 ' + label + '（文档快照）',
    skill_id: id,
    skill_name: detail.name,
    skill_description: detail.description,
    skill_type: detail.skillType,
    skill_markdown: markdown,
  };
}
