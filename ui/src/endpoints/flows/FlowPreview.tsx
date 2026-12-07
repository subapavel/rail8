import { Skeleton, Typography } from 'antd';
import { useEffect, useState } from 'react';
import { useText } from '../../language';
import { RoutePicture } from '../../RoutePicture';
import type { FlowsApi, FlowText } from './api';
import { routeOf, type Route } from './route';
import type { ServedSystems } from './types';

type Read = { kind: 'reading' } | { kind: 'read'; route: Route | null } | { kind: 'failed' };

/**
 * Gives the flow files under a folder by their paths, and the systems of the node's environment, which name the
 * connections the flows go through; rejects when the files cannot be read.
 */
export type FlowReads = (folder: string) => Promise<{ files: ReadonlyMap<string, FlowText>; systems: ServedSystems }>;

/**
 * Reads the flow files under a folder through `api`, with the systems of the node's environment, one read per folder at
 * a time: every caller that asks while a read is under way shares it, and one that asks after it is answered starts a
 * new one, so it reads the files and the systems as they are then.
 */
export function sharedReads(api: FlowsApi): FlowReads {
  const reading = new Map<string, ReturnType<FlowReads>>();
  return (folder) => {
    let shared = reading.get(folder);
    if (shared === undefined) {
      shared = Promise.all([api.readUnder(folder), api.systems()]).then(([files, systems]) => ({ files: new Map(files.map((file) => [file.path, file])), systems }));
      reading.set(folder, shared);
      const forget = () => reading.delete(folder);
      shared.then(forget, forget);
    }
    return shared;
  };
}

/**
 * The route of the flow file at `path`, which goes by `name`, as a small picture in one line: where its messages come
 * from, its steps and where they go, read from the file among those `reads` gives under `folder`. A placeholder while
 * they are read; a file that cannot be read, is not among them, or is no flow that can be drawn, says so.
 */
export function FlowPreview({ reads, folder, path, name }: { reads: FlowReads; folder: string; path: string; name: string }) {
  const texts = useText();
  const [read, setRead] = useState<Read>({ kind: 'reading' });

  useEffect(() => {
    let live = true;
    reads(folder).then(
      ({ files, systems }) => {
        const file = files.get(path);
        if (live) setRead(file === undefined ? { kind: 'failed' } : { kind: 'read', route: routeOf(file.text, { ...file.context, steps: undefined, systems }, texts) });
      },
      () => live && setRead({ kind: 'failed' }),
    );
    return () => {
      live = false;
    };
  }, [reads, folder, path, texts]);

  if (read.kind === 'reading') return <Skeleton.Input active size="small" aria-hidden />;
  if (read.kind === 'failed' || read.route === null) return <Typography.Text type="secondary">{texts.t('flows.route.unread')}</Typography.Text>;
  const { from, steps, to } = read.route;
  return <RoutePicture label={texts.t('flows.route', { name })} from={from} steps={steps.map((step) => ({ name: step }))} to={to} />;
}
