import { workbenchScope } from '@/shared/api/workbenchServices';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowRight, BookOpenCheck, Sparkles } from 'lucide-react';
import { Button } from '@/shared/ui';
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

  return (
    <div className="evalc-templates-stage">
      {(templates.error || graders.error) && (
        <div className="obs-alert-card obs-alert-card--critical" role="alert">
          {errorText(templates.error ?? graders.error)}
        </div>
      )}
      {error && (
        <div className="obs-alert-card obs-alert-card--critical" role="alert">
          {error}
        </div>
      )}

      <section>
        <div className="evalc-section-head">
          <h2>
            <Sparkles style={{ width: 16, height: 16, display: 'inline', marginRight: 6 }} />
            内置黄金评测模板库
          </h2>
          <span style={{ fontSize: 12, color: '#6b7280' }}>
            {applicationId ? '模板会生成一套可编辑的评测数据。智能体机评需先人工确认。' :
              '使用智能体模板前，请在右上角选择所属智能体。Skills 模板可直接使用。'}
          </span>
        </div>

        {templates.isPending && <p role="status">正在读取模板…</p>}
        {templates.isSuccess && !templates.data.items.length && <p>当前暂无模板。</p>}
        <div className="evalc-template-grid">
          {(templates.data?.items ?? []).map((tpl) => (
            <article key={tpl.id} className="evalc-template-card">
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                <span className={`obs-pill ${tpl.kind === 'skill' ? 'obs-pill--tool' : 'obs-pill--llm'}`}>
                  {tpl.kind === 'skill' ? 'Skills 评测模板' : '智能体评测模板'}
                </span>
                <span style={{ fontSize: 11, color: '#6b7280' }}>{tpl.source}</span>
              </div>
              <h3>{tpl.name}</h3>
              <p>{tpl.description}</p>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                {tpl.tags.map((tag) => (
                  <span key={tag} className="obs-pill">
                    {tag}
                  </span>
                ))}
              </div>
              <div style={{ marginTop: 'auto', paddingTop: 6 }}>
                <Button
                  disabled={!!busyId || (tpl.kind === 'agent' && !applicationId)}
                  onClick={() => void handleInstantiate(tpl)}
                >
                  {busyId === tpl.id ? '生成中…' : '一键生成并打开'} <ArrowRight />
                </Button>
              </div>
            </article>
          ))}
        </div>
      </section>

      <section>
        <div className="evalc-section-head">
          <h2>
            <BookOpenCheck style={{ width: 16, height: 16, display: 'inline', marginRight: 6 }} />
            内置评分器目录 ({graders.data?.items.length ?? '—'})
          </h2>
          <span style={{ fontSize: 12, color: '#6b7280' }}>
            覆盖确定性代码断言（Code）、大模型裁判（Model）与 Skills 专属评分器（Skill）
          </span>
        </div>

        {graders.isPending && <p role="status">正在读取评分器…</p>}
        {graders.isSuccess && !graders.data.items.length && <p>当前暂无评分器。</p>}
        <div className="evalc-scroll-table">
          <table className="evalc-table">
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
                  <td>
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
                  <td style={{ fontSize: 12, color: '#4b5563' }}>{g.source}</td>
                  <td>{g.name}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
