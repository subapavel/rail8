import { Alert, Descriptions, Flex, Tabs, Typography } from 'antd';
import { useEffect, useState, type ReactNode } from 'react';
import { preciseInstant, useText, type Texts } from '../language';
import { useMay } from '../SessionGate';
import { AdminError, PAYLOAD_SHOWN, type AdminApi, type Observation, type ObservedSide, type Payload, type StepRecord } from './admin';

/** The envelope the recorder actually kept for this row. */
export function snapshotSide({ t }: Texts, step: StepRecord): string {
  if (step.step === 0) return t('messages.inspect.arrival');
  if (step.outcome === 'FAILED') return t('messages.inspect.input');
  if (step.outcome === 'FILTERED') return t('messages.inspect.filtered');
  return t('messages.inspect.output');
}

function Fields({ values, empty }: { values?: Record<string, unknown>; empty: string }) {
  const { t } = useText();
  if (values === undefined) return <Typography.Text type="secondary">{t('messages.inspect.unavailable')}</Typography.Text>;
  const entries = Object.entries(values);
  if (!entries.length) return <Typography.Text type="secondary">{empty}</Typography.Text>;
  return <Descriptions size="small" column={1} bordered items={entries.map(([key, value]) => ({
    key, label: key, children: <span className="rail8-step-value">{typeof value === 'string' && value !== '' ? value : JSON.stringify(value)}</span>,
  }))} />;
}

type Selection = { api: AdminApi; id: string; execution: string; visit: string };

function SideBody({ api, id, execution, visit, side, record }: Selection & { side: 'input' | 'output'; record: ObservedSide }) {
  const { t } = useText();
  const may = useMay('message.body');
  const [payload, setPayload] = useState<Payload>();
  const [failed, setFailed] = useState<Error>();
  useEffect(() => {
    let active = true;
    if (may === true && record.availability === 'verified') {
      api.sidePayload?.(id, execution, visit, side).then(
        body => { if (active) setPayload(body); }, (e: unknown) => { if (active) setFailed(e instanceof Error ? e : new Error(String(e))); });
    }
    return () => { active = false; };
  }, [api, id, execution, visit, side, may, record.availability]);
  if (may !== true) return <Typography.Text type="secondary">{may}</Typography.Text>;
  if (record.availability !== 'verified') return <Typography.Text>{t('messages.visit.availability', { reason: record.availability === 'failed-capture' ? 'failedCapture' : record.availability })}</Typography.Text>;
  if (failed instanceof AdminError && (failed.code === 'capture_unavailable' || failed.status === 410)) {
    return <Typography.Text>{t('messages.visit.availability', { reason: failed.status === 410 ? 'lost' : 'temporary' })}</Typography.Text>;
  }
  if (failed) return <Alert type="error" title={t('messages.payload.unread')} description={failed.message} />;
  if (!payload) return <Typography.Text>{t('messages.payload.loading')}</Typography.Text>;
  return <Flex vertical><Typography.Text>{t('messages.payload.facts', { type: payload.contentType, size: record.size })}</Typography.Text>
    {!payload.complete && <Alert type="info" title={t('messages.payload.part', { shown: PAYLOAD_SHOWN, size: record.size })} />}
    <pre className="rail8-payload">{payload.text}</pre></Flex>;
}

export function VisitInspector(selection: Selection) {
  return <SelectedVisit key={JSON.stringify([selection.id, selection.execution, selection.visit])} {...selection} />;
}

function SelectedVisit(selection: Selection) {
  const { api, id, execution, visit } = selection;
  const { t } = useText();
  const [row, setRow] = useState<Observation>();
  const [error, setError] = useState<string>();
  useEffect(() => {
    let active = true;
    api.observation?.(id, execution, visit).then(
      v => { if (active) setRow(v); }, (e: unknown) => { if (active) setError(String(e)); });
    return () => { active = false; };
  }, [api, id, execution, visit]);
  if (error) return <Alert type="error" title={t('messages.unread')} description={error} />;
  if (!row) return <Typography.Text>{t('messages.loading')}</Typography.Text>;
  const items = (['input', 'output'] as const).flatMap(side => {
    const record = row[side];
    if (!record) return [];
    return [{ key: side, label: t('messages.visit.role', { role: record.role === 'first-forwarded' ? 'forwarded' : record.role }), children: <Flex vertical gap="small">
      <Typography.Text type="secondary">{t('messages.id')} · {record.message} · {record.mediaType}</Typography.Text>
      {record.incomplete && <Alert type="warning" title={t('messages.visit.incomplete')} />}
      <Tabs size="small" destroyOnHidden defaultActiveKey="headers" items={[
        { key: 'headers', label: t('messages.inspect.headers'), children: <Fields values={record.headers} empty={t('messages.inspect.noHeaders')} /> },
        { key: 'props', label: t('messages.inspect.props'), children: <Fields values={record.properties} empty={t('messages.inspect.noProps')} /> },
        { key: 'payload', label: t('messages.payload'), children: <SideBody {...selection} side={side} record={record} /> },
      ]} /></Flex> }];
  });
  return <Flex vertical>
    {row.cause && <Typography.Text type="danger">{row.cause}</Typography.Text>}
    {row.discarded && <Typography.Text>{t('messages.visit.discarded')}</Typography.Text>}
    <Tabs destroyOnHidden items={[...items, { key: 'log', label: t('messages.inspect.log'), children: <StepLog log={row.log} /> }]} />
  </Flex>;
}

function StepLog({ log }: { log: StepRecord['log'] }) {
  const texts = useText();
  const { t } = texts;
  if (!log) return <Typography.Text type="secondary">{t('messages.inspect.unavailable')}</Typography.Text>;
  return (
    <Flex vertical gap="small">
      {log.lines.length === 0 && <Typography.Text type="secondary">{t('messages.inspect.noLog')}</Typography.Text>}
      {log.lines.map((line, i) => (
        <div key={i}>
          <Typography.Text type="secondary">{preciseInstant(texts, line.at)} · <b>{line.level}</b> · <span>{line.logger}</span></Typography.Text>
          <div className="rail8-step-value">{line.text}</div>
          {line.thrown && <Typography.Text type="danger" className="rail8-step-value">{line.thrown}</Typography.Text>}
        </div>
      ))}
      {log.dropped > 0 && <Alert showIcon type="warning" title={t('messages.inspect.dropped', { count: log.dropped })} />}
    </Flex>
  );
}

export function StepInspector({ step, payload }: { step: StepRecord; payload: ReactNode }) {
  const texts = useText();
  const { t } = texts;
  return (
    <section aria-label={t('messages.inspect.region', { step: step.step, attempt: step.attempt })}>
      <Typography.Text strong>{snapshotSide(texts, step)}</Typography.Text>
      <Tabs size="small" defaultActiveKey="headers" items={[
        { key: 'payload', label: t('messages.payload'), children: payload },
        { key: 'headers', label: t('messages.inspect.headers'), children: <Fields values={step.headers} empty={t('messages.inspect.noHeaders')} /> },
        { key: 'props', label: t('messages.inspect.props'), children: <Fields values={step.props} empty={t('messages.inspect.noProps')} /> },
        { key: 'log', label: t('messages.inspect.log'), children: <StepLog log={step.log} /> },
      ]} />
    </section>
  );
}
