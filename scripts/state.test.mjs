import test from 'node:test';
import assert from 'node:assert/strict';
import { add, approvalPending, available, stale, transition } from './state.mjs';

const commit = 'a'.repeat(40);
const branch = 'claude/task';
const review = 'docs/reviews/T-101-r1.md';
const reason = 'Aggiungi test';
const dev = { agent: 'claude-01' };
const reviewer = { agent: 'codex-02', commit, review };
const pm = { agent: 'codex-pm', pm: true, verified: true };
const approval = 'Conferma utente nella issue #6';
const initial = '2026-12-21T12:00:00Z';

function task(id = 'T-101', deps = []) {
  return { id, status: 'TODO', deps, history: [], rounds: 0 };
}

function scenario(id) {
  const t = task(id);
  const run = (cmd, extra = {}, now = initial) =>
    transition([t], cmd, t.id, { ...dev, ...extra }, now);
  const fail = (...args) => {
    const before = JSON.stringify(t);
    assert.throws(() => run(...args));
    assert.equal(JSON.stringify(t), before);
  };
  return { t, run, fail };
}

test('Dipendenze mancanti o non integrate impediscono la prenotazione', () => {
  const dep = task('T-001');
  const t = task('T-101', [dep.id]);
  assert.equal(available([t], t), false);
  for (const status of ['TODO', 'APPROVED', 'PR_OPEN']) {
    dep.status = status;
    assert.throws(() => transition([dep, t], 'claim', t.id, dev));
  }
  dep.status = 'DONE';
  assert.equal(available([dep, t], t), true);
  assert.throws(() => transition([dep, t], 'claim', 'T-404', dev));
});

test('Il proprietario sospende, riprende o libera il task. Gli altri non lo sovrascrivono', () => {
  const { t, run, fail } = scenario();
  fail('claim', { agent: '' });
  fail('claim', { branch: '../altro' });
  run('claim');
  fail('claim', reviewer);
  fail('start');
  fail('start', { agent: 'altro', branch });
  run('block', { reason });
  run('resume');
  assert.equal(t.status, 'CLAIMED');
  run('start', { branch });
  run('pause', { reason, commit, checkpoint: 'Test pronti' });
  fail('resume', reviewer);
  run('resume');
  assert.equal(t.status, 'IN_PROGRESS');
  fail('release', reviewer);
  run('release', { reason });
  assert.equal(t.owner, null);
  assert.equal(t.commit, commit);
  run('claim', { agent: 'altro' });
  assert.equal(t.owner, 'altro');
  assert.equal(t.history[0].agent, dev.agent);
  assert.equal(t.history.find((e) => e.command === 'pause').checkpoint, 'Test pronti');
});

test('L’inattività non libera il task. La riassegnazione richiede motivo, PM, prova e branch', () => {
  const { t, run, fail } = scenario();
  const handoff = {
    agent: 'codex-pm',
    to: 'codex-03',
    pm: true,
    reason,
    approval,
    branch: 'codex/task',
  };
  run('claim', { branch });
  run('start');
  run('heartbeat', { commit, checkpoint: 'Metà sviluppo' }, '2026-12-21T12:15:00Z');
  const now = '2026-12-21T13:15:00Z';
  assert.equal(stale(t, '2026-12-21T13:14:59Z'), false);
  assert.equal(stale(t, now), true);
  fail('claim', handoff, now);
  fail('reassign', handoff, '2026-12-21T13:14:59Z');
  for (const key of ['pm', 'to', 'reason', 'approval', 'branch'])
    fail('reassign', { ...handoff, [key]: undefined }, now);
  run('reassign', handoff, now);
  assert.equal(t.checkpoint, 'Metà sviluppo');
  assert.equal(t.commit, commit);
  assert.equal(t.history.at(-1).approval, approval);
  assert.equal(t.history.at(-1).agent, 'codex-pm');
  assert.equal(t.owner, 'codex-03');
  fail('start');
  run('start', { agent: handoff.to });
  run('review', { agent: handoff.to, commit });
  fail('approve', { ...dev, commit, review });
});

test('Solo il revisore indipendente approva lo SHA esatto. FAIL riapre il lavoro', () => {
  const { t, run, fail } = scenario();
  run('claim', { branch });
  run('start');
  fail('done', pm);
  fail('review', { commit: 'abcdef0' });
  run('review', { commit });
  fail('heartbeat', { commit: 'b'.repeat(40) });
  fail('approve', { ...reviewer, agent: 'CLAUDE-01' });
  fail('approve', { ...reviewer, commit: 'b'.repeat(40) });
  fail('approve', { ...reviewer, review: '' });
  fail('reject', reviewer);
  run('reject', { ...reviewer, reason });
  assert.equal(t.status, 'IN_PROGRESS');
  assert.equal(t.rounds, 1);
  fail('approve', reviewer);
  run('review', { commit });
  run('approve', reviewer);
  assert.equal(t.completedBy, dev.agent);
  assert.equal(t.rounds, 2);
  assert.equal(t.reviewer, reviewer.agent);
  fail('pr', { pr: true });
  fail('pr', { pr: 3, commit: 'b'.repeat(40) });
  fail('heartbeat', { commit: 'b'.repeat(40) });
  fail('pr', { agent: 'altro', pr: '3' });
  run('pr', { ...pm, pr: '3' });
  assert.equal(t.pr, 3);
  fail('rework', { agent: 'altro', reason });
  run('rework', { reason });
  assert.equal(t.pr, null);
  assert.equal(t.completedBy, null);
  assert.equal(t.review, null);
  assert.equal(t.reviewer, null);
  assert.equal(t.history.find((e) => e.command === 'approve').review, review);
  fail('done', pm);
  const update = 'b'.repeat(40);
  run('review', { commit: update });
  fail('approve', reviewer);
  run('approve', { ...reviewer, commit: update });
  run('pr', { pr: 3 });
  fail('done', { ...pm, verified: false });
  fail('done', { ...pm, pm: false });
  fail('done', { ...pm, commit });
  run('done', pm);
  assert.equal(t.completedBy, dev.agent);
  assert.equal(t.integratedBy, pm.agent);
  assert.equal(t.status, 'DONE');
  fail('rework', { reason });
  fail('claim');
});

test('I task con verifica utente richiedono un riferimento di approvazione', () => {
  for (const id of ['T-501', 'T-701', 'T-704', 'T-803', 'T-914']) {
    const { t, run, fail } = scenario(id);
    t.manual = true;
    run('claim', { branch });
    run('start');
    run('review', { commit });
    run('approve', reviewer);
    fail('done', pm);
    run('done', { ...pm, approval });
    assert.equal(t.history.at(-1).approval, approval);
  }
});

function delivered(status = 'APPROVED') {
  const s = scenario();
  s.run('claim', { agent: 'codex-dev', branch });
  s.run('start', { agent: 'codex-dev' });
  s.run('review', { agent: 'codex-dev', commit });
  s.run('approve', reviewer);
  if (status === 'PR_OPEN') s.run('pr', { agent: 'codex-dev', pr: 3 });
  return s;
}

test('Solo codex-pm usa --pm (D-053)', () => {
  const { t, run, fail } = delivered();
  for (const agent of ['pm-01', 'codex-dev', 'Claude-PM', 'codex-pm2'])
    fail('done', { ...pm, agent });
  fail('done', { ...pm, pm: undefined });
  run('done', pm);
  assert.equal(t.status, 'DONE');
  const other = delivered('APPROVED');
  other.fail('pr', { agent: 'pm-01', pm: true, pr: 3 });
  other.run('pr', { ...pm, pr: 3 });
  assert.equal(other.t.pr, 3);
});

test('reassign --pm passa un task APPROVED o PR_OPEN a un altro agente e azzera la consegna', () => {
  for (const status of ['APPROVED', 'PR_OPEN']) {
    const { t, run, fail } = delivered(status);
    const handoff = {
      agent: 'codex-pm',
      to: 'claude-dev',
      pm: true,
      reason,
      approval,
      branch: 'claude/t-101',
    };
    fail('reassign', { ...handoff, to: 'codex-dev' });
    fail('reassign', { ...handoff, to: 'CODEX-DEV' });
    fail('reassign', { ...handoff, pm: false });
    fail('reassign', { ...handoff, agent: 'codex-dev' });
    fail('reassign', { ...handoff, approval: undefined });
    fail('reassign', { ...handoff, reason: undefined });
    run('reassign', handoff);
    assert.equal(t.status, 'CLAIMED');
    assert.equal(t.owner, 'claude-dev');
    assert.equal(t.developer, 'claude-dev');
    assert.equal(t.branch, 'claude/t-101');
    for (const key of ['reviewer', 'review', 'completedBy', 'pr']) assert.equal(t[key], null);
    assert.equal(t.history.at(-1).assignee, 'claude-dev');
    assert.equal(t.history.at(-1).from, status);
  }
});

test('reassign non vale da TODO, IN_PROGRESS recente, IN_REVIEW recente, DONE', () => {
  const { t, run, fail } = scenario();
  const handoff = { agent: 'codex-pm', to: 'x-1', pm: true, reason, approval, branch };
  fail('reassign', handoff);
  run('claim', { branch });
  run('start');
  fail('reassign', handoff);
  run('review', { commit });
  fail('reassign', handoff);
  assert.equal(t.status, 'IN_REVIEW');
});

test('Un agente che ha avuto un reassign non può essere revisore', () => {
  const { run, fail } = scenario();
  run('claim', { branch });
  run('start');
  run('pause', { reason });
  run('reassign', {
    agent: 'codex-pm',
    to: 'codex-03',
    pm: true,
    reason,
    approval,
    branch: 'codex/t',
  });
  run('start', { agent: 'codex-03' });
  run('review', { agent: 'codex-03', commit });
  fail('approve', { ...reviewer, agent: 'codex-03' });
  fail('approve', { ...reviewer, agent: 'CODEX-03' });
  fail('approve', { ...reviewer, agent: dev.agent });
  run('approve', reviewer);
});

test('review richiede il titolare e lo stato IN_PROGRESS', () => {
  const { t, run, fail } = scenario();
  run('claim', { branch });
  fail('review', { commit });
  run('start');
  fail('review', { agent: 'altro', commit });
  fail('review', { commit: undefined });
  run('review', { commit });
  assert.equal(t.status, 'IN_REVIEW');
  fail('review', { commit });
});

test('done richiede verified === true. Assente, false o altri valori falliscono', () => {
  const { run, fail } = delivered();
  fail('done', { agent: 'codex-pm', pm: true });
  for (const verified of [false, 'true', 1, null]) fail('done', { ...pm, verified });
  run('done', pm);
});

test('reject conta i respingimenti. approve no. Il campo assente vale 0', () => {
  const { t, run, fail } = scenario();
  delete t.rounds;
  run('claim', { branch });
  run('start');
  run('review', { commit });
  run('reject', { ...reviewer, reason });
  assert.equal(t.rejections, 1);
  assert.equal(t.rounds, 1);
  run('review', { commit });
  run('reject', { ...reviewer, reason });
  assert.equal(t.rejections, 2);
  assert.equal(t.rounds, 2);
  run('review', { commit });
  run('approve', reviewer);
  assert.equal(t.rejections, 2);
  assert.equal(t.rounds, 3);
  fail('reject', reviewer);
});

test('start, heartbeat, pause, block, resume e release rispettano stato e titolare', () => {
  const { t, run, fail } = scenario();
  const other = { agent: 'altro' };
  run('claim', { branch });
  run('heartbeat', { checkpoint: 'Iniziato' });
  fail('heartbeat', other);
  fail('pause', { ...other, reason });
  fail('block', { ...other, reason });
  fail('release', { ...other, reason });
  fail('resume', other);
  fail('pause', {});
  run('start');
  fail('start');
  fail('start', other);
  run('heartbeat');
  run('pause', { reason });
  assert.equal(t.status, 'PAUSED');
  fail('pause', { reason });
  fail('block', { reason });
  fail('heartbeat');
  fail('start');
  fail('resume', other);
  run('resume');
  assert.equal(t.status, 'IN_PROGRESS');
  fail('resume');
  run('block', { reason });
  assert.equal(t.status, 'BLOCKED');
  fail('resume', other);
  fail('release', { reason: undefined });
  run('release', { reason, checkpoint: 'Passaggio', commit });
  assert.equal(t.status, 'TODO');
  assert.equal(t.checkpoint, 'Passaggio');
  assert.equal(t.commit, commit);
  fail('resume');
  fail('release', { reason });
});

test('heartbeat durante la revisione: senza commit o con lo stesso commit', () => {
  const { t, run, fail } = scenario();
  run('claim', { branch });
  run('start');
  run('review', { commit });
  run('heartbeat', { checkpoint: 'In attesa' });
  assert.equal(t.checkpoint, 'In attesa');
  run('heartbeat', { commit });
  fail('heartbeat', { commit: 'c'.repeat(40) });
  fail('heartbeat', { agent: 'altro' });
  fail('pause', { reason });
  fail('release', { reason });
  fail('start');
  fail('pr', { pr: 3 });
  run('approve', reviewer);
  fail('heartbeat');
  fail('pause', { reason });
  fail('release', { reason });
  fail('review', { commit });
  fail('start');
});

test('pr richiede APPROVED e rework richiede APPROVED o PR_OPEN', () => {
  const { t, run, fail } = scenario();
  run('claim', { branch });
  run('start');
  fail('pr', { pr: 3 });
  fail('rework', { reason });
  run('review', { commit });
  fail('pr', { pr: 3 });
  fail('rework', { reason });
  run('approve', reviewer);
  run('pr', { pr: 3 });
  fail('pr', { pr: 4 });
  assert.equal(t.status, 'PR_OPEN');
  run('rework', { reason });
  assert.equal(t.status, 'IN_PROGRESS');
  fail('rework', { reason });
});

test('Branch e identificativi non validi sono rifiutati', () => {
  for (const bad of ['-x', '/x', 'a b', 'a..b', 'a/.b', 'a//b', 'a.lock', 'a/', 'a.', '', 'a\nb']) {
    const { fail } = scenario();
    fail('claim', { branch: bad });
  }
  for (const agent of ['-x', '.x', 'a b', 'a'.repeat(65), 'a/b']) {
    const { fail } = scenario();
    fail('claim', { agent });
  }
  const { run, t } = scenario();
  run('claim', { agent: 'a'.repeat(64), branch: 'ok_1/x-y.z' });
  assert.equal(t.branch, 'ok_1/x-y.z');
});

test('approve rifiuta lo sviluppatore anche se manca nello storico importato', () => {
  const t = { ...task(), status: 'IN_REVIEW', developer: 'storico', owner: 'storico', commit };
  assert.throws(
    () => transition([t], 'approve', t.id, { agent: 'Storico', commit, review }),
    /indipendente/,
  );
  transition([t], 'approve', t.id, reviewer);
  assert.equal(t.status, 'APPROVED');
});

test('Gli eventi registrano solo i campi cambiati', () => {
  const { t, run } = scenario();
  const has = (e, k) => Object.hasOwn(e, k);
  run('claim', { branch });
  assert.equal(t.history.at(-1).branch, branch);
  assert.equal(has(t.history.at(-1), 'commit'), false);
  run('start');
  assert.equal(has(t.history.at(-1), 'branch'), false);
  run('heartbeat', { commit, checkpoint: 'Uno' });
  assert.equal(t.history.at(-1).commit, commit);
  assert.equal(t.history.at(-1).checkpoint, 'Uno');
  run('heartbeat', { commit });
  assert.equal(t.history.at(-1).commit, commit);
  assert.equal(has(t.history.at(-1), 'checkpoint'), false);
  run('review', { commit });
  run('approve', reviewer);
  assert.equal(t.history.at(-1).review, review);
  run('pr', { pr: 3 });
  assert.equal(t.history.at(-1).pr, 3);
  assert.equal(has(t.history.at(-1), 'review'), false);
  run('rework', { reason });
  assert.equal(has(t.history.at(-1), 'pr'), false);
  assert.equal(has(t.history.at(-1), 'review'), false);
  assert.equal(t.history.at(-1).from, 'PR_OPEN');
  assert.equal(t.history.at(-1).to, 'IN_PROGRESS');
});

test('Un titolare precedente (da reassign) non può essere revisore', () => {
  const { run, fail } = scenario();
  const handoff = (to) => ({
    agent: 'codex-pm',
    to,
    pm: true,
    reason,
    approval,
    branch: 'x/' + to,
  });
  run('claim', { branch });
  run('pause', { reason });
  run('reassign', handoff('codex-x'));
  run('pause', { agent: 'codex-x', reason });
  run('reassign', handoff('codex-y'));
  run('start', { agent: 'codex-y' });
  run('review', { agent: 'codex-y', commit });
  fail('approve', { ...reviewer, agent: 'codex-x' });
  fail('reject', { ...reviewer, agent: 'codex-x', reason });
  fail('approve', { ...reviewer, agent: dev.agent });
  run('approve', reviewer);
});

test('add aggiunge un task e le dipendenze inverse senza toccare il resto', () => {
  const make = () => [
    { id: 'T-801', status: 'DONE', deps: [], history: [{ command: 'claim' }] },
    { id: 'T-802', status: 'TODO', deps: ['T-801'], history: [] },
    { id: 'T-803', status: 'TODO', deps: ['T-802'], history: [] },
  ];
  const ok = {
    agent: 'codex-pm',
    pm: true,
    title: 'Titolo',
    role: 'UI',
    approval: 'D-071',
    deps: 'T-801',
    blocks: 'T-802',
  };
  const tasks = make();
  const task = add(tasks, 'T-901', ok);
  assert.equal(tasks.at(-1), task);
  assert.equal(task.milestone, 'M9');
  assert.equal(task.status, 'TODO');
  assert.deepEqual(task.deps, ['T-801']);
  assert.deepEqual(task.history, []);
  assert.deepEqual(tasks[1].deps, ['T-801', 'T-901']);
  assert.deepEqual([tasks[0], tasks[2]], [make()[0], make()[2]]);
  assert.deepEqual(add(tasks, 'T-902', { ...ok, deps: undefined, blocks: undefined }).deps, []);

  const bad = {
    'senza --pm': [{ pm: undefined }],
    'altro agente': [{ agent: 'other-pm' }],
    'senza titolo': [{ title: undefined }],
    'senza ruolo': [{ role: ' ' }],
    'senza approvazione': [{ approval: undefined }],
    'ID già presente': [{}, 'T-801'],
    'ID non valido': [{}, 'T-90'],
    'dipendenza sconosciuta': [{ deps: 'T-999' }],
    'dipendenza ripetuta': [{ deps: 'T-801,T-801' }],
    'blocco sconosciuto': [{ blocks: 'T-999' }],
    'ciclo diretto': [{ deps: 'T-802', blocks: 'T-802' }],
    'ciclo indiretto': [{ deps: 'T-803', blocks: 'T-802' }],
    'blocco già iniziato': [{ deps: undefined, blocks: 'T-801' }],
  };
  for (const [name, [extra, id = 'T-901']] of Object.entries(bad)) {
    const before = make();
    assert.throws(() => add(before, id, { ...ok, ...extra }), Error, name);
    assert.deepEqual(before, make(), name);
  }
});

test('add assegna T-990–T-999 a M10 ed eredita solo il gate del proprio milestone', () => {
  const options = { agent: 'codex-pm', pm: true, title: 'Titolo', role: 'UI', approval: 'D-071' };
  const prior = { ...task('T-901'), milestone: 'M9', gated: true };
  const tasks = [prior];
  const boundary = add(tasks, 'T-989', options);
  assert.equal(boundary.milestone, 'M9');
  assert.equal(approvalPending(boundary), true);

  const first = add(tasks, 'T-990', options);
  assert.equal(first.milestone, 'M10');
  assert.equal(approvalPending(first), false);

  first.gated = true;
  const last = add(tasks, 'T-999', options);
  assert.equal(last.milestone, 'M10');
  assert.equal(approvalPending(last), true);
  assert.equal(available(tasks, last), false);
});

test('PM unlocks only the requested milestone after all previous milestones finish', () => {
  const prior = { ...task('T-901'), milestone: 'M9' };
  const gated = { ...task('T-101'), milestone: 'M1', gated: true };
  const sibling = { ...task('T-102', ['T-101']), milestone: 'M1', gated: true };
  const later = { ...task('T-201'), milestone: 'M2', gated: true };
  const tasks = [prior, gated, later, sibling];
  const unlock = (options) => transition(tasks, 'unlock', gated.id, options);
  assert.equal(available(tasks, gated), false);
  assert.throws(() => transition(tasks, 'claim', gated.id, dev), /approvazione/);
  assert.throws(() => unlock({ ...pm, approval }), /precedenti/);
  prior.status = 'DONE';
  assert.throws(() => unlock({ ...dev, pm: true, approval }), /PM/);
  assert.throws(() => unlock(pm), /approval/);
  assert.deepEqual(gated.history, []);
  unlock({ ...pm, approval });
  for (const t of [gated, sibling]) {
    assert.equal(t.gated, false);
    assert.equal(t.history.at(-1).command, 'unlock');
    assert.equal(t.history.at(-1).approval, approval);
  }
  assert.equal(available(tasks, gated), true);
  assert.equal(available(tasks, sibling), false);
  assert.equal(later.gated, true);
});
