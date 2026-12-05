import type { ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { RowActions, StateTag, UserName, type RowAction } from './rows';
import { Rail8Theme } from './theme';
import { opened } from './motion-test';

let root: Root | null = null;

afterEach(() => {
  root?.unmount();
  root = null;
  document.body.innerHTML = '';
});

const show = (node: ReactNode) => {
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(<Rail8Theme>{() => node}</Rail8Theme>);
};

/** The actions pressed, in order. */
const pressed: string[] = [];
afterEach(() => {
  pressed.length = 0;
});

const action = (key: string, rest: Partial<RowAction> = {}): RowAction => ({
  key,
  icon: 'edit',
  label: key,
  run: () => {
    pressed.push(key);
  },
  ...rest,
});

describe('the actions of a row', () => {
  test('with up to two actions, shows each as its icon and its name', async () => {
    show(<RowActions actions={[action('Overwrite…'), action('Delete…', { icon: 'delete', danger: true })]} />);
    const overwrite = page.getByRole('button', { name: 'Overwrite…', exact: true });
    await expect.element(overwrite).toHaveTextContent('Overwrite…');
    expect(overwrite.element().querySelector('.anticon-edit')).not.toBeNull();
    const remove = page.getByRole('button', { name: 'Delete…', exact: true });
    await expect.element(remove).toHaveTextContent('Delete…');
    expect(remove.element().querySelector('.anticon-delete')).not.toBeNull();
    expect(remove.element().classList).toContain('ant-btn-dangerous');
    expect(page.getByRole('button', { name: 'More actions' }).query()).toBeNull();
    await remove.click();
    expect(pressed).toEqual(['Delete…']);
  });

  test('with more, shows the frequent ones as their icon and their name and the rare ones in a menu', async () => {
    show(
      <RowActions
        actions={[
          action('Roles…', { icon: 'roles' }),
          action('New token…', { icon: 'token' }),
          action('Reset password', { icon: 'password', rare: true }),
          action('End sessions', { icon: 'endSessions', rare: true }),
        ]}
      />,
    );
    const roles = page.getByRole('button', { name: 'Roles…', exact: true });
    await expect.element(roles).toHaveTextContent('Roles…');
    expect(roles.element().querySelector('.anticon-safety')).not.toBeNull();
    await expect.element(page.getByRole('button', { name: 'New token…', exact: true })).toHaveTextContent('New token…');
    await roles.click();
    expect(page.getByRole('button', { name: 'Reset password' }).query()).toBeNull();

    await page.getByRole('button', { name: 'More actions', exact: true }).click();
    await expect.element(page.getByRole('menuitem', { name: 'Reset password' })).toBeVisible();
    await opened(page.getByRole('menuitem', { name: 'End sessions' }));
    await page.getByRole('menuitem', { name: 'End sessions' }).click();
    expect(pressed).toEqual(['Roles…', 'End sessions']);
  });

  test('asks before a dangerous action, inline and from the menu, and runs it only once confirmed', async () => {
    show(
      <RowActions
        actions={[
          action('Roles…', { icon: 'roles' }),
          action('Block', { icon: 'block', danger: true, confirm: { title: 'Block anna?', description: 'Her sessions end.' } }),
          action('End sessions', { icon: 'endSessions', rare: true, danger: true, confirm: { title: 'End the sessions of anna?' } }),
        ]}
      />,
    );
    await page.getByRole('button', { name: 'Block', exact: true }).click();
    const asked = page.getByRole('tooltip').filter({ hasText: 'Block anna?' });
    await expect.element(asked.getByText('Her sessions end.')).toBeVisible();
    expect(pressed).toEqual([]);
    await opened(asked.getByRole('button', { name: 'Block', exact: true }));
    await asked.getByRole('button', { name: 'Block', exact: true }).click();
    expect(pressed).toEqual(['Block']);

    await page.getByRole('button', { name: 'More actions', exact: true }).click();
    const item = page.getByRole('menuitem', { name: 'End sessions' });
    expect(item.element().classList).toContain('ant-dropdown-menu-item-danger');
    await opened(item);
    await item.click();
    const dialog = page.getByRole('dialog').filter({ hasText: 'End the sessions of anna?' });
    await expect.element(dialog).toBeVisible();
    expect(pressed).toEqual(['Block']);
    await opened(dialog.getByRole('button', { name: 'End sessions', exact: true }));
    await dialog.getByRole('button', { name: 'End sessions', exact: true }).click();
    await expect.poll(() => pressed).toEqual(['Block', 'End sessions']);
  });

  test('disables an action the caller may not do and says why, inline and in the menu', async () => {
    show(
      <RowActions
        actions={[
          action('Roles…', { icon: 'roles', may: 'Needs the role Administrator' }),
          action('Block', { icon: 'block' }),
          action('End sessions', { icon: 'endSessions', rare: true, may: 'Needs a person logged in' }),
        ]}
      />,
    );
    const roles = page.getByRole('button', { name: 'Roles…', exact: true });
    await expect.element(roles).toBeDisabled();
    await roles.hover();
    await expect.element(page.getByRole('tooltip').filter({ hasText: 'Needs the role Administrator' })).toBeVisible();
    await page.getByRole('button', { name: 'More actions', exact: true }).click();
    const item = page.getByRole('menuitem', { name: /End sessions/ });
    await expect.element(item).toHaveAttribute('aria-disabled', 'true');
    expect(item.element().textContent).toContain('Needs a person logged in');
  });
});

describe('a state', () => {
  test('is a tag in the colour of its status with its icon and its word', async () => {
    show(<StateTag status="error" text="Blocked" />);
    const tag = page.getByText('Blocked', { exact: true });
    await expect.element(tag).toBeVisible();
    const element = tag.element().closest('.ant-tag')!;
    expect(element.className).toContain('ant-tag-error');
    expect(element.querySelector('.anticon-close-circle')).not.toBeNull();
  });
});

describe('a user', () => {
  test('shows the initials of the name beside it, hidden from a screen reader', async () => {
    show(<UserName name="ci-deploy" />);
    await expect.element(page.getByText('ci-deploy', { exact: true })).toBeVisible();
    const avatar = document.querySelector('.ant-avatar')!;
    expect(avatar.textContent).toBe('CD');
    expect(avatar.getAttribute('aria-hidden')).toBe('true');
  });
});
