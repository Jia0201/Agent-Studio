import { useEffect, useState } from 'react';
import {
  commitStudioLocation,
  currentPathname,
  currentSearchParams,
  subscribeLocationChange,
} from '@/router';

/** Keep directory state in the URL; the directory remains mounted behind its detail. */
export function useResourceLocation() {
  const [query, setQuery] = useState(currentSearchParams);

  useEffect(
    () => subscribeLocationChange(() => setQuery(currentSearchParams())),
    []
  );

  const change = (values: Record<string, string | null>, replace = false) => {
    const next = currentSearchParams();
    for (const [key, value] of Object.entries(values)) {
      if (value === null || value === '') next.delete(key);
      else next.set(key, value);
    }
    const basePath = currentPathname() || '/skills';
    const href = `${basePath}${next.size ? `?${next}` : ''}`;
    const proceed = () => commitStudioLocation(href, replace);
    if (
      replace ||
      window.dispatchEvent(
        new CustomEvent('studio:before-navigate', {
          cancelable: true,
          detail: { href, proceed },
        })
      )
    ) {
      proceed();
    }
  };

  const page = Math.max(
    1,
    Math.min(100_000, Math.floor(Number(query.get('page'))) || 1)
  );
  const size = Number(query.get('pageSize'));
  const pageSize = (size === 24 || size === 48 ? size : 12) as 12 | 24 | 48;

  return {
    query,
    change,
    page,
    pageSize,
    id: query.get('resource') ?? '',
    search: query.get('search') ?? '',
  };
}
