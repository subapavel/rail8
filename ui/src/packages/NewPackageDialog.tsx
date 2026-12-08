import { Alert, Button, Flex, Form, Input, Typography } from 'antd';
import { useId, useState } from 'react';
import { helpTip } from '../HelpTip';
import { useText } from '../language';
import { MountedModal } from '../MountedModal';
import { PackagesError, type PackagesApi } from './api';
import { refusedIn } from './refusals';
import { newPackageBodyOf } from './rules';
import { freeSlug } from '../titles';

export interface NewPackageDialogProps {
  api: PackagesApi;
  /** The folders and the package names of the working folder's packages, which the new package's are kept free of. */
  taken: ReadonlySet<string>;
  /** Given the folder of the new package, which the screen then opens in its tab. */
  onPackage: (repository: string) => void;
  /** Called after every new package put in place, so the list reads the working folder again. */
  onMade: () => void;
  onClose: () => void;
}

type Shown = { kind: 'asking' } | { kind: 'making' } | { kind: 'refused'; error: string; output?: string } | { kind: 'made'; repository: string; problem: string };

/**
 * The dialog of New package: it asks for the package's title, saying as the author types why it is refused, and makes
 * from it the folder of the working folder the package goes in and the package's name: the title's slug, free of the
 * folders and names in `taken`. Create makes the package there, a git repository of its own with its first commit;
 * nothing closes the dialog meanwhile. A new package closes the dialog and opens its tab. One whose state could not be
 * read stays in place, and the dialog says why. A refusal says why, with what git said, and keeps the title to change.
 * The dialog says that a deployed environment needs the repository on the git host first.
 */
export function NewPackageDialog({ api, taken, onPackage, onMade, onClose }: NewPackageDialogProps) {
  const [title, setTitle] = useState('');
  const [shown, setShown] = useState<Shown>({ kind: 'asking' });
  const ids = useId();
  const texts = useText();
  const { t } = texts;
  const making = shown.kind === 'making';
  // the title as written: without the spaces at its ends, which the author may type on the way
  const trimmed = title.trim();
  // the folder and the package's name, one slug for both
  const made = freeSlug(trimmed, taken);
  const titleError = trimmed === '' ? null : newPackageBodyOf({ repository: 'x', name: 'x', title: trimmed });
  const ready = !making && !('error' in newPackageBodyOf({ repository: made, name: made, title: trimmed }));

  const create = async () => {
    if (!ready) return;
    setShown({ kind: 'making' });
    try {
      const answer = await api.create(made, made, trimmed);
      onMade();
      if (answer.package !== null) {
        onClose();
        onPackage(answer.repository);
      } else {
        setShown({ kind: 'made', repository: answer.repository, problem: answer.problem });
      }
    } catch (error) {
      if (error instanceof PackagesError) setShown({ kind: 'refused', error: error.message, ...(error.output === undefined ? {} : { output: error.output }) });
      else setShown({ kind: 'refused', error: error instanceof Error ? error.message : String(error) });
    }
  };

  if (shown.kind === 'made') {
    return (
      <MountedModal
        title={t('packages.new.made', { folder: shown.repository })}
        onCancel={onClose}
        footer={[
          <Button key="close" type="primary" onClick={onClose}>
            {t('packages.close')}
          </Button>,
        ]}
      >
        <Alert type="warning" showIcon title={t('packages.new.unread', { folder: shown.repository })} description={shown.problem} />
      </MountedModal>
    );
  }

  return (
    <MountedModal
      title={t('packages.new')}
      onCancel={making ? undefined : onClose}
      closable={!making}
      width={640}
      footer={[
        <Button key="cancel" disabled={making} onClick={onClose}>
          {t('frame.cancel')}
        </Button>,
        <Button key="create" type="primary" loading={making} disabled={!ready && !making} onClick={() => void create()}>
          {t('packages.new.create')}
        </Button>,
      ]}
    >
      <Flex vertical gap="middle">
        {shown.kind === 'refused' && (
          <Alert
            type="error"
            showIcon
            title={t('packages.new.refused')}
            description={
              <Flex vertical gap="small">
                <span>{shown.error}</span>
                {shown.output !== undefined && shown.output !== '' && (
                  <Typography.Paragraph style={{ marginBottom: 0 }}>
                    <pre aria-label={t('packages.gitSaid')} style={{ margin: 0, whiteSpace: 'pre-wrap' }}>
                      {shown.output}
                    </pre>
                  </Typography.Paragraph>
                )}
              </Flex>
            }
          />
        )}
        <Form layout="vertical" requiredMark onFinish={() => void create()}>
          <Form.Item
            label={t('packages.new.title')}
            htmlFor={`${ids}-title`}
            required
            style={{ marginBottom: 0 }}
            validateStatus={titleError !== null && 'error' in titleError ? 'error' : undefined}
            tooltip={helpTip(
              texts,
              t('packages.new.title'),
              <Flex vertical gap="small">
                <span>{t('packages.new.title.help')}</span>
                <span>{t('packages.new.noRemote.description')}</span>
              </Flex>,
            )}
            help={titleError !== null && 'error' in titleError ? refusedIn(texts, titleError) : undefined}
          >
            <Input
              id={`${ids}-title`}
              aria-label={t('packages.new.title')}
              autoFocus
              disabled={making}
              autoComplete="off"
              placeholder={t('packages.new.title.placeholder')}
              value={title}
              onChange={(event) => setTitle(event.target.value)}
            />
          </Form.Item>
        </Form>
      </Flex>
    </MountedModal>
  );
}
