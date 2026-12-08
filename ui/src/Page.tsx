import { PageContainer, type PageContainerProps } from '@ant-design/pro-components';
import { createContext, useContext, useEffect } from 'react';

/**
 * A screen's page in the workspace: Ant Design Pro's PageContainer, with `title` as the page's heading of level 1.
 * With `title` false the page has no heading of its own; every other prop is PageContainer's: the page's actions as
 * `extra`, its facts as `content` and `extraContent`, its own tabs as `tabList`, and its body as the children.
 */
export function Page({ title, ...rest }: PageContainerProps) {
  return <PageContainer title={title === false ? false : <h1 className="rail8-page-title">{title}</h1>} {...rest} />;
}

/** What the shell gives each tab to end the breadcrumb the header shows for it: a name, or undefined for the tab's title. */
export const BreadcrumbEnd = createContext<(last: string | undefined) => void>(() => {});

/**
 * Ends the breadcrumb the header shows for the tab it is in with `last` in place of the tab's title, for a page whose
 * heading names what it read, while it is drawn. It draws nothing itself.
 */
export function TabBreadcrumb({ last }: { last: string }) {
  const end = useContext(BreadcrumbEnd);
  useEffect(() => {
    end(last);
    return () => end(undefined);
  }, [end, last]);
  return null;
}
