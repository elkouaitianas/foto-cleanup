import { test } from 'node:test';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { checkPullRequest, run } from './agent.mjs';
import { target, repo } from './registry.mjs';

const commit = 'a'.repeat(40);
const pr = (extra = {}) => ({
  state: 'open',
  base: { ref: target },
  head: { repo: { full_name: repo }, ref: 'claude/t', sha: commit },
  ...extra,
});
const item = { pr: 3, branch: 'claude/t', commit };

test('checkPullRequest accetta solo una PR aperta o integrata, interna, con branch e SHA registrati', () => {
  const paths = [];
  checkPullRequest(item, (p) => (paths.push(p), pr()));
  assert.deepEqual(paths, ['pulls/3']);
  const integrated = { state: 'closed', merged: true };
  checkPullRequest(item, () => pr(integrated));
  const bad = {
    'chiusa senza integrazione': { state: 'closed', merged: false },
    'base diversa': { base: { ref: 'other-branch' } },
    fork: { head: { repo: { full_name: 'altro/fork' }, ref: 'claude/t', sha: commit } },
    'fork cancellato': { head: { repo: null, ref: 'claude/t', sha: commit } },
    'branch diverso': { head: { repo: { full_name: repo }, ref: 'altro', sha: commit } },
    'SHA diverso': { head: { repo: { full_name: repo }, ref: 'claude/t', sha: 'b'.repeat(40) } },
  };
  for (const [name, extra] of Object.entries(bad)) {
    assert.throws(() => checkPullRequest(item, () => pr(extra)), /non corrispondente/, name);
    // L'integrazione non deve aggirare gli altri controlli.
    if (!extra.state)
      assert.throws(
        () => checkPullRequest(item, () => pr({ ...integrated, ...extra })),
        /non corrispondente/,
        name + ', integrata',
      );
  }
});

function setup(task, extra = {}) {
  const tasks = [
    {
      id: 'T-101',
      role: 'UI',
      title: 'Esempio',
      deps: [],
      history: [],
      rounds: 0,
      commit,
      branch: 'claude/t',
      owner: 'claude-dev',
      developer: 'claude-dev',
      ...task,
    },
  ];
  const published = [];
  const deps = {
    readRegistry: () => ({ base: 'base', tasks }),
    publish: (snapshot, message) => (published.push(message), 'c0ffee'),
    verifyIntegration: () => true,
    gh: () => pr(),
    ...extra,
  };
  return { tasks, published, deps };
}

test('Il comando pr controlla la PR prima di pubblicare', () => {
  const approved = { status: 'APPROVED' };
  const ok = setup(approved);
  const args = ['pr', 'T-101', '--agent', 'claude-dev', '--pr', '3'];
  assert.deepEqual(run(args, ok.deps), ['T-101 PR_OPEN claude-dev c0ffee']);
  assert.equal(ok.published.length, 1);
  for (const extra of [{ state: 'closed' }, { base: { ref: 'other-branch' } }]) {
    const bad = setup(approved, { gh: () => pr(extra) });
    assert.throws(() => run(args, bad.deps), /non corrispondente/);
    assert.equal(bad.published.length, 0);
  }
  const wrongSha = setup(approved, {
    gh: () => pr({ head: { repo: { full_name: repo }, ref: 'claude/t', sha: 'b'.repeat(40) } }),
  });
  assert.throws(() => run(args, wrongSha.deps), /non corrispondente/);
  assert.equal(wrongSha.published.length, 0);
  const integrated = { gh: () => pr({ state: 'closed', merged: true }) };
  const late = setup(approved, integrated);
  assert.deepEqual(run(args, late.deps), ['T-101 PR_OPEN claude-dev c0ffee']);
  // Senza approvazione una PR integrata non basta.
  const unreviewed = setup({ status: 'IN_REVIEW' }, integrated);
  assert.throws(() => run(args, unreviewed.deps), /non ammesso da IN_REVIEW/);
  assert.equal(unreviewed.published.length, 0);
});

test('Il comando done usa la verifica di integrazione e --pm riservato', () => {
  const pm = ['done', 'T-101', '--agent', 'codex-pm', '--pm'];
  const ok = setup({ status: 'PR_OPEN', pr: 3 });
  assert.deepEqual(run(pm, ok.deps), ['T-101 DONE claude-dev c0ffee']);
  for (const verified of [false, undefined]) {
    const bad = setup({ status: 'APPROVED' }, { verifyIntegration: () => verified });
    assert.throws(() => run(pm, bad.deps), /verifica di integrazione/);
    assert.equal(bad.published.length, 0);
  }
  const intruder = setup({ status: 'APPROVED' });
  assert.throws(() => run(['done', 'T-101', '--agent', 'altro', '--pm'], intruder.deps), /PM/);
  assert.equal(intruder.published.length, 0);
});

test('verifyIntegration riceve il task del registro', () => {
  let seen;
  const s = setup({ status: 'APPROVED' }, { verifyIntegration: (t) => ((seen = t), true) });
  run(['done', 'T-101', '--agent', 'codex-pm', '--pm'], s.deps);
  assert.equal(seen.id, 'T-101');
});

test('reassign da PR_OPEN con --to, --pm e prova', () => {
  const s = setup({ status: 'PR_OPEN', pr: 3, owner: 'codex-dev', developer: 'codex-dev' });
  const args = [
    'reassign',
    'T-101',
    '--agent',
    'codex-pm',
    '--pm',
    '--to',
    'claude-dev',
    '--branch',
    'claude/t',
    '--reason',
    'FAIL del revisore',
    '--approval',
    'D-055',
  ];
  assert.deepEqual(run(args, s.deps), ['T-101 CLAIMED claude-dev c0ffee']);
  assert.equal(s.tasks[0].pr, null);
  assert.equal(s.published.length, 1);
});

test('status e list mostrano i respingimenti. Il campo assente vale 0', () => {
  const s = setup({ status: 'TODO', rejections: 2 });
  assert.equal(JSON.parse(run(['status', 'T-101'], s.deps)[0]).rejections, 2);
  assert.match(run(['list'], s.deps)[0], /respinte=2/);
  const old = setup({ status: 'TODO' });
  assert.equal(JSON.parse(run(['status', 'T-101'], old.deps)[0]).rejections, 0);
  assert.match(run(['list'], old.deps)[0], /respinte=0/);
  assert.equal(JSON.parse(run(['list', '--json'], old.deps)[0])[0].rejections, 0);
});

test('Errori di uso: task sconosciuto, argomenti extra, aiuto', () => {
  const s = setup({ status: 'TODO' });
  assert.throws(() => run(['status', 'T-999'], s.deps), /sconosciuto/);
  assert.throws(() => run(['status', 'T-101', 'x'], s.deps), /Troppi/);
  assert.throws(() => run(['claim'], s.deps), /Specifica il task/);
  assert.match(run([], s.deps)[0], /docs\/AGENT_COORDINATION/);
  assert.throws(() => run(['claim', 'T-101', '--agent', '--pm'], s.deps));
  assert.match(run(['board'], s.deps)[0], /Coordinamento/);
});

test('list mostra solo i task disponibili. status mostra anche gli altri', () => {
  const tasks = [
    { id: 'T-001', status: 'DONE', deps: [], history: [], role: 'A', title: 'Uno' },
    { id: 'T-002', status: 'TODO', deps: ['T-001'], history: [], role: 'A', title: 'Due' },
    { id: 'T-003', status: 'TODO', deps: ['T-002', 'T-001'], history: [], role: 'A', title: 'Tre' },
    { id: 'T-004', status: 'CLAIMED', deps: [], history: [], role: 'A', title: 'Quattro' },
  ];
  const deps = { readRegistry: () => ({ base: 'b', tasks }) };
  const lines = run(['list'], deps);
  assert.equal(lines.length, 1);
  assert.match(lines[0], /^T-002 TODO /);
  const all = JSON.parse(run(['list', '--json'], deps)[0]);
  assert.deepEqual(
    all.map((t) => t.id),
    ['T-002'],
  );
  const st = JSON.parse(run(['status', 'T-003'], deps)[0]);
  assert.deepEqual(st.waiting, ['T-002']);
  assert.equal(JSON.parse(run(['status', 'T-004'], deps)[0]).status, 'CLAIMED');
  assert.deepEqual(JSON.parse(run(['status', 'T-001'], deps)[0]).waiting, []);
});

test('Da riga di comando: aiuto, errore con codice di uscita 1, nessuna esecuzione in import', () => {
  const script = fileURLToPath(new URL('./agent.mjs', import.meta.url));
  const help = spawnSync(process.execPath, [script, 'help'], { encoding: 'utf8' });
  assert.equal(help.status, 0);
  assert.match(help.stdout, /list \| status/);
  const bad = spawnSync(process.execPath, [script, 'status', '--sconosciuta'], {
    encoding: 'utf8',
  });
  assert.equal(bad.status, 1);
  assert.notEqual(bad.stderr, '');
  assert.equal(bad.stdout, '');
});

test('add pubblica il nuovo task con l’approvazione nel messaggio', () => {
  const tasks = [{ id: 'T-801', status: 'DONE', deps: [], history: [] }];
  const args = ['add', 'T-901', '--agent', 'codex-pm', '--role', 'UI', '--title', 'Titolo'];
  const calls = [];
  const deps = {
    readRegistry: () => ({ base: 'x', tasks }),
    publish: (snapshot, message) => (calls.push([snapshot.tasks.length, message]), 'sha'),
  };
  assert.throws(() => run([...args, '--approval', 'D-071'], deps), /conferma del PM/);
  assert.deepEqual(calls, []);
  assert.deepEqual(run([...args, '--approval', 'D-071', '--pm'], deps), ['T-901 TODO - sha']);
  assert.deepEqual(calls, [[2, 'T-901 add · codex-pm · D-071']]);
});

test('List excludes gated tasks until unlock and status and board show the gate', () => {
  const s = setup({ status: 'TODO', gated: true, milestone: 'M1' });
  assert.deepEqual(run(['list'], s.deps), []);
  assert.deepEqual(JSON.parse(run(['list', '--json'], s.deps)[0]), []);
  assert.match(run(['status'], s.deps)[0], /APPROVAL PENDING/);
  assert.equal(JSON.parse(run(['status', 'T-101'], s.deps)[0]).approvalPending, true);
  assert.match(run(['board'], s.deps)[0], /APPROVAL PENDING/);
  assert.throws(() => run(['claim', 'T-101', '--agent', 'dev'], s.deps), /approvazione/);
  run(['unlock', 'T-101', '--agent', 'codex-pm', '--pm', '--approval', 'REF'], s.deps);
  const updated = JSON.parse(run(['status', 'T-101'], s.deps)[0]);
  assert.equal(updated.approvalPending, false);
  assert.equal(updated.history.at(-1).approval, 'REF');
  assert.match(run(['list'], s.deps)[0], /^T-101 /);
  assert.deepEqual(JSON.parse(run(['list', '--json'], s.deps)[0]), [updated]);
});

test('review-pack blocca base non valida e SHA divergente senza pubblicare', () => {
  const s = setup({ status: 'IN_REVIEW' }, { remoteHead: () => 'b'.repeat(40) });
  const args = ['review-pack', 'T-101'];
  assert.throws(() => run([...args, '--base', 'invalid'], s.deps), /Base non valida/);
  assert.throws(() => run(args, s.deps), /SHA registrato/);
  assert.deepEqual(s.published, []);
});
