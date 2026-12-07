import { Skeleton, Typography } from 'antd';
import { useEffect, useState } from 'react';
import { useText } from '../../language';
import { RoutePicture } from '../../RoutePicture';
import type { TextBundle } from '../componentTexts';
import { adapterTextsOf } from './adapterForm';
import type { FlowsApi, FlowText } from './api';
import { routeOf, type Route } from './route';
import type { FlowIngress, ServedSystems } from './types';

type Read = { kind: 'reading' } | { kind: 'read'; route: Route | null } | { kind: 'failed' };

/**
 * Gives the flow files under a folder by their paths, the systems of the node's environment, which name the connections
 * the flows go through, and where the node takes requests, which names its adapters (undefined when the node could not
 * be asked); rejects when the files cannot be read.
 */
export type FlowReads = (folder: string) => Promise<{ files: ReadonlyMap<string, FlowText>; systems: ServedSystems; ingress: FlowIngress | undefined }>;

/**
 * Reads the flow files under a folder through `api`, with the systems of the node's environment and where the node takes
 * requests, one read per folder at a time: every caller that asks while a read is under way shares it, and one that asks
 * after it is answered starts a new one, so it reads the files, the systems and the adapters as they are then.
 */
export function sharedReads(api: FlowsApi): FlowReads {
  const reading = new Map<string, ReturnType<FlowReads>>();
  return (folder) => {
    let shared = reading.get(folder);
    if (shared === undefined) {
      shared = Promise.all([api.readUnder(folder), api.systems(), api.ingress()]).then(([files, systems, ingress]) => ({
        files: new Map(files.map((file) => [file.path, file])),
        systems,
        ingress,
      }));
      reading.set(folder, shared);
      const forget = () => reading.delete(folder);
      shared.then(forget, forget);
    }
    return shared;
  };
}

/** What a flow's route preview reads its files from, and the translations of the adapters' texts it names them by. */
export interface FlowPreviewProps {
  reads: FlowReads;
  /** The translations of the texts of the component of `scheme` into `language`: null when the node has none. */
  componentTexts: (scheme: string, language: string) => Promise<TextBundle | null>;
  folder: string;
  path: string;
  name: string;
}

/**
 * The route of the flow file at `path`, which goes by `name`, as a small picture in one line: where its messages come
 * from, its steps and where they go, read from the file among those `reads` gives under `folder`, its adapters named by
 * their titles in the language shown. A placeholder while they are read; a file that cannot be read, is not among them,
 * or is no flow that can be drawn, says so.
 */
export function FlowPreview({ reads, componentTexts, folder, path, name }: FlowPreviewProps) {
  const texts = useText();
  const [read, setRead] = useState<Read>({ kind: 'reading' });

  useEffect(() => {
    let live = true;
    reads(folder).then(
      async ({ files, systems, ingress }) => {
        const file = files.get(path);
        if (file === undefined) return live && setRead({ kind: 'failed' });
        const adapterTexts = await adapterTextsOf(ingress, texts.language, componentTexts);
        const context = { ...file.context, steps: undefined, systems, ...(ingress === undefined ? {} : { ingress }), adapterTexts };
        if (live) setRead({ kind: 'read', route: routeOf(file.text, context, texts) });
      },
      () => live && setRead({ kind: 'failed' }),
    );
    return () => {
      live = false;
    };
  }, [reads, componentTexts, folder, path, texts]);

  if (read.kind === 'reading') return <Skeleton.Input active size="small" aria-hidden />;
  if (read.kind === 'failed' || read.route === null) return <Typography.Text type="secondary">{texts.t('flows.route.unread')}</Typography.Text>;
  const { from, steps, to } = read.route;
  return <RoutePicture label={texts.t('flows.route', { name })} from={from} steps={steps.map((step) => ({ name: step }))} to={to} />;
}
