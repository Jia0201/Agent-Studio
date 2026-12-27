import {beginInitialEntry} from '@/shared/api/initialEntry';
import {watchUpdates} from './watchUpdates';

beginInitialEntry();

if (import.meta.hot) {
  const notice = document.getElementById('studio-load-error');
  if (notice) import.meta.hot.dispose(watchUpdates(import.meta.hot, notice));
}
