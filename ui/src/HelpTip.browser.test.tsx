import { Form, Input } from 'antd';
import type { ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { HelpIcon, helpTip } from './HelpTip';
import { useText } from './language';
import { Rail8Theme } from './theme';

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

function Field() {
  const texts = useText();
  return (
    <Form layout="vertical">
      <Form.Item label="Host" htmlFor="host" tooltip={helpTip(texts, 'Host', "The server's name or address.")}>
        <Input id="host" aria-label="Host" />
      </Form.Item>
    </Form>
  );
}

describe('a help icon', () => {
  test("a field's help is behind an icon by its label that Tab reaches and that names the field", async () => {
    show(<Field />);
    await expect.element(page.getByRole('textbox', { name: 'Host' })).toBeInTheDocument();
    expect(document.body.textContent).not.toContain("The server's name or address.");
    await userEvent.keyboard('{Tab}');
    const icon = page.getByRole('img', { name: 'About Host', exact: true });
    await expect.element(icon).toHaveFocus();
    await expect.element(page.getByRole('tooltip')).toHaveTextContent("The server's name or address.");
  });

  test('a help of a heading is behind an icon that Tab reaches and that names the heading', async () => {
    show(
      <h2>
        Missing
        <HelpIcon name="Missing" help="Their users fail until the secret is created." />
      </h2>,
    );
    await userEvent.keyboard('{Tab}');
    await expect.element(page.getByRole('img', { name: 'About Missing', exact: true })).toHaveFocus();
    await expect.element(page.getByRole('tooltip')).toHaveTextContent('Their users fail until the secret is created.');
  });

  test('a field with no help has no icon', async () => {
    function Plain() {
      const texts = useText();
      return (
        <Form layout="vertical">
          <Form.Item label="Port" htmlFor="port" tooltip={helpTip(texts, 'Port', '')}>
            <Input id="port" aria-label="Port" />
          </Form.Item>
        </Form>
      );
    }
    show(<Plain />);
    await expect.element(page.getByRole('textbox', { name: 'Port' })).toBeInTheDocument();
    expect(page.getByRole('img', { name: 'About Port' }).elements()).toHaveLength(0);
  });
});
