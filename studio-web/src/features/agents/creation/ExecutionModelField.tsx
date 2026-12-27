import type { ReactNode } from 'react';
import './execution-model.css';

export function ExecutionModelField({children}: {children: ReactNode}) {
  return <div className="agent-execution-field">
    <span>执行模型</span>
    {children}
  </div>;
}
