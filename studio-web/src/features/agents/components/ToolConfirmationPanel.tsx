import { ShieldCheck } from 'lucide-react';
import type { ToolReview } from '../hooks/useToolConfirmations';
import { ScriptApprovalActions } from './ScriptApprovalActions';

const messages = {
  sending: '正在提交决定…',
  accepted: '决定已受理，等待本次运行更新。',
  unknown: '决定是否送达尚不明确。请刷新运行状态，不会重复提交。',
  denied: '当前无法提交该决定，请核对权限并刷新运行状态。',
  conflict: '确认单已处理或失效，请刷新运行状态。',
};

export function ToolConfirmationPanel({review, cancelling, onRefresh, scriptAuthorized = false}: {
  review?: ToolReview; cancelling?: boolean; onRefresh?: () => void; scriptAuthorized?: boolean;
}) {
  return <section className="as-tool-review" aria-label="工具调用确认">
    <h3><ShieldCheck aria-hidden="true"/>工具调用确认</h3>
    {review?.items.length ? <>
      <p>每项决定只适用于本次调用。拒绝工具不会取消整轮对话。本次运行提前结束时，审批单随即失效。</p>
      {review.items.map(({ticket, outcome, expired}) => {
        const reason = outcome ? messages[outcome] : expired ? '确认单已过期。' :
          cancelling ? '正在取消运行。' : !ticket.canDecide ? '当前不可提交决定。' : '';
        return <article key={ticket.id} aria-label={ticket.toolName}>
          <div className="as-tool-review__tool">
            {ticket.toolName === 'studio_python' ? <strong>运行 Python 脚本</strong> :
              ticket.targetMemberName?.trim() ?
              <strong>委派给 {ticket.targetMemberName} <code>{ticket.toolName}</code></strong> :
              <strong>{ticket.toolName}</strong>}
            <time dateTime={ticket.expiresAt}>审批单到期 {new Date(ticket.expiresAt).toLocaleString('zh-CN')}</time>
          </div>
          {ticket.toolName === 'studio_python' &&
            <p>仅批准本次脚本在独立禁网沙箱中运行，允许读取本轮附件。拒绝后脚本不会执行。</p>}
          <details>
            <summary>调用标识</summary>
            <p>确认单 <code>{ticket.id}</code></p>
            {ticket.inputSha256 && <p>{ticket.toolName === 'studio_python' ? '脚本摘要' : '入参摘要'} SHA-256 <code>{ticket.inputSha256}</code></p>}
          </details>
          {reason ? <p role="status">{reason}</p> : ticket.toolName === 'studio_python' ?
            <ScriptApprovalActions review={review} ticket={ticket} authorized={scriptAuthorized}
              key={JSON.stringify([review.sessionId,review.runId,ticket.id,ticket.inputSha256,ticket.expiresAt,scriptAuthorized])}/> :
            <div className="as-inline-actions">
              <button className="as-button" type="button" onClick={() => review.decide(ticket, 'reject')}>拒绝</button>
              <button className="as-button as-button--primary" type="button" onClick={() => review.decide(ticket, 'approve')}>同意本次调用</button>
            </div>}
        </article>;
      })}
    </> : <p role="status">暂未读取到可核对的确认单，请刷新运行状态。</p>}
    {onRefresh && (!review?.items.length || review.items.some(item => item.expired ||
       (item.outcome && item.outcome !== 'sending'))) &&
      <button className="as-button" type="button" onClick={review?.refresh ?? onRefresh}>刷新确认状态</button>}
  </section>;
}
