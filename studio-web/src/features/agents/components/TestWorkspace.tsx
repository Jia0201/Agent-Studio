import { commitStudioLocation } from '@/router';
import { EvalCenterWorkspace } from '@/features/eval/EvalCenterWorkspace';

/** The single-agent entry uses the same approvals, runner and review state as the evaluation center. */
export function TestWorkspace({ applicationId, onRun }: {
  applicationId: string;
  onRun: (id: string, sessionId?: string) => void;
}) {
  return <EvalCenterWorkspace applicationId={applicationId} onHref={commitStudioLocation} onRun={onRun}/>;
}
