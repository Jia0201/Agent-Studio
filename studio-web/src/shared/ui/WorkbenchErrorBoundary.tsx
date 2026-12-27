import { Component, type ReactNode } from 'react';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { StudioQueryError } from './QueryFeedback';

interface Props {
  children: ReactNode;
  active?: boolean;
  routeKey?: string;
}

// Only handle render and lazy-import failures. Requests keep their own recovery UI.
export class WorkbenchErrorBoundary extends Component<Props> {
  state = { failed: false, routeKey: this.props.routeKey };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  static getDerivedStateFromProps({ routeKey, active }: Props, state: { routeKey?: string }) {
    if (active !== false && routeKey !== state.routeKey) return { failed: false, routeKey };
    return null;
  }

  render() {
    if (!this.state.failed) return this.props.children;
    if (this.props.active === false) return null;
    // React.lazy caches rejected imports. Reload only at the user's request.
    return (
      <div className="studio-render-error">
        <StudioQueryError error={serviceUnavailable} label="重新加载页面" retry={() => window.location.reload()} />
      </div>
    );
  }
}
