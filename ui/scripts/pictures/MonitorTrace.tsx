import { Alert, Button, Descriptions, Flex, Modal, Select, Table, Typography } from 'antd';
import { createContext, useContext, useEffect, useReducer, useState, type ReactNode } from 'react';
import cs from '../../locales/cs/pictures/monitor.json';
import type { AdminApi } from '../../src/messages/admin';
import { flows, initialTraceEnd, initialTraceStart, nextDelivery, samples, time, type Flow, type Sample } from './monitor-data';
import { NOW } from './world';

type Session = { id: number; from: number; to: number };
type State = { windows: Record<string, Session>; incoming: Sample[]; lastSession: number };
type Action = { type: 'start'; flow: Flow; at: number; minutes: number } | { type: 'stop' | 'arrival'; flow: Flow; at: number };
function update(state: State, action: Action): State {
  const { flow, at } = action;
  const session = state.windows[flow.id];
  const active = session && at >= session.from && at < session.to;
  if (action.type === 'start') {
    if (active) return state;
    const id = state.lastSession + 1;
    return { ...state, lastSession: id, windows: { ...state.windows, [flow.id]: { id, from: at, to: at + action.minutes * 60_000 } } };
  }
  if (!active) return state;
  if (action.type === 'stop') return { ...state, windows: { ...state.windows, [flow.id]: { ...session, to: at } } };
  const sample = nextDelivery(flow, at, state.incoming.length + 1);
  return { ...state, incoming: [{ ...sample, traceSession: session.id }, ...state.incoming] };
}

type Trace = { data?: Sample[]; now: number; windows: State['windows']; perform: (flow: Flow, type: Action['type'], minutes?: number) => void };
const ctx = createContext<Trace | null>(null);
export function useFlowTrace() {
  const trace = useContext(ctx);
  if (!trace) throw new Error('Missing picture trace provider');
  return trace;
}

export function MonitorTrace({ children, api, historical }: { children: ReactNode; api: AdminApi; historical: boolean }) {
  const [origin] = useState(Date.now);
  const [now, tick] = useState(+NOW);
  const [base, setBase] = useState<Sample[]>();
  const [state, dispatch] = useReducer(update, {
    windows: { [flows[0]!.id]: { id: 0, from: initialTraceStart, to: historical ? +NOW : initialTraceEnd } },
    lastSession: 0,
    incoming: [],
  });
  useEffect(() => {
    let mounted = true;
    void samples(api).then((rows) => {
      if (mounted) setBase(rows);
    });
    return () => {
      mounted = false;
    };
  }, [api]);
  useEffect(() => {
    const timer = setInterval(() => tick(+NOW + Date.now() - origin), 1000);
    return () => clearInterval(timer);
  }, [origin]);
  function perform(flow: Flow, type: Action['type'], minutes = 10) {
    const at = +NOW + Date.now() - origin;
    tick(at);
    dispatch(type === 'start' ? { type, flow, at, minutes } : { type, flow, at });
  }
  return <ctx.Provider value={{ data: base && [...state.incoming, ...base], now, windows: state.windows, perform }}>{children}</ctx.Provider>;
}

/** Render the dialog inside the calling workspace tab to inherit Rail8's theme and language. */
export function TraceDialog({ flow, close, openMessage }: { flow: Flow; close: () => void; openMessage: (s: Sample) => void }) {
  const { data, now, windows, perform } = useFlowTrace();
  const [minutes, setMinutes] = useState(10);
  const session = windows[flow.id];
  const active = !!session && session.to > now;
  const recorded = session ? (data ?? []).filter((r) => r.flow === flow.id && r.captured && (r.traceSession ?? 0) === session.id) : [];
  return (
    <Modal
      title={cs.window}
      open
      onCancel={close}
      width={600}
      footer={
        <Flex justify="flex-end" gap="small">
          <Button onClick={close}>{cs.cancel}</Button>
          <Button
            type={active ? 'default' : 'primary'}
            onClick={() => {
              if (active) {
                perform(flow, 'stop');
                close();
              } else perform(flow, 'start', minutes);
            }}
          >
            {active ? cs.stop : cs.enable}
          </Button>
        </Flex>
      }
    >
      <Flex vertical gap="middle">
        <Descriptions
          size="small"
          column={2}
          items={[
            { key: 'flow', label: cs.flow, children: flow.name },
            { key: 'pkg', label: cs.pkg, children: flow.pkg },
          ]}
        />
        {session && (
          <Alert
            showIcon
            type={active ? 'success' : 'info'}
            title={active ? cs.sessionActive : cs.sessionEnded}
            description={
              <>
                {time(session.from, true)} – {time(session.to, true)} · {cs.zone}
              </>
            }
          />
        )}
        {session && (active || recorded.length > 0) && (
          <>
            <Flex justify="space-between" align="center" gap="small" wrap>
              <Typography.Text strong>{cs.sessionMessages + ' · ' + recorded.length}</Typography.Text>
              {active && <Button onClick={() => perform(flow, 'arrival')}>{cs.simulateArrival}</Button>}
            </Flex>
            <Table<Sample>
              size="small"
              rowKey="id"
              dataSource={recorded}
              pagination={{ pageSize: 4, hideOnSinglePage: true, showSizeChanger: false }}
              locale={{ emptyText: cs.awaiting }}
              columns={[
                {
                  title: cs.messageId,
                  render: (_, r) => (
                    <Button
                      type="link"
                      className="rail8-link"
                      onClick={() => {
                        close();
                        openMessage(r);
                      }}
                    >
                      {r.id}
                    </Button>
                  ),
                },
                { title: cs.started, render: (_, r) => time(r.startedAt, true) },
                { title: cs.outcome, render: (_, r) => cs[r.status] },
              ]}
            />
          </>
        )}
        {!active && (
          <>
            <Typography.Text>{cs.scope}</Typography.Text>
            <Flex align="center" gap="middle">
              <Typography.Text>{cs.length}</Typography.Text>
              <Select
                aria-label={cs.length}
                value={minutes}
                onChange={setMinutes}
                options={[5, 10, 15].map((value) => ({ value, label: value + ' ' + cs.minutes }))}
              />
            </Flex>
          </>
        )}
      </Flex>
    </Modal>
  );
}
