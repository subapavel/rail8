import { MailOutlined } from '@ant-design/icons';
import type { Screen } from '../screens';
import { msg } from '../language';
import { MessageList, RANGES } from './MessageList';
import { MessageView } from './MessageView';
import type { AdminApi, Status } from './admin';

/** The tab of one message: its id is `message:` and the message's id, its title the message's id. */
export function messageTab(api: AdminApi, id: string): Screen {
  return { id: `message:${id}`, title: id, group: msg('frame.group.monitor'), action: 'message.read', render: () => <MessageView api={api} id={id} /> };
}

/** Draws the message with an id beside the list, a fresh view for each message: Open in its tab opens its tab, Close calls `close`. */
const beside = (api: AdminApi, open: (screen: Screen) => void) => (id: string, close: () => void) => (
  <MessageView key={id} api={api} id={id} pane={{ open: () => open(messageTab(api, id)), close }} />
);

/** The title of the tab of each status's messages. */
const STATUS_TITLES: Record<Status, string> = {
  completed: 'messages.focus.completed',
  failed: 'messages.focus.failed',
  running: 'messages.focus.running',
  cancelled: 'messages.focus.cancelled',
};

const isStatus = (value: string | undefined): value is Status => value !== undefined && Object.hasOwn(STATUS_TITLES, value);

/**
 * The Messages screen over `api`: the list of recent messages across the screen, which narrows to a column once a
 * message is chosen in it, with that message beside it, which opens in a tab of its own from there; in a window too
 * narrow for both, each message opens in a tab of its own from the list.
 */
export function messagesScreen(api: AdminApi, now?: () => Date): Screen {
  const screen: Screen = {
    id: 'messages',
    title: msg('messages.screen.title'),
    group: msg('frame.group.monitor'),
    icon: <MailOutlined />,
    description: msg('messages.screen.description'),
    action: 'message.read',
    render: (open) => <MessageList api={api} now={now} onOpen={(id) => open(messageTab(api, id))} beside={beside(api, open)} />,
    // `message`: the tab of the message with that id; `status` with `minutes`, one of the list's time ranges: a tab of
    // the list that opens on the messages of that status over that range
    focus: ({ message, status, minutes }) => {
      if (message !== undefined) return messageTab(api, message);
      const range = RANGES.find((option) => String(option.minutes) === minutes);
      if (!isStatus(status) || range === undefined) return null;
      return {
        ...screen,
        id: `messages:${status}-${range.minutes}`,
        title: msg(STATUS_TITLES[status]),
        render: (open) => (
          <MessageList api={api} now={now} initial={{ status, minutes: range.minutes }} onOpen={(id) => open(messageTab(api, id))} beside={beside(api, open)} />
        ),
      };
    },
  };
  return screen;
}
