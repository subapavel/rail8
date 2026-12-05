import { ArrowRightOutlined } from '@ant-design/icons';
import { Flex, Tag, Typography } from 'antd';
import { Fragment, type ReactNode } from 'react';
import { useText } from './language';

/** One step of a route: its name, and whether it failed. */
export interface RouteStep {
  name: string;
  failed?: boolean;
}

/** The most steps a route draws; a longer route draws the first of them and counts the rest in one more item. */
export const MAX_ROUTE_STEPS = 6;

/**
 * A small picture of a route, as one list that wraps where it must, an arrow between each two items: where messages
 * come from, `from`, by name, as a tag; its steps in order, a failed one marked as failed; and where they go, `to`, by
 * name, as a tag. Either end is left out when it is not given or names nothing. A route of more than
 * {@link MAX_ROUTE_STEPS} steps draws the first ones and says how many more there are. `label` names the list.
 */
export function RoutePicture({ label, from, steps, to }: { label: string; from?: readonly string[]; steps: readonly RouteStep[]; to?: readonly string[] }) {
  const { t, intl } = useText();
  const shown = steps.length > MAX_ROUTE_STEPS ? steps.slice(0, MAX_ROUTE_STEPS - 1) : steps;
  const items: ReactNode[] = [
    ...(from === undefined || from.length === 0 ? [] : [<Tag>{t('frame.route.from', { names: intl.formatList(from) })}</Tag>]),
    ...shown.map((step) =>
      step.failed === true ? <Typography.Text type="danger">{t('frame.route.failed', { name: step.name })}</Typography.Text> : <Typography.Text>{step.name}</Typography.Text>,
    ),
    ...(shown.length < steps.length ? [<Typography.Text type="secondary">{t('frame.route.more', { count: steps.length - shown.length })}</Typography.Text>] : []),
    ...(to === undefined || to.length === 0 ? [] : [<Tag>{t('frame.route.to', { names: intl.formatList(to) })}</Tag>]),
  ];
  return (
    <Flex role="list" aria-label={label} wrap align="center" gap="small">
      {items.map((item, i) => (
        <Fragment key={i}>
          {i > 0 && (
            <Typography.Text type="secondary" aria-hidden>
              <ArrowRightOutlined />
            </Typography.Text>
          )}
          <span role="listitem">{item}</span>
        </Fragment>
      ))}
    </Flex>
  );
}
