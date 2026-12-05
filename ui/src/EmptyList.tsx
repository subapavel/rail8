import { Empty, Flex, Typography } from 'antd';
import type { ReactNode } from 'react';

/**
 * What a list with no rows shows in place of its rows: a small picture, `title` saying what is missing, `text`, one
 * sentence saying what belongs there, and below them `children`, the first actions the caller may take, if any.
 */
export function EmptyList({ title, text, children }: { title: string; text: string; children?: ReactNode }) {
  return (
    <Empty
      description={
        <Flex vertical>
          <Typography.Text strong>{title}</Typography.Text>
          <Typography.Text type="secondary">{text}</Typography.Text>
        </Flex>
      }
    >
      {children !== undefined && (
        <Flex justify="center" gap="small">
          {children}
        </Flex>
      )}
    </Empty>
  );
}
