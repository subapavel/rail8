import { Skeleton, Typography } from 'antd';
import { useEffect, useState } from 'react';
import { useText } from '../../language';
import { RoutePicture } from '../../RoutePicture';
import type { FlowsApi } from './api';
import { routeOf, type Route } from './route';

type Read = { kind: 'reading' } | { kind: 'read'; route: Route | null } | { kind: 'failed' };

/**
 * The route of the flow file at `path`, which goes by `name`, as a small picture in one line: where its messages come
 * from, its steps and where they go, read from the file through `api`. A placeholder while it is read; a file that
 * cannot be read, or is no flow that can be drawn, says so.
 */
export function FlowPreview({ api, path, name }: { api: FlowsApi; path: string; name: string }) {
  const texts = useText();
  const [read, setRead] = useState<Read>({ kind: 'reading' });

  useEffect(() => {
    const abort = new AbortController();
    api.read(path, abort.signal).then(
      ({ file }) => !abort.signal.aborted && setRead({ kind: 'read', route: routeOf(file.text, { ...file.context, steps: undefined }, texts) }),
      () => !abort.signal.aborted && setRead({ kind: 'failed' }),
    );
    return () => abort.abort();
  }, [api, path, texts]);

  if (read.kind === 'reading') return <Skeleton.Input active size="small" aria-hidden />;
  if (read.kind === 'failed' || read.route === null) return <Typography.Text type="secondary">{texts.t('flows.route.unread')}</Typography.Text>;
  const { from, steps, to } = read.route;
  return <RoutePicture label={texts.t('flows.route', { name })} from={from} steps={steps.map((step) => ({ name: step }))} to={to} />;
}
