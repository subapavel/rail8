import {
  ApartmentOutlined,
  ApiOutlined,
  ArrowDownOutlined,
  ArrowUpOutlined,
  BranchesOutlined,
  CheckCircleOutlined,
  CheckOutlined,
  CloseCircleOutlined,
  CloudDownloadOutlined,
  CloudSyncOutlined,
  CopyOutlined,
  DeleteOutlined,
  DisconnectOutlined,
  DownloadOutlined,
  EditOutlined,
  EllipsisOutlined,
  ExclamationCircleOutlined,
  ExperimentOutlined,
  ExportOutlined,
  FolderAddOutlined,
  EyeOutlined,
  FieldStringOutlined,
  FileOutlined,
  FileProtectOutlined,
  FolderOutlined,
  HistoryOutlined,
  IdcardOutlined,
  KeyOutlined,
  LockOutlined,
  LogoutOutlined,
  MinusCircleOutlined,
  MinusSquareOutlined,
  NodeIndexOutlined,
  PlusOutlined,
  PlusSquareOutlined,
  ProfileOutlined,
  PushpinOutlined,
  RedoOutlined,
  ReloadOutlined,
  RobotOutlined,
  RocketOutlined,
  SafetyOutlined,
  SettingOutlined,
  StopOutlined,
  SwapOutlined,
  SyncOutlined,
  RollbackOutlined,
  UnlockOutlined,
  UploadOutlined,
  UserOutlined,
} from '@ant-design/icons';
import { App, Avatar, Button, Dropdown, Flex, Popconfirm, Space, Tag, Tooltip, Typography, type MenuProps } from 'antd';
import type { ComponentType, ReactNode } from 'react';
import { useText } from './language';

/**
 * The icon of each action, the same on every screen: a row's action, a page's button and a menu's item that do the same
 * thing show the same icon.
 */
const ACTION_ICONS = {
  refresh: ReloadOutlined,
  new: PlusOutlined,
  newFolder: FolderAddOutlined,
  edit: EditOutlined,
  delete: DeleteOutlined,
  more: EllipsisOutlined,
  roles: SafetyOutlined,
  block: StopOutlined,
  unblock: UnlockOutlined,
  password: LockOutlined,
  token: KeyOutlined,
  revoke: DisconnectOutlined,
  endSessions: LogoutOutlined,
  deploy: RocketOutlined,
  commit: CheckOutlined,
  discard: RollbackOutlined,
  fetch: CloudSyncOutlined,
  pull: DownloadOutlined,
  push: UploadOutlined,
  get: CloudDownloadOutlined,
  pin: PushpinOutlined,
  expandAll: PlusSquareOutlined,
  collapseAll: MinusSquareOutlined,
  older: HistoryOutlined,
  open: ExportOutlined,
  whereUsed: NodeIndexOutlined,
  restart: RedoOutlined,
  show: EyeOutlined,
  up: ArrowUpOutlined,
  down: ArrowDownOutlined,
  duplicate: CopyOutlined,
  branches: BranchesOutlined,
} satisfies Record<string, ComponentType<{ 'aria-hidden'?: boolean }>>;

/** The name of an action that has an icon. */
export type ActionName = keyof typeof ACTION_ICONS;

/** The icon of the action `name`, hidden from a screen reader: the action's text or its `aria-label` names it. A menu that holds it gives it `className`, which sets its gap from the text. */
export function ActionIcon({ name, className }: { name: ActionName; className?: string }) {
  const Icon = ACTION_ICONS[name];
  return <Icon aria-hidden className={className} />;
}

/**
 * The icon of each kind of object, the same on every screen.
 */
const KIND_ICONS = {
  person: UserOutlined,
  technical: RobotOutlined,
  value: FieldStringOutlined,
  credentials: IdcardOutlined,
  keyPair: FileProtectOutlined,
  token: KeyOutlined,
  flow: ApartmentOutlined,
  endpoint: ApiOutlined,
  mapping: SwapOutlined,
  test: ExperimentOutlined,
  package: ProfileOutlined,
  lock: LockOutlined,
  folder: SettingOutlined,
  directory: FolderOutlined,
  file: FileOutlined,
} satisfies Record<string, ComponentType<{ 'aria-hidden'?: boolean }>>;

/** The name of a kind of object that has an icon. */
export type KindName = keyof typeof KIND_ICONS;

/** The icon of the kind `kind`, hidden from a screen reader: the kind's word names it. A menu that holds it gives it `className`, which sets its gap from the text. */
export function KindIcon({ kind, className }: { kind: KindName; className?: string }) {
  const Icon = KIND_ICONS[kind];
  return <Icon aria-hidden className={className} />;
}

/** A kind of object as its icon and its word, `text`. */
export function KindWord({ kind, text }: { kind: KindName; text: string }) {
  return (
    <Space size="small">
      <Typography.Text type="secondary">
        <KindIcon kind={kind} />
      </Typography.Text>
      {text}
    </Space>
  );
}

/** An action of a row of a table. */
export interface RowAction {
  /** Tells the action from the row's other actions. */
  key: string;
  icon: ActionName;
  /** The action's name, shown beside its icon. */
  label: string;
  run: () => void | Promise<void>;
  /** The question asked before it runs, with the action's name as its answer; none runs it at once. */
  confirm?: { title: string; description?: string };
  /** Whether it destroys or takes away: shown in the danger colour. */
  danger?: boolean;
  /** Whether the caller may do it, or why not: an action the caller may not do is disabled and says why. */
  may?: true | string;
  /** Whether it is seldom used: with more than two actions, it goes to the row's menu. */
  rare?: boolean;
}

/** The ids of the words of the row's menu. */
const MORE = 'frame.row.more';

/**
 * The actions of one row of a table, each shown as its icon and its name. With more than two, the rare ones go to a menu
 * behind More actions, the one button of the row that shows its icon alone, named by a tooltip and an accessible name. An
 * action with `confirm` asks first: a shown one in a popover, one of the menu in a dialog. An action the caller may not
 * do is disabled and says why: a shown one in its tooltip, one of the menu under its name.
 */
export function RowActions({ actions }: { actions: readonly RowAction[] }) {
  const { t } = useText();
  const { modal } = App.useApp();
  const few = actions.length <= 2;
  const shown = few ? actions : actions.filter((action) => action.rare !== true);
  const menu = few ? [] : actions.filter((action) => action.rare === true);

  const ask = (action: RowAction) => {
    if (action.confirm === undefined) return void action.run();
    modal.confirm({
      title: action.confirm.title,
      content: action.confirm.description,
      okText: action.label,
      okButtonProps: { danger: action.danger === true },
      onOk: () => action.run(),
    });
  };

  const items: MenuProps['items'] = menu.map((action) => ({
    key: action.key,
    icon: <ActionIcon name={action.icon} />,
    danger: action.danger === true,
    disabled: action.may !== undefined && action.may !== true,
    label:
      action.may === undefined || action.may === true ? (
        action.label
      ) : (
        <Flex vertical>
          {action.label}
          <Typography.Text type="secondary">{action.may}</Typography.Text>
        </Flex>
      ),
  }));

  return (
    <Space size="small">
      {shown.map((action) => (
        <ShownAction key={action.key} action={action} />
      ))}
      {menu.length > 0 && (
        <Tooltip title={t(MORE)}>
          <Dropdown
            trigger={['click']}
            menu={{
              items,
              onClick: ({ key }) => {
                const action = menu.find((one) => one.key === key);
                if (action !== undefined) ask(action);
              },
            }}
          >
            <Button type="text" size="small" aria-label={t(MORE)} icon={<ActionIcon name="more" />} />
          </Dropdown>
        </Tooltip>
      )}
    </Space>
  );
}

/** One action shown in its row: its icon and its name. */
function ShownAction({ action }: { action: RowAction }) {
  const disabled = action.may !== undefined && action.may !== true;
  const button = (
    <Button
      type="link"
      size="small"
      danger={action.danger === true}
      disabled={disabled}
      icon={<ActionIcon name={action.icon} />}
      onClick={action.confirm === undefined ? () => void action.run() : undefined}
    >
      {action.label}
    </Button>
  );
  const tipped = disabled ? <Tooltip title={action.may}>{button}</Tooltip> : button;
  if (action.confirm === undefined || disabled) return tipped;
  return (
    <Popconfirm
      title={action.confirm.title}
      description={action.confirm.description}
      okText={action.label}
      okButtonProps={{ danger: action.danger === true }}
      onConfirm={() => action.run()}
      destroyOnHidden
    >
      {tipped}
    </Popconfirm>
  );
}

/** The meaning of a state, which sets its colour and its icon: see the status vocabulary of the UI's patterns. */
export type Status = 'success' | 'processing' | 'warning' | 'error' | 'default';

const STATUS_ICONS: Record<Status, ComponentType<{ 'aria-hidden'?: boolean }>> = {
  success: CheckCircleOutlined,
  processing: SyncOutlined,
  warning: ExclamationCircleOutlined,
  error: CloseCircleOutlined,
  default: MinusCircleOutlined,
};

/** A state as a tag in the colour of its `status`, with that status's icon and the state's word, `text`. */
export function StateTag({ status, text }: { status: Status; text: ReactNode }) {
  const Icon = STATUS_ICONS[status];
  return (
    <Tag color={status} icon={<Icon aria-hidden />}>
      {text}
    </Tag>
  );
}

/** The initials of a user's name: the first letters of its first two parts, or its first letter. */
const initials = (name: string) =>
  name
    .split(/[^\p{L}\p{N}]+/u)
    .filter((part) => part !== '')
    .slice(0, 2)
    .map((part) => part[0]!.toUpperCase())
    .join('');

/** A user's name with an avatar of its initials, which a screen reader skips. */
export function UserName({ name, children }: { name: string; children?: ReactNode }) {
  return (
    <Space size="small">
      <Avatar size="small" aria-hidden className="rail8-avatar">
        {initials(name)}
      </Avatar>
      <Typography.Text>{name}</Typography.Text>
      {children}
    </Space>
  );
}
