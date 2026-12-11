import type { EndpointFile, EndpointsApi } from '../../src/endpoints/api';
import type { TextBundle } from '../../src/endpoints/componentTexts';
import type { FlowFile, FlowsApi } from '../../src/endpoints/flows/api';
import { DIRECT_FORMS, HTTP_FORMS, HTTP_RETRY_ON, NAMES, SFTP_FORMS } from '../../src/endpoints/fake/forms';
import type { Options } from '../../src/endpoints/settings';
import type { PackagesApi } from '../../src/packages/api';
import { pictureSystems } from './systems';

// The working folder that the pictures of the Endpoints and Flows screens show: the endpoints and flows of the orders
// package, read-only but the flows the scenes edit. Nothing is ever saved.

const ENDPOINTS: { id: string; scheme: string; direction: 'in' | 'out'; address: string }[] = [
  { id: 'orders-in', scheme: 'http', direction: 'in', address: '/orders' },
  { id: 'erp-out', scheme: 'http', direction: 'out', address: 'https://erp.example/idoc' },
  { id: 'partner-domestic', scheme: 'http', direction: 'out', address: 'https://partner.example/cz' },
  { id: 'partner-foreign', scheme: 'sftp', direction: 'out', address: '/outbox' },
];
const pathOf = (id: string) => `orders/endpoints/${id}.yaml`;

/** The settings each endpoint file holds, beside its address; the form of an endpoint shows them. */
const CONFIG: Record<string, Options> = {
  'erp-out': { url: 'https://erp.example/idoc', timeoutMs: 10000, maxBodyBytes: 1048576, path: '/orders' },
};

/** An endpoint the form shows but no flow uses: the partner's files the invoices are read from. */
const INVOICE_FILES = {
  id: 'invoice-files',
  scheme: 'sftp',
  direction: 'in' as const,
  config: { host: 'sftp.partner.example', user: 'rail8', privateKey: 'secret://partner.private-key', hostKey: 'secret://partner.host-key', dir: '/outbox/invoices', glob: '*.xml', afterSuccess: 'move', moveTo: '/outbox/done' },
};

const ORDERS = `schemaVersion: 1
kind: flow
title: Orders
id: orders
version: 1.0.0
description: Validate an order, turn it into an IDoc and send it to the ERP.
from: { endpoint: orders-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: xsd
    id: a00001
    name: validate
    schema: schemas/order.xsd
  - type: route
    id: a00002
    routes:
      - id: a00006
        name: domestic
        when: "/Order/Currency = 'CZK'"
        steps:
          - { type: setProp, id: a00007, name: set domestic, prop: PARTNER, set: domestic }
    otherwise:
      id: a00008
      name: foreign
      steps:
        - { type: setProp, id: a00009, name: set foreign, prop: PARTNER, set: foreign }
  - type: to
    id: a00003
    name: partner
    byProp: PARTNER
    endpoints:
      domestic: partner-domestic
      foreign: partner-foreign
  - type: to
    id: a00004
    name: erp
    endpoint: erp-out
`;
const INVOICES = `schemaVersion: 1
kind: flow
title: Invoices
id: invoices
version: 1.0.0
from: { endpoint: orders-in }
delivery: { mode: at-least-once }
steps:
  - type: to
    id: a00005
    endpoint: partner-foreign
`;
/** A flow of schemaVersion 2: it polls the billing system's SFTP server and sends to the partner's ERP by connection. */
export const INVOICE_OUT = `schemaVersion: 2
kind: flow
title: Invoice out
id: invoice-out
version: 1.1.0
description: Take each invoice file from the billing system and send it to the partner's ERP.
from:
  adapter: sftp
  connection: billing/sftp
  settings: { dir: /outbox/invoices, afterSuccess: delete }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: extractKey
    id: a00006
    key: invoiceId
    xpath: /Invoice/Id
  - type: to
    id: a00007
    name: partner
    retryable: true
    adapter: http
    connection: acme/erp/rest
    settings: { path: /invoices }
    retryOn:
      - on: connection
      - on: status
        codes: 429,502-504
  - type: to
    id: a00008
    name: archive
    adapter: direct
    settings: { address: /archive }
`;
/** A flow of schemaVersion 2 that takes a message at its address, answers at once and keeps it in the archive later. */
const ARCHIVE = `schemaVersion: 2
kind: flow
title: Archive
id: archive
version: 1.0.0
from:
  adapter: direct
  settings: { address: /archive }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: to
    id: a00009
    name: store
    adapter: http
    connection: acme/erp/rest
    settings: { path: /archive }
`;
/** A flow whose router has two named branches and an empty otherwise, each joining the send to the ERP after it. */
export const BY_CURRENCY = `schemaVersion: 1
kind: flow
title: Invoices by currency
id: invoices-by-currency
version: 1.0.0
description: Send each invoice to the partner of its currency, then to the ERP.
from: { endpoint: orders-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: xsd
    id: b00001
    name: validate
    schema: schemas/order.xsd
  - type: route
    id: b00002
    name: By currency
    routes:
      - id: b00003
        name: Domestic
        when: "/Invoice/Currency = 'CZK'"
        steps:
          - type: xslt
            id: b00004
            name: toDomestic
            stylesheet: flows/orders.xsl
          - type: to
            id: b00005
            name: domestic partner
            endpoint: partner-domestic
      - id: b00006
        name: Foreign
        when: "/Invoice/Currency = 'EUR'"
        steps:
          - type: to
            id: b00007
            name: foreign partner
            endpoint: partner-foreign
    otherwise:
      id: b00008
      steps: []
  - type: to
    id: b00009
    name: erp
    endpoint: erp-out
`;
/**
 * A flow that ends in a router: a branch that ends the message, a branch with a router of its own whose unnamed branch
 * has a condition too long to show whole, and an otherwise.
 */
/** A router with three ways, two of which send to a partner, joining a last check. */
export const BY_PARTNER = `schemaVersion: 1
kind: flow
title: Invoices by partner
id: invoices-by-partner
version: 1.0.0
description: Send large invoices and the others to their partners, keep small ones in the flow, then check each.
from: { endpoint: orders-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: validate
    id: d00001
    name: has a total
    required: /Invoice/Total
  - type: route
    id: d00002
    name: By size
    routes:
      - id: d00003
        name: Large
        when: /Invoice/Total > 10000
        steps:
          - type: validate
            id: d00004
            name: approved
            required: /Invoice/Approval
          - type: to
            id: d00005
            name: large partner
            endpoint: partner-domestic
      - id: d00006
        name: Small
        when: /Invoice/Total < 100
        steps:
          - type: filter
            id: d00007
            name: not empty
            when: /Invoice/Line
    otherwise:
      id: d00008
      steps:
        - type: to
          id: d00009
          name: other partner
          endpoint: partner-foreign
  - type: validate
    id: d00010
    name: final check
    required: /Invoice/Number
`;

export const BY_REGION = `schemaVersion: 1
kind: flow
title: Invoices by region
id: invoices-by-region
version: 1.0.0
description: Drop test invoices, and send the others to the partner of their region.
from: { endpoint: orders-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: route
    id: c00001
    name: By region
    routes:
      - id: c00002
        name: Test
        when: "/Invoice/Test = 'true'"
        steps:
          - type: end
            id: c00003
            name: drop
      - id: c00004
        name: Abroad
        when: "/Invoice/Currency != 'CZK'"
        steps:
          - type: route
            id: c00005
            name: By country
            routes:
              - id: c00006
                when: "/Invoice/Buyer/Address/Country = 'DE' or /Invoice/Buyer/Address/Country = 'AT' or /Invoice/Buyer/Address/Country = 'CH'"
                steps:
                  - type: to
                    id: c00007
                    name: foreign partner
                    endpoint: partner-foreign
            otherwise:
              id: c00008
              steps:
                - type: to
                  id: c00009
                  name: domestic partner
                  endpoint: partner-domestic
    otherwise:
      id: c00010
      steps:
        - type: to
          id: c00011
          name: erp
          endpoint: erp-out
`;
const FLOWS: Record<string, string> = {
  'orders/flows/invoices-by-currency.yaml': BY_CURRENCY,
  'orders/flows/invoices-by-region.yaml': BY_REGION,
  'orders/flows/invoices-by-partner.yaml': BY_PARTNER,
  'orders/flows/orders.yaml': ORDERS,
  'orders/flows/invoices.yaml': INVOICES,
  'orders/flows/archive.yaml': ARCHIVE,
  'orders/billing/invoices/invoice-out.yaml': INVOICE_OUT,
};
/**
 * The orders flow with what sets the prop its send chooses the receiver by, other than its router of constants: a Set prop
 * step of a constant, one of an expression, nothing at all, or a router that sets the prop, as flows had it. As `sets` it
 * runs in order by the key it extracts, extracts a second key, sets a second prop and has a third way of its router, whose
 * value no entry of its send covers yet; as `refused` it runs in order by a key that two of its steps extract, which the
 * node refuses; as `stray` it names an ordering key it does not extract and chooses its receiver by
 * a prop it does not set.
 */
const ORDERS_ROUTER = ORDERS.slice(ORDERS.indexOf('  - type: route\n'), ORDERS.indexOf('  - type: to\n'));
const ORDERS_AS: Record<string, string> = {
  constant: ORDERS.replace(ORDERS_ROUTER, '  - type: setProp\n    id: a00002\n    name: choose partner\n    prop: PARTNER\n    set: domestic\n'),
  expression: ORDERS.replace(ORDERS_ROUTER, `  - type: setProp\n    id: a00002\n    name: choose partner\n    prop: PARTNER\n    value: "if (/Order/Currency = 'CZK') then 'domestic' else 'foreign'"\n    default: foreign\n`),
  unset: ORDERS.replace(ORDERS_ROUTER, ''),
  sets: ORDERS.replace('{ mode: sync }', '{ mode: at-least-once }\npartitionBy: orderId')
    .replace('  - type: xsd\n', '  - { type: extractKey, id: a00010, key: orderId, xpath: /Order/Id }\n  - { type: extractKey, id: a00011, key: customer, xpath: /Order/Customer }\n  - { type: setProp, id: a00012, name: region, prop: REGION, value: /Order/Region }\n  - type: xsd\n')
    .replace('    otherwise:\n', `      - id: a00013\n        name: neighbour\n        when: "/Order/Currency = 'EUR'"\n        steps:\n          - { type: setProp, id: a00014, name: set neighbour, prop: PARTNER, set: neighbour }\n    otherwise:\n`),
  refused: ORDERS.replace('{ mode: sync }', '{ mode: at-least-once }\npartitionBy: customer')
    .replace('  - type: xsd\n', '  - { type: extractKey, id: a00010, key: orderId, xpath: /Order/Id }\n  - { type: extractKey, id: a00011, key: customer, xpath: /Order/Customer }\n  - { type: extractKey, id: a00015, key: customer, xpath: /Order/Buyer }\n  - type: xsd\n'),
  stray: ORDERS.replace('{ mode: sync }', '{ mode: at-least-once }\npartitionBy: invoiceId')
    .replace('  - type: xsd\n', '  - { type: extractKey, id: a00010, key: orderId, xpath: /Order/Id }\n  - type: xsd\n')
    .replace('byProp: PARTNER', 'byProp: CHANNEL'),
  old: ORDERS.replace(ORDERS_ROUTER, `  - type: route\n    id: a00002\n    prop: PARTNER\n    routes:\n      - when: "/Order/Currency = 'CZK'"\n        set: domestic\n    otherwise: foreign\n`),
};
/** The invoice-out flow with a sender's setting that is not finished: what becomes of a file is no choice the adapter has. */
const UNFINISHED_INVOICE_OUT = INVOICE_OUT.replace('afterSuccess: delete', 'afterSuccess: copy');
/** The invoice files with settings that are not finished: where a moved file goes is missing, and a poll takes no file. */
const UNFINISHED_FILES = { ...INVOICE_FILES.config, moveTo: undefined, maxFilesPerPoll: 0 };

const context: FlowFile['context'] = {
  endpoints: ENDPOINTS.map(({ id, scheme, direction, address }) => ({ id, path: pathOf(id), scheme, direction, address })),
  flows: [
    { path: 'orders/flows/orders.yaml', id: 'orders', title: 'Orders', mode: 'sync', address: '/orders' },
    { path: 'orders/flows/invoices.yaml', id: 'invoices', title: 'Invoices', mode: 'at-least-once' },
    { path: 'orders/billing/invoices/invoice-out.yaml', id: 'invoice-out', title: 'Invoice out', mode: 'at-least-once' },
    { path: 'orders/flows/archive.yaml', id: 'archive', title: 'Archive', mode: 'at-least-once', address: '/archive' },
  ],
  partial: false,
};

const refused = () => Promise.reject(new Error('the pictures save nothing'));

/**
 * The flows of the folder, each as written above, the invoice-out flow's sender not finished when `unfinished`, the orders
 * flow as `orders` names it in ORDERS_AS when it names one, and any other flow of the working folder as `packages` holds it
 * on disk.
 */
export function pictureFlows(packages: PackagesApi, unfinished = false, orders: string | null = null): FlowsApi {
  const textOf = async (path: string) => {
    if (unfinished && FLOWS[path] === INVOICE_OUT) return UNFINISHED_INVOICE_OUT;
    if (orders !== null && FLOWS[path] === ORDERS && ORDERS_AS[orders] !== undefined) return ORDERS_AS[orders];
    if (FLOWS[path] !== undefined) return FLOWS[path];
    const found = await packages.file(path.slice(0, path.indexOf('/')), 'work', path);
    return 'text' in found ? found.text : '';
  };
  return {
    list: async () => ({
      configured: true,
      editable: false,
      truncated: false,
      items: Object.keys(FLOWS).map((path) => ({ path, id: path.split('/').at(-1)!.replace('.yaml', '') })),
    }),
    // the flow of schemaVersion 2 and the invoices flow as a folder that could be written shows them, so that their editor
    // opens: on the sender's schedule, and on the dialog that adds a step
    read: async (path) => ({ file: { path, text: await textOf(path), editable: [INVOICE_OUT, INVOICES, ORDERS, BY_CURRENCY, BY_REGION, BY_PARTNER].includes(FLOWS[path] ?? ''), context }, etag: '"1"' }),
    readUnder: async (folder) => {
      const { artifacts } = await packages.artifacts(folder.split('/')[0]!, 'work');
      const paths = new Set([...Object.keys(FLOWS), ...artifacts.filter((a) => a.kind === 'flow').map((a) => a.path)]);
      return Promise.all([...paths].filter((path) => path.startsWith(`${folder}/`)).map(async (path) => ({ path, text: await textOf(path), context })));
    },
    save: refused,
    // the node's mapping and jq steps, which the credit notes' flow uses
    steps: async () => [
      { type: 'mapping', configSchema: { type: 'object', required: ['mapping'], additionalProperties: false, properties: { mapping: { type: 'string', minLength: 1, description: 'The mapping the step runs, by its name.' } } } },
      { type: 'jq', configSchema: { type: 'object', required: ['filter'], properties: { filter: { type: 'string', minLength: 1, description: 'The jq program the step runs over the JSON body.' } } } },
    ],
    // a node that names no HTTP prefix and whose sftp adapter receives in rounds: the flow of schemaVersion 2 gives its sender no schedule;
    // its adapters name themselves and describe their settings, which that flow's sender and send show as fields, and the
    // faults each offers a send to retry, which only http has; a plugin's adapter that gives no title receives too
    ingress: async () => ({
      environment: 'dev',
      httpOrigin: null,
      prefixes: {},
      modes: { sftp: 'rounds' },
      adapters: { in: ['http', 'mailbox', 'sftp'], out: ['direct', 'http', 'sftp'] },
      names: new Map([...NAMES, ['mailbox', { title: null, titleKey: null }]]),
      forms: { http: HTTP_FORMS, sftp: SFTP_FORMS, direct: DIRECT_FORMS },
      retryOn: { http: HTTP_RETRY_ON, sftp: [], direct: [] },
    }),
    // the systems of the pictures' environment, whose connections the flow of schemaVersion 2 names
    systems: async () => (await pictureSystems().list()).systems,
    // the expression languages of the node: the xslt module's xpath, and a plugin's jsonpath
    languages: async () => ['jsonpath', 'xpath'],
  };
}

/** The adapters' and the platform's own translations, as their jars carry them, by their path. */
const BUNDLES = import.meta.glob<Record<string, string>>(
  ['../../../platform/components/*/src/main/resources/META-INF/rail8/texts/*/*.json', '../../../platform/runtime/src/main/resources/META-INF/rail8/texts/*/*.json'],
  { eager: true, import: 'default' },
);

/** The translations of `scheme` into `language` as the node serves them, or null when it has none. */
function bundleOf(scheme: string, language: string): TextBundle | null {
  return Object.entries(BUNDLES).find(([path]) => path.endsWith(`/texts/${scheme}/${language}.json`))?.[1] ?? null;
}

/**
 * The endpoints of the folder, the invoice files' settings not finished when `unfinished`, and a node that serves the
 * http, sftp and direct components as they describe themselves, with their translations and the platform's.
 */
export function pictureEndpoints(unfinished = false): EndpointsApi {
  const file = (path: string): EndpointFile => {
    if (path === pathOf(INVOICE_FILES.id)) {
      const config = unfinished ? UNFINISHED_FILES : INVOICE_FILES.config;
      return { path, editable: false, ...INVOICE_FILES, config, description: 'The invoices the partner leaves on its server.', environments: [] };
    }
    const found = ENDPOINTS.find((e) => pathOf(e.id) === path) ?? ENDPOINTS[0]!;
    return { path, editable: false, id: found.id, scheme: found.scheme, direction: found.direction, description: null, config: CONFIG[found.id] ?? { address: found.address }, environments: [] };
  };
  return {
    list: async () => ({
      configured: true,
      editable: false,
      truncated: false,
      items: [...ENDPOINTS, INVOICE_FILES].map(({ id, scheme, direction }) => ({ path: pathOf(id), id, scheme, direction })),
    }),
    read: async (path) => ({ file: file(path), etag: '"1"' }),
    save: refused,
    create: refused,
    components: async () => ({
      environment: 'dev',
      httpOrigin: null,
      items: [
        { scheme: 'http', title: 'HTTP', titleKey: 'http.title', httpPrefix: '/http', settings: HTTP_FORMS, retryOn: HTTP_RETRY_ON },
        { scheme: 'sftp', title: 'SFTP', titleKey: 'sftp.title', httpPrefix: null, settings: SFTP_FORMS, retryOn: [] },
        { scheme: 'direct', title: 'Direct call', titleKey: 'direct.title', httpPrefix: null, settings: DIRECT_FORMS, retryOn: [] },
      ],
    }),
    texts: async (scheme, language) => bundleOf(scheme, language),
  };
}
