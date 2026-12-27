import {useEffect, useState} from 'react';
import type {ChannelClient, MobilePresentation} from './channel';

type Icon = {assetId:string; src:string; onError:() => void};

export function watchHomeIcon(client: ChannelClient, assetId: string, sessionId: string | undefined,
  update: (icon?: Icon) => void) {
  const controller = new AbortController();
  const {signal} = controller;
  let src: string | undefined;
  function dispose() {
    controller.abort();
    if (src) URL.revokeObjectURL(src);
    src = undefined;
  }
  // Skip discarded mounts and ignore late replies when a different home is selected.
  queueMicrotask(async () => {
    if (signal.aborted) return;
    try {
      const blob = await client.homeIcon(assetId, sessionId, signal);
      if (!blob || signal.aborted) return;
      src = URL.createObjectURL(blob);
      update({assetId, src, onError() {
        if (signal.aborted) return;
        dispose();
        update();
      }});
    } catch {
      // An unavailable icon should leave the default mark and never interrupt chat.
      if (!signal.aborted) update();
    }
  });
  return dispose;
}

export function useHomeIcon(client: ChannelClient, initial: MobilePresentation,
  current: MobilePresentation, sessionId: string, expired: boolean) {
  const assetId = expired ? undefined : current.document.iconAssetId;
  const historical = sessionId && (current.homeId !== initial.homeId || current.versionId !== initial.versionId)
    ? sessionId : undefined;
  const [icon, setIcon] = useState<Icon>();
  useEffect(() => {
    setIcon(undefined);
    if (assetId) return watchHomeIcon(client, assetId, historical, setIcon);
  }, [client, assetId, historical]);
  return icon?.assetId === assetId ? icon : undefined;
}
