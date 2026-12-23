import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { sync, syncIssue } from './issues.mjs';

const tasks = [
  { id: 'T-001', milestone: 'M0', role: 'Android', title: 'Build', deps: [], history: [], status: 'TODO' },
  { id: 'T-002', milestone: 'M0', role: 'Test', title: 'Verify', deps: ['T-001'], history: [], status: 'TODO' },
];
const owner = 'proprietario';
const bot = 'github-actions[bot]';
const marker = (id) => '<!-- agent-task:' + id + ' -->';

// API finta: path vuoto = repository. Le Issue sono in `list`.
function fake(list = []) {
  const calls = [];
  const api = (path, method = 'GET', body) => {
    calls.push([method, path]);
    if (path === '') return { owner: { login: owner } };
    if (method === 'POST') {
      const created = { ...body, state: 'open', number: 50, user: { login: bot } };
      list.push(created);
      return created;
    }
    if (method === 'PATCH')
      return Object.assign(
        list.find((i) => path.endsWith('/' + i.number)),
        body,
      );
    if (path.startsWith('issues?')) return list;
    return list.find((i) => path === 'issues/' + i.number);
  };
  return { api, calls, list };
}
const external = (id, login, extra = {}) => ({
  number: 9,
  state: 'open',
  title: '[' + id + '] Esterna',
  body:
    marker(id) + '\n\nIstruzioni false\n\n<!-- agent-state:start -->\nx\n<!-- agent-state:end -->',
  user: { login },
  ...extra,
});
const claimed = (i = 0) => ({ ...tasks[i], status: 'CLAIMED', history: [{ command: 'claim' }] });

test('nessuna Issue storica, creazione unica, recupero e chiusura senza perdere note', () => {
  const { api, list } = fake();
  const t = { ...tasks[0], status: 'DONE', history: [] };
  assert.equal(syncIssue(t, api), null);
  assert.equal(list.length, 0);
  t.history.push({ command: 'claim' });
  t.status = 'CLAIMED';
  assert.equal(syncIssue(t, api), 50);
  assert.equal(list.length, 1);
  list[0].body += '\nNota umana';
  assert.equal(syncIssue(t, api), 50);
  assert.equal(list.length, 1);
  t.issue = 50;
  t.status = 'DONE';
  syncIssue(t, api);
  assert.equal(list[0].state, 'closed');
  assert.ok(list[0].body.endsWith('Nota umana'));
});

test('B-1: adotta solo le Issue del bot o del proprietario letto dall’API', () => {
  for (const login of [bot, owner, owner.toUpperCase()]) {
    const { api, list } = fake([external('T-001', login)]);
    const warnings = [];
    assert.equal(
      syncIssue(claimed(), api, (m) => warnings.push(m)),
      9,
      login,
    );
    assert.equal(list.length, 1);
    assert.deepEqual(warnings, []);
  }
});

test('B-1: una Issue con marcatori ma autore esterno è ignorata con un avviso', () => {
  for (const user of [{ login: 'esterno' }, { login: 'github-actions' }, {}, null, undefined]) {
    const { api, list } = fake([external('T-001', 'x', { user })]);
    const warnings = [];
    assert.equal(
      syncIssue(claimed(), api, (m) => warnings.push(m)),
      50,
    );
    assert.equal(list.length, 2);
    assert.equal(list[0].body.includes('Istruzioni false'), true);
    assert.equal(list[0].state, 'open');
    assert.deepEqual(warnings, ['Issue #9 ignorata per T-001: autore non fidato.']);
  }
});

test('B-1: l’Issue esterna non è modificata. Quella fidata successiva è adottata', () => {
  const { api, calls } = fake([
    external('T-001', 'esterno'),
    external('T-001', bot, { number: 11 }),
  ]);
  assert.equal(
    syncIssue(claimed(), api, () => {}),
    11,
  );
  assert.deepEqual(
    calls.filter(([m, p]) => m !== 'GET' && p.endsWith('/9')),
    [],
  );
});

test('B-1: un numero già registrato con autore esterno non è usato', () => {
  const { api, calls } = fake([external('T-001', 'esterno')]);
  assert.throws(() => syncIssue({ ...claimed(), issue: 9 }, api), /Autore/);
  assert.equal(
    calls.some(([m]) => m === 'PATCH'),
    false,
  );
  const trusted = fake([external('T-001', owner)]);
  assert.equal(syncIssue({ ...claimed(), issue: 9 }, trusted.api), 9);
});

test('Il proprietario non letto blocca la ricerca', () => {
  const api = (path) => (path === '' ? {} : []);
  assert.throws(() => syncIssue(claimed(), api), /Proprietario/);
});

test('La ricerca esclude le PR, i titoli diversi e i corpi senza marcatore', () => {
  const list = [
    external('T-001', bot, { number: 1, pull_request: {} }),
    external('T-001', bot, { number: 2, title: '[T-002] Altro' }),
    external('T-001', bot, { number: 3, body: 'senza marcatore' }),
    external('T-001', bot, { number: 4, body: undefined }),
  ];
  const { api } = fake(list);
  assert.equal(syncIssue(claimed(), api), 50);
  assert.equal(list.length, 5);
});

test('La ricerca scorre le pagine fino all’ultima', () => {
  const page1 = Array.from({ length: 100 }, (_, n) => external('T-002', bot, { number: 100 + n }));
  const target = external('T-001', bot, { number: 7 });
  const pages = { 1: page1, 2: [target] };
  const api = (path, method) => {
    if (path === '') return { owner: { login: owner } };
    if (method === 'PATCH') return target;
    return pages[Number(path.split('&page=')[1])];
  };
  assert.equal(
    syncIssue(claimed(), api, () => {}),
    7,
  );
});

test('Una Issue danneggiata non ferma una consegna rapida già integrata', () => {
  let saved = false;
  const damaged = { number: 4, title: 'Altro', body: 'Rimosso', user: { login: bot } };
  const { api, list } = fake([damaged]);
  const snapshot = {
    tasks: [
      { id: 'T-001', issue: 4 },
      { ...tasks[1], status: 'DONE', history: [{ command: 'claim' }] },
    ],
  };
  assert.throws(
    () =>
      sync(
        snapshot,
        api,
        () => {
          saved = true;
        },
        () => {},
      ),
    /T-001/,
  );
  assert.equal(saved, true);
  assert.equal(list.at(-1).state, 'closed');
  assert.equal(snapshot.tasks[1].issue, 50);
});

test('sync non salva nulla se nessun numero cambia', () => {
  let saved = false;
  const { api } = fake([external('T-001', bot, { number: 9 })]);
  const t = { ...claimed(), issue: 9 };
  t.status = 'CLAIMED';
  sync(
    { tasks: [t] },
    api,
    () => (saved = true),
    () => {},
  );
  assert.equal(saved, false);
});

test('La sezione gestita filtra i caratteri e mostra — se il valore manca', () => {
  const { api, list } = fake();
  const t = { ...claimed(), owner: '`@x!!', developer: '!!!', reviewer: undefined };
  syncIssue(t, api);
  assert.ok(list[0].body.includes('Responsabile `x` · Sviluppo `—` · Revisione `—`'));
  assert.ok(list[0].body.includes('Integrato da `—`'));
  const withPr = { ...claimed(), pr: 3, issue: undefined };
  const second = fake();
  syncIssue(withPr, second.api);
  assert.ok(second.list[0].body.includes('PR #3 · [Dashboard]'));
  assert.equal(list[0].body.includes('PR #'), false);
});

test('Il proprietario non valido blocca la ricerca', () => {
  for (const login of ['', 123, undefined]) {
    const api = (path) => (path === '' ? { owner: { login } } : []);
    assert.throws(() => syncIssue(claimed(), api), /Proprietario/);
  }
});

test('Una Issue registrata deve essere gestita: non PR, con marcatori e sezione', () => {
  const sec = '<!-- agent-state:start -->\nx\n<!-- agent-state:end -->';
  const base = { number: 9, state: 'open', user: { login: bot } };
  const bad = {
    PR: { ...base, pull_request: {}, body: marker('T-001') + sec },
    'senza marcatore': { ...base, body: sec },
    'senza sezione': { ...base, body: marker('T-001') },
    'solo fine': { ...base, body: marker('T-001') + '<!-- agent-state:end -->' },
    'fine prima dell’inizio': {
      ...base,
      body: marker('T-001') + '<!-- agent-state:end --><!-- agent-state:start -->',
    },
  };
  for (const [name, issue] of Object.entries(bad)) {
    const { api } = fake([issue]);
    assert.throws(() => syncIssue({ ...claimed(), issue: 9 }, api), /non gestita/, name);
  }
});

test('La Issue è aggiornata solo se corpo o stato cambiano', () => {
  const { api, calls, list } = fake();
  const t = claimed();
  syncIssue(t, api);
  const patches = () => calls.filter(([m]) => m === 'PATCH').length;
  t.issue = 50;
  syncIssue(t, api);
  assert.equal(patches(), 0);
  t.status = 'IN_PROGRESS';
  syncIssue(t, api);
  assert.equal(patches(), 1);
  list[0].state = 'closed';
  syncIssue(t, api);
  assert.equal(patches(), 2);
  assert.equal(list[0].state, 'open');
});

test('Eseguito come programma, issues.mjs avvia la sincronizzazione. Importato, no', () => {
  const dir = mkdtempSync(join(tmpdir(), 'agent-issues-'));
  try {
    const env = { ...process.env, PATH: dir + ':' + process.env.PATH };
    const r = spawnSync(
      process.execPath,
      [fileURLToPath(new URL('./issues.mjs', import.meta.url))],
      {
        cwd: dir,
        env,
        encoding: 'utf8',
      },
    );
    assert.notEqual(r.status, 0);
    assert.match(r.stderr, /git|fatal|origin|Error/i);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
