import { createRoot, type Root } from 'react-dom/client';
import { BrowserRouter } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { WorkbenchErrorBoundary } from '@/shared/ui/WorkbenchErrorBoundary';
import { App } from './App';
import './styles';

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      retry: false,
      refetchOnWindowFocus: false,
      staleTime: 10_000,
    },
  },
});

declare global {
  interface Window {
    __aiStudioRoot?: Root;
  }
}

const root =
  window.__aiStudioRoot ?? createRoot(document.getElementById('root')!);
window.__aiStudioRoot = root;

root.render(
  <WorkbenchErrorBoundary>
    <QueryClientProvider client={queryClient}>
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </QueryClientProvider>
  </WorkbenchErrorBoundary>
);
