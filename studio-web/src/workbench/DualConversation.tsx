import { useEffect, useRef, type ReactNode } from 'react';
import type { RunView } from '@agent-studio/contracts/legacy/index';

function Branch({side,groups,renderRun,pending}:{side:'A'|'B';groups:RunView[][];renderRun:(run:RunView)=>ReactNode;pending?:ReactNode}) {
  const scroll=useRef<HTMLDivElement>(null),following=useRef(true);
  const revision=groups.flat().filter(run=>run.side===side).map(run=>`${run.id}:${run.text.length}:${run.status}`).join('|');
  useEffect(()=>{const node=scroll.current;if(node&&following.current&&node.scrollHeight>node.clientHeight+1)node.scrollTop=node.scrollHeight-node.clientHeight;},[revision,pending]);
  return <div ref={scroll} className="branch-scroll" data-testid={`branch-scroll-${side}`} onScroll={()=>{const node=scroll.current;if(node)following.current=node.scrollHeight-node.scrollTop-node.clientHeight<70;}}><div className="branch-content">{groups.map(group=>{const run=group.find(item=>item.side===side);return <section className="turn" key={group[0].turnId}><div className="user-line"><div className="user-message">{group[0].snapshot.input}</div></div>{run?renderRun(run):<p className="hint">此轮没有 {side} 分支运行</p>}</section>;})}{pending}</div></div>;
}
export function DualConversation({groups,renderRun,pending}:{groups:RunView[][];renderRun:(run:RunView)=>ReactNode;pending?:ReactNode}) {
  return <div className="dual-conversation"><div className="dual-columns"><Branch side="A" groups={groups} renderRun={renderRun} pending={pending}/><Branch side="B" groups={groups} renderRun={renderRun} pending={pending}/></div></div>;
}
