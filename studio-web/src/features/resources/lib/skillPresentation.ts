import type {SkillWorkspaceSummary} from '@agent-studio/contracts/skill-workspace';

export const skillStatus = {draft: '草稿', published: '已发布', modified: '有未发布修改'};

export function skillSubtitle(item: SkillWorkspaceSummary) {
  return item.publishedRevision !== '0' ? 'v' + item.publishedRevision : '';
}
