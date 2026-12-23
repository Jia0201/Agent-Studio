import { forwardRef, type ReactNode } from 'react';
import { Plus, SlidersHorizontal } from 'lucide-react';
import { Button } from '@/shared/ui';

import { WorkbenchTopbar } from '@/layout/WorkbenchTopbar';

export const ChatTopbar = forwardRef<
  HTMLButtonElement,
  {
    modalities?: ReactNode;
    operationModes?: ReactNode;
    modelPickers?: ReactNode;
    saveExperiment?: ReactNode;
    dual: boolean;
    running: boolean;
    sidebarOpen: boolean;
    debugOpen: boolean;
    environment: string;
    mockEnabled: boolean;
    toggleMode: (dual: boolean) => void;
    openSidebar: () => void;
    toggleDebug: () => void;
    newConversation: () => void;
  }
>(
  (
    {
      modalities,
      operationModes,
      modelPickers,
      saveExperiment,
      dual,
      running,
      sidebarOpen,
      debugOpen,
      environment,
      mockEnabled,
      toggleMode,
      openSidebar,
      toggleDebug,
      newConversation,
    },
    ref
  ) => (
    <WorkbenchTopbar
      sidebarOpen={sidebarOpen}
      openSidebar={openSidebar}
      environment={environment}
      mockEnabled={mockEnabled}
      testId="chat-topbar"
      modes={
        <>
          {modalities}
          {(modelPickers || operationModes) && <span className="topbar-mode-divider" aria-hidden="true" />}
          {operationModes}
          {modelPickers && <div className="segment" role="group" aria-label="运行模式">
            <button
              className={!dual ? 'active' : ''}
              aria-pressed={!dual}
              disabled={running}
              onClick={() => toggleMode(false)}
            >
              单模型
            </button>
            <button
              className={dual ? 'active' : ''}
              aria-pressed={dual}
              disabled={running}
              onClick={() => toggleMode(true)}
            >
              双模型
            </button>
          </div>}
          {modelPickers}
        </>
      }
    >
      {saveExperiment}
      <Button
        ref={ref}
        aria-controls="debug-panel"
        aria-expanded={debugOpen}
        onClick={toggleDebug}
      >
        <SlidersHorizontal />
        调试
      </Button>
      <Button variant="default" onClick={newConversation}>
        <Plus />
        新对话
      </Button>
    </WorkbenchTopbar>
  )
);
ChatTopbar.displayName = 'ChatTopbar';
