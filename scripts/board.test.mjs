import test from 'node:test';
import assert from 'node:assert/strict';
import { board } from './board.mjs';

const now = '2026-12-21T14:00:00Z';
const task = {
  id: 'T-001',
  role: 'TEST',
  milestone: 'M0',
  title: 'Esempio',
  status: 'TODO',
  deps: [],
  history: [],
};

test('Separa i task disponibili da quelli inattivi o con dipendenze aperte', () => {
  const tasks = [
    { ...task, status: 'CLAIMED', owner: 'claude', updatedAt: '2026-12-21T13:00:00Z' },
    { ...task, id: 'T-002', deps: ['T-001'] },
    { ...task, id: 'T-003' },
  ];
  const result = board(tasks, now);
  const ready = result.split('## Piano')[0];
  assert.match(ready, /2026-12-21 14:00 UTC/);
  assert.ok(ready.includes('[T-003](https://github.com/elkouaitianas/foto-cleanup/blob/main/docs/tasks/T-003.md)'));
  assert.doesNotMatch(ready, /T-00[12]/);
  assert.match(result, /CLAIMED · \*\*STALE\*\*/);
});

test('Riporta gli autori, la revisione e le consegne senza confondere approvazione e integrazione', () => {
  const tasks = [
    {
      ...task,
      status: 'PR_OPEN',
      issue: 7,
      pr: 3,
      developer: 'codex',
      reviewer: 'review',
      completedBy: 'codex',
      rounds: 3,
      rejections: 2,
      history: [
        { command: 'claim', agent: 'claude' },
        { command: 'heartbeat', agent: 'claude' },
        { command: 'reassign', agent: 'codex-pm', assignee: 'codex' },
      ],
    },
  ];
  const result = board(tasks, now, 'org/app');
  assert.match(result, /0\/1 integrati/);
  assert.ok(result.includes('claude → codex | codex | review | 3 | 2 | codex | — |'));
  assert.ok(result.includes('[#7](https://github.com/org/app/issues/7)'));
  assert.ok(result.includes('[#3](https://github.com/org/app/pull/3)'));
  assert.ok(result.includes('| codex | 0 | 1 | 0 | 1 | 0 |'));
});

test('Le note non creano colonne, link o intestazioni', () => {
  const result = board(
    [
      {
        ...task,
        title: '<img> | foo\n# Test',
        checkpoint: '[link](https://bad) @everyone',
        issue: '7)',
      },
    ],
    now,
  );
  assert.doesNotMatch(result, /<img>|\| foo|\n# Test|\[link\]|@everyone|issues\/7/);
  assert.throws(() => board([], now, 'org/app)fake'));
});

test('Collega solo gli ID validi presenti nel registro', () => {
  const invalid = 'T-003](https://bad) | injected';
  const result = board(
    [
      { ...task, checkpoint: 'Checkpoint', deps: ['T-002', 'T-999', invalid] },
      { ...task, id: 'T-002' },
      { ...task, id: invalid },
    ],
    now,
    'org/app',
  );
  const spec = (id) => `[${id}](https://github.com/org/app/blob/main/docs/tasks/${id}.md)`;
  assert.ok(result.includes(`| M0 · ${spec('T-001')} |`));
  assert.ok(result.includes(`| ${spec('T-002')}, T-999,`));
  assert.ok(result.includes(`| ${spec('T-001')} | — | Checkpoint |`));
  assert.doesNotMatch(result, /docs\/tasks\/T-00[39]|docs\/tasks\/T-999|\]\(https:\/\/bad\)|\| injected/);
});

test('Il contatore dei respingimenti vale 0 se il campo manca nel registro', () => {
  const result = board([{ ...task, status: 'IN_PROGRESS', owner: 'a', rounds: 1 }], now);
  assert.match(result, /\| Round \| Respinte \|/);
  assert.ok(result.includes('| [T-001](https://github.com/elkouaitianas/foto-cleanup/blob/main/docs/tasks/T-001.md) | a | — | — | 1 | 0 | — |'));
});
