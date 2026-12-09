import {api} from './api';
import type {Entry} from './features/studio/resourceEntry';

let initial:Promise<Entry>|undefined;

export function beginInitialEntry() {
  initial=api<Entry>('/studio/resource-entry');
  // A signed-out response may arrive while the workbench modules are still loading.
  void initial.catch(()=>{});
}

export function takeInitialEntry() {
  const request=initial;
  initial=undefined;
  return request;
}
