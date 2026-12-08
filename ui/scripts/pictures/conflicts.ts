import { PackagesError, type PackagesApi } from '../../src/packages/api';
import type { PullConflicts } from '../../src/packages/conflicts';
import { ORDERS } from './flows';

const XSL = (template: string) =>
  `<xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">\n  <xsl:template match="/Order">\n    <ORDERS05>\n${template}    </ORDERS05>\n  </xsl:template>\n</xsl:stylesheet>\n`;
const BASE_XSL = XSL('      <BELNR><xsl:value-of select="Id"/></BELNR>\n');
const MINE_XSL = XSL('      <BELNR><xsl:value-of select="concat(\'PO-\', Id)"/></BELNR>\n      <CURCY><xsl:value-of select="Currency"/></CURCY>\n');
const THEIRS_XSL = XSL('      <BELNR><xsl:value-of select="Number"/></BELNR>\n');

/**
 * What a pull into the package orders found that git could not merge by itself: my one commit and two of origin/main
 * changed its flow orders, its mapping order-to-idoc, its settings and its stylesheet each in their own way, and I
 * changed its test legacy, which they deleted; four more files only one side changed.
 */
export const PICTURE_CONFLICTS: PullConflicts = {
  mine: { commits: 1 },
  theirs: { branch: 'origin/main', commits: 2, authors: ['Jana Novak', 'Eva Horak'] },
  conflicts: [
    {
      path: 'orders/flows/orders.yaml',
      kind: 'flow',
      name: 'Orders',
      folder: 'flows',
      mine: 'modified',
      theirs: 'modified',
      base: ORDERS,
      mineText: ORDERS.replace('schemas/order.xsd', 'schemas/order-v2.xsd').replace('    endpoint: erp-out\n', '    endpoint: erp-out\n    retryable: true\n'),
      theirsText: ORDERS.replace('schemas/order.xsd', 'schemas/order-2026.xsd').replace(
        "        set: domestic\n",
        "        set: domestic\n      - when: \"/Order/Currency = 'EUR'\"\n        set: domestic\n",
      ),
    },
    {
      path: 'orders/mappings/order-to-idoc.mapping.json',
      kind: 'mapping',
      name: 'order-to-idoc',
      folder: 'mappings',
      mine: 'modified',
      theirs: 'modified',
      base: null,
      mineText: null,
      theirsText: null,
      differences: [
        { key: 'BELNR', place: 'ORDERS05 › E1EDK01 › BELNR', setting: '', mine: "concat('PO-', Order/Id)", theirs: 'Order/Number', conflict: true },
        { key: 'CURCY', place: 'ORDERS05 › E1EDK01 › CURCY', setting: '', mine: 'Order/Currency', theirs: null, conflict: false },
        { key: 'PARVW', place: 'ORDERS05 › E1EDKA1 › PARVW', setting: '', mine: "'AG'", theirs: "'WE'", conflict: true },
        { key: 'MENGE', place: 'ORDERS05 › E1EDP01 › MENGE', setting: '', mine: null, theirs: 'Line/Quantity', conflict: false },
      ],
    },
    {
      path: 'orders/package.yaml',
      kind: 'package',
      name: 'Package settings',
      folder: '',
      mine: 'modified',
      theirs: 'modified',
      base: null,
      mineText: null,
      theirsText: null,
      differences: [
        { key: 'version', place: 'Version', setting: 'version', mine: '1.3.0', theirs: '1.2.1', conflict: true },
        { key: 'common', place: 'common', setting: 'dependency', mine: null, theirs: '^1.3', conflict: false },
      ],
    },
    { path: 'orders/flows/orders.xsl', kind: 'file', name: 'orders.xsl', folder: 'flows', mine: 'modified', theirs: 'modified', base: BASE_XSL, mineText: MINE_XSL, theirsText: THEIRS_XSL },
    { path: 'orders/tests/legacy.test.yaml', kind: 'test', name: 'legacy', folder: 'tests', mine: 'modified', theirs: 'deleted', base: '', mineText: '', theirsText: null },
  ],
  taken: [
    { path: 'orders/endpoints/erp-out.yaml', kind: 'endpoint', name: 'erp-out', folder: 'endpoints', from: 'theirs' },
    { path: 'orders/flows/invoices.yaml', kind: 'flow', name: 'Invoices', folder: 'flows', from: 'theirs' },
    { path: 'orders/schemas/order-v2.xsd', kind: 'file', name: 'order-v2.xsd', folder: 'schemas', from: 'mine' },
    { path: 'orders/fixtures/order-4711.xml', kind: 'file', name: 'order-4711.xml', folder: 'fixtures', from: 'mine' },
  ],
};

/**
 * `api`, whose package orders and its shared repository have parted: a pull stops on the artifacts both changed and
 * names them, and a push is refused because the shared repository has commits the package lacks.
 */
export function conflicting(api: PackagesApi): PackagesApi {
  return {
    ...api,
    pull: () =>
      Promise.reject(
        PackagesError.of(409, {
          error: 'the pull stopped on artifacts both sides changed',
          code: 'pull-conflicts',
          values: { count: 5, branch: 'origin/main', names: 'Orders, order-to-idoc, Package settings, orders.xsl and legacy' },
        }),
      ),
    push: () => Promise.reject(PackagesError.of(409, { error: 'the shared repository has commits the branch lacks', code: 'push-behind', values: { branch: 'origin/main' } })),
    conflicts: async () => PICTURE_CONFLICTS,
  };
}
