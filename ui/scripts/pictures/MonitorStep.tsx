import { ProCard } from '@ant-design/pro-components';
import { Alert, Button, Col, Descriptions, Flex, Row, Segmented, Table, Typography } from 'antd';
import { useState } from 'react';
import { Page } from '../../src/Page';
import { useMay } from '../../src/SessionGate';
import { useText } from '../../src/language';
import { StateTag } from '../../src/rows';
import { duration, ownStepWords } from '../../src/messages/progress';
import type { Status, StepRecord } from '../../src/messages/admin';
import { TraceDialog, useFlowTrace } from './MonitorTrace';
import { TraceExchange } from './TraceExchange';
import cs from '../../locales/cs/pictures/monitor.json';
import { time, type Flow, type Sample } from './monitor-data';

const colors = { completed: 'success', failed: 'error', running: 'processing', cancelled: 'default' } as const;
export const statusTag = (status: Status) => <StateTag status={colors[status]} text={cs[status]} />;
const outcome = (step: StepRecord) => (
  <StateTag
    status={step.outcome === 'FAILED' ? 'error' : step.outcome === 'FILTERED' ? 'default' : 'success'}
    text={step.outcome === 'FAILED' ? cs.resultError : step.outcome === 'FILTERED' ? cs.resultFiltered : cs.resultOk}
  />
);

function Inspector({ sample, step, flow, configure }: { sample: Sample; step: StepRecord; flow: Flow; configure: () => void }) {
  const mayRead = useMay('message.body') === true;
  const { windows, now } = useFlowTrace();
  const expires = windows[flow.id]?.to;
  const texts = useText();
  const title = step.step === 0 ? cs.receive : ownStepWords(texts, step);
  return (
    <ProCard headerBordered title={<h2>{cs.detail + ' · ' + title}</h2>}>
      <Flex vertical gap="middle">
        <Flex gap="small" align="center">
          {outcome(step)}
          <Typography.Text type="secondary">
            {time(step.startedAt, true)} · {duration(texts, step.wallNanos)}
          </Typography.Text>
        </Flex>
        {step.error && <Alert type="error" showIcon title={step.error.split('\n')[0]} />}
        {sample.captured ? (
          mayRead ? (
            <TraceExchange sample={sample} flow={flow} step={step} />
          ) : (
            <Alert type="info" title={cs.bodyDenied} />
          )
        ) : (
          <Alert
            type="info"
            showIcon
            title={cs.unavailable}
            description={
              <>
                {expires && expires > now ? cs.until + ' ' + time(expires) + '.' : cs.future}{' '}
                <Button type="link" className="rail8-link" onClick={configure}>
                  {cs.window}
                </Button>
              </>
            }
          />
        )}
      </Flex>
    </ProCard>
  );
}

export function MonitorStep({
  sample,
  flow,
  baseline,
  openMessage,
}: {
  sample: Sample;
  flow: Flow;
  baseline?: () => void;
  openMessage: (row: Sample) => void;
}) {
  const texts = useText();
  const [dialog, setDialog] = useState(false);
  const [attempt, setAttempt] = useState(sample.attempts);
  const [selected, setSelected] = useState(sample.steps.at(-1)!.step);
  const steps = sample.steps.filter((s) => s.attempt === attempt);
  const step = steps.find((s) => s.step === selected) ?? steps.at(-1)!;
  const facts = (
    <Descriptions
      size="small"
      column={{ xs: 1, sm: 2, lg: 3 }}
      items={[
        { key: 'flow', label: cs.flow, children: flow.name },
        { key: 'pkg', label: cs.pkg, children: flow.pkg },
        {
          key: 'key',
          label: cs.business,
          children: Object.entries(sample.keys)
            .map(([k, v]) => k + ' = ' + v)
            .join(', '),
        },
        { key: 'sender', label: cs.sender, children: flow.sender },
        { key: 'receiver', label: cs.receiver, children: flow.receiver },
        { key: 'started', label: cs.started, children: time(sample.startedAt, true) },
      ]}
    />
  );
  return (
    <Page
      title={sample.id}
      tags={statusTag(sample.status)}
      content={facts}
      extra={[
        ...(baseline
          ? [
              <Button key="original" onClick={baseline}>
                {cs.baseline}
              </Button>,
            ]
          : []),
        <Button key="trace" onClick={() => setDialog(true)}>
          {cs.window}
        </Button>,
      ]}
    >
      <Flex vertical gap="middle">
        <ProCard
          title={<h2>{cs.history}</h2>}
          headerBordered
          extra={<StateTag status={sample.captured ? 'success' : 'default'} text={sample.captured ? cs.traceSaved : cs.normal} />}
        >
          <Flex gap="middle" align="center" wrap>
            <Segmented
              aria-label={cs.attempts}
              value={attempt}
              onChange={setAttempt}
              options={Array.from({ length: sample.attempts }, (_, i) => ({ value: i + 1, label: cs.attempt + ' ' + (i + 1) }))}
            />
            <Typography.Text type="secondary">
              {time(steps[0]!.startedAt, true)} – {time(Date.parse(steps.at(-1)!.startedAt) + steps.at(-1)!.wallNanos / 1e6, true)} · {flow.name}
            </Typography.Text>
          </Flex>
        </ProCard>
        <Row gutter={[16, 16]}>
          <Col xs={24} xl={10}>
            <ProCard title={<h2>{cs.attemptList}</h2>} headerBordered>
              <Table<StepRecord>
                size="small"
                rowKey="step"
                pagination={false}
                dataSource={steps}
                columns={[
                  {
                    title: cs.step,
                    render: (_, s: StepRecord) => (
                      <Button type="link" className="rail8-link" aria-pressed={s.step === step.step} onClick={() => setSelected(s.step)}>
                        {s.step === 0 ? cs.receive : ownStepWords(texts, s)}
                      </Button>
                    ),
                  },
                  { title: cs.start, render: (_, s: StepRecord) => time(s.startedAt, true) },
                  { title: cs.duration, render: (_, s: StepRecord) => duration(texts, s.wallNanos) },
                  { title: cs.outcome, render: (_, s: StepRecord) => outcome(s) },
                ]}
                onRow={(s) => ({ className: s.step === step.step ? 'ant-table-row-selected' : '', onClick: () => setSelected(s.step) })}
              />
            </ProCard>
          </Col>
          <Col xs={24} xl={14}>
            <Inspector sample={sample} flow={flow} step={step} configure={() => setDialog(true)} />
          </Col>
        </Row>
      </Flex>
      {dialog && <TraceDialog flow={flow} close={() => setDialog(false)} openMessage={openMessage} />}
    </Page>
  );
}
