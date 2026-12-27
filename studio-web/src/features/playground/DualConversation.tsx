import type { ReactNode } from 'react';
import { useConversationScroll } from './useConversationScroll';
import { UserMessage } from './components/UserMessage';
import type { RunView } from '@agent-studio/contracts/legacy/index';

function Branch({side,groups,renderRun,pending}:{side:'A'|'B';groups:RunView[][];renderRun:(run:RunView)=>ReactNode;pending?:ReactNode}) {
  const { scrollRef } = useConversationScroll();
  return (
    <div ref={scrollRef} className="branch-scroll" data-testid={`branch-scroll-${side}`}>
      <div className="branch-content">
        {groups.map(group => {
          const run = group.find(item => item.side === side);
          const snapshot = (run ?? group[0]).snapshot;
          return (
            <section className="turn" key={group[0].turnId}>
              <UserMessage attachments={snapshot.attachments}>{snapshot.input}</UserMessage>
              {run ? renderRun(run) : <p className="hint">此轮没有 {side} 分支运行</p>}
            </section>
          );
        })}
        {pending}
      </div>
    </div>
  );
}
export function DualConversation({groups,renderRun,pending}:{groups:RunView[][];renderRun:(run:RunView)=>ReactNode;pending?:ReactNode}) {
  return <div className="dual-conversation"><div className="dual-columns"><Branch side="A" groups={groups} renderRun={renderRun} pending={pending}/><Branch side="B" groups={groups} renderRun={renderRun} pending={pending}/></div></div>;
}
