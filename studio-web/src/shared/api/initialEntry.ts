import { api } from './client';

let initial: Promise<unknown> | undefined;

export function beginInitialEntry(): void {
  initial = api('/studio/resource-entry');
  // A signed-out response may arrive while the workbench modules are still loading.
  void initial.catch(() => {});
}

export function takeInitialEntry<T = unknown>(): Promise<T> | undefined {
  const request = initial as Promise<T> | undefined;
  initial = undefined;
  return request;
}
