import { workbenchScope } from '@/shared/api/workbenchServices';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowRight, BookOpenCheck, Bot, FileCode2, Sparkles } from 'lucide-react';
import { Button, StudioQueryError } from '@/shared/ui';
import { errorText } from '@/shared/api/client';
import {
  instantiateEvalTemplate,
  listEvalGraders,
  listEvalTemplates,
  type BenchmarkTemplateSummary,
} from '@/features/agents/eval/client';

export function EvalTemplatesPanel({
  applicationId,
  onCreated,
}: {
  applicationId?: string;
  onCreated: (kind: 'agent' | 'skill', suiteId: string, name: string) => void;
}) {
  const scope = workbenchScope(useQueryClient());
  const [busyId, setBusyId] = useState('');
  const [error, setError] = useState('');

  const templates = useQuery({
    queryKey: ['studio-eval-templates', ...scope],
    queryFn: listEvalTemplates,
    retry: false,
  });

  const graders = useQuery({
    queryKey: ['studio-eval-graders', ...scope],
    queryFn: listEvalGraders,
    retry: false,
  });

  const handleInstantiate = async (tpl: BenchmarkTemplateSummary) => {
    if (busyId || (tpl.kind === 'agent' && !applicationId)) return;
    setBusyId(tpl.id);
    setError('');
    try {
      const res = await instantiateEvalTemplate(tpl.id, tpl.kind === 'agent' ? applicationId : undefined);
      onCreated(res.kind, res.suite.id, res.suite.name);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusyId('');
    }
  };

  if (templates.isLoadingError && graders.isLoadingError) {
    return <div className="evalc-templates-stage">
      <StudioQueryError error={templates.error} busy={templates.isFetching || graders.isFetching}
        retry={() => Promise.all([templates.refetch(), graders.refetch()])} />
    </div>;
  }

  return (
    <div className="evalc-templates-stage">
      {error && (
        <div className="obs-alert-card obs-alert-card--critical" role="alert">
          {error}
        </div>
      )}

      <section>
        <div className="evalc-section-head">
          <h2>
            <Sparkles aria-hidden="true" />
            内置黄金评测模板库
          </h2>
          <span className="evalc-note">
            {applicationId ? '模板会生成一套可编辑的评测数据。智能体机评需先人工确认。' :
              '使用智能体模板前，请先在顶部选择所属智能体。Skills 模板可直接使用。'}
          </span>
        </div>

        {templates.isError && <StudioQueryError error={templates.error} busy={templates.isFetching}
          retry={() => templates.refetch()}/>}
        {templates.isPending && <p role="status">正在读取模板…</p>}
        {templates.isSuccess && !templates.data.items.length && <p className="evalc-catalog-empty">当前暂无模板。</p>}
        <div className="evalc-template-grid">
          {(templates.data?.items ?? []).map((tpl) => (
            <article key={tpl.id} className="evalc-template-card">
              <header>
                {tpl.kind === 'skill' ?
                  <span className="evalc-icon evalc-icon--teal"><FileCode2 aria-hidden="true"/></span> :
                  <span className="evalc-icon"><Bot aria-hidden="true"/></span>}
                <div>
                  <h3>{tpl.name}</h3>
                  <span className="evalc-note">{tpl.kind === 'skill' ? 'Skills 评测模板' : '智能体评测模板'}</span>
                </div>
              </header>
              <p>{tpl.description}</p>
              <div className="evalc-row">
                {tpl.tags.map((tag) => (
                  <span key={tag} className="obs-pill">
                    {tag}
                  </span>
                ))}
              </div>
              <footer>
                <span className="evalc-note">{tpl.source}</span>
                <Button size="sm" variant="ghost"
                  disabled={!!busyId || (tpl.kind === 'agent' && !applicationId)}
                  onClick={() => void handleInstantiate(tpl)}
                >
                  {busyId === tpl.id ? '生成中…' : '一键生成并打开'} <ArrowRight />
                </Button>
              </footer>
            </article>
          ))}
        </div>
      </section>

      <section>
        <div className="evalc-section-head">
          <h2>
            <BookOpenCheck aria-hidden="true" />
            内置评分器目录 ({graders.data?.items.length ?? '—'})
          </h2>
          <span className="evalc-note">
            覆盖确定性代码断言（Code）、大模型裁判（Model）与 Skills 专属评分器（Skill）
          </span>
        </div>

        {graders.isError && <StudioQueryError error={graders.error} busy={graders.isFetching}
          retry={() => graders.refetch()}/>}
        {graders.isPending && <p role="status">正在读取评分器…</p>}
        {graders.isSuccess && !graders.data.items.length && <p className="evalc-catalog-empty">当前暂无评分器。</p>}
        {!!graders.data?.items.length && <div className="evalc-scroll-table">
          <table className="evalc-table evalc-cases">
            <thead>
              <tr>
                <th>评分器类型</th>
                <th>分层</th>
                <th>行业标准来源</th>
                <th>能力说明</th>
              </tr>
            </thead>
            <tbody>
              {(graders.data?.items ?? []).map((g) => (
                <tr key={g.type}>
                  <td><code>{g.type}</code></td>
                  <td data-label="分层">
                    <span
                      className={`obs-pill ${
                        g.tier === 'skill'
                          ? 'obs-pill--tool'
                          : g.tier === 'model'
                            ? 'obs-pill--llm'
                            : 'obs-pill--ok'
                      }`}
                    >
                      {g.tier}
                    </span>
                  </td>
                  <td className="evalc-note" data-label="行业标准来源">{g.source}</td>
                  <td data-label="能力说明">{g.name}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>}
      </section>
    </div>
  );
}
