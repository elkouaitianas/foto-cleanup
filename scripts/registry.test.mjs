import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync, mkdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  readRegistry,
  registry,
  data,
  page,
  publish,
  target,
  verifyIntegration,
} from './registry.mjs';
import { transition } from './state.mjs';

const tasks = [
  { id: 'T-001', milestone: 'M0', role: 'Android', title: 'Build', deps: [], history: [], status: 'TODO' },
  { id: 'T-002', milestone: 'M0', role: 'Test', title: 'Verify', deps: ['T-001'], history: [], status: 'TODO' },
];
test('due cloni leggono lo stesso stato. Solo il primo push può riuscire', () => {
  const orig = process.cwd(),
    dir = mkdtempSync(join(tmpdir(), 'agent-race-'));
  const git = (...args) => execFileSync('git', args, { encoding: 'utf8', stdio: 'pipe' }).trim();
  try {
    process.chdir(dir);
    git('init', '--bare', 'remote.git');
    git('clone', 'remote.git', 'a');
    git('clone', 'remote.git', 'b');
    for (const d of ['a', 'b']) {
      process.chdir(join(dir, d));
      git('config', 'user.email', 'test@example.org');
      git('config', 'user.name', 'Test');
    }
    process.chdir(join(dir, 'a'));
    mkdirSync('docs/tracking', { recursive: true });
    writeFileSync(data, JSON.stringify([{ ...tasks[0], status: 'TODO', history: [] }]));
    git('add', data);
    git('commit', '-m', 'init');
    const initial = git('rev-parse', 'HEAD');
    git('push', 'origin', 'HEAD:refs/heads/' + registry, 'HEAD:refs/heads/' + target);
    const a = readRegistry();
    process.chdir(join(dir, 'b'));
    const b = readRegistry();
    transition(b.tasks, 'claim', 'T-001', { agent: 'B' });
    transition(a.tasks, 'claim', 'T-001', { agent: 'A' });
    process.chdir(join(dir, 'a'));
    const sha = publish(a, 'primo');
    assert.equal(git('status', '--porcelain'), '');
    assert.match(git('show', sha + ':' + page), /CLAIMED/);
    process.chdir(join(dir, 'b'));
    assert.throws(() => publish(b, 'secondo'), /non confermata/);
    assert.equal(readRegistry().tasks[0].owner, 'A');
    assert.equal(verifyIntegration({ commit: initial }), true);
    assert.equal(verifyIntegration({ commit: sha }), false);
    assert.throws(() => verifyIntegration({ commit: 'd'.repeat(40) }));
    assert.equal(
      verifyIntegration({ commit: initial, pr: 3 }, () => ({ merged: false })),
      false,
    );
  } finally {
    process.chdir(orig);
    rmSync(dir, { recursive: true, force: true });
  }
});

const head = 'f'.repeat(40);
const merged = 'e'.repeat(40);
const approved = 'a'.repeat(40);
const pull = (extra = {}) => ({
  merged: true,
  head: { sha: approved },
  base: { ref: target, repo: { full_name: 'elkouaitianas/foto-cleanup' } },
  merge_commit_sha: merged,
  ...extra,
});
// ancestor finto: solo gli SHA elencati appartengono al branch di sviluppo.
const world = (...onBranch) => ({
  head: () => head,
  ancestor: (sha, h) => h === head && onBranch.includes(sha),
});

test('verifyIntegration con PR: ogni controllo può rifiutare', () => {
  const task = { commit: approved, pr: 3 };
  const ok = world(merged);
  assert.equal(
    verifyIntegration(task, () => pull(), ok),
    true,
  );
  const cases = {
    'non unita': { merged: false },
    'SHA di testa diverso': { head: { sha: 'b'.repeat(40) } },
    'branch di base diverso': {
      base: { ref: 'other-branch', repo: { full_name: 'elkouaitianas/foto-cleanup' } },
    },
    'repository di base diverso': { base: { ref: target, repo: { full_name: 'altro/foto-cleanup' } } },
    'merge_commit_sha assente': { merge_commit_sha: null },
    'merge_commit_sha non valido': { merge_commit_sha: 'xyz' },
  };
  for (const [name, extra] of Object.entries(cases))
    assert.equal(
      verifyIntegration(task, () => pull(extra), ok),
      false,
      name,
    );
  // Il commit di merge non è sul branch di sviluppo: nemmeno il commit approvato basta.
  assert.equal(
    verifyIntegration(task, () => pull(), world(approved)),
    false,
  );
  assert.equal(
    verifyIntegration(task, () => pull(), world()),
    false,
  );
});

test('verifyIntegration: la PR è letta con il numero registrato. Commit non valido rifiuta', () => {
  const paths = [];
  const api = (path) => (paths.push(path), pull());
  assert.equal(verifyIntegration({ commit: approved, pr: 7 }, api, world(merged)), true);
  assert.deepEqual(paths, ['pulls/7']);
  for (const commit of ['a'.repeat(39), 'A'.repeat(40), undefined, 'g'.repeat(40)])
    assert.equal(verifyIntegration({ commit, pr: 7 }, api, world(merged)), false);
  assert.equal(paths.length, 1);
  // Senza PR conta lo SHA approvato.
  assert.equal(verifyIntegration({ commit: approved }, api, world(approved)), true);
  assert.equal(verifyIntegration({ commit: approved }, api, world(merged)), false);
  assert.equal(paths.length, 1);
});

test('readRegistry rifiuta un registro vuoto, non array o con ID duplicati', () => {
  const orig = process.cwd();
  const dir = mkdtempSync(join(tmpdir(), 'agent-reg-'));
  const git = (...args) => execFileSync('git', args, { encoding: 'utf8', stdio: 'pipe' }).trim();
  try {
    process.chdir(dir);
    git('init', '--bare', 'remote.git');
    git('clone', 'remote.git', 'a');
    process.chdir(join(dir, 'a'));
    git('config', 'user.email', 'test@example.org');
    git('config', 'user.name', 'Test');
    mkdirSync('docs/tracking', { recursive: true });
    const cases = [
      [{}, false],
      [[], false],
      [[{ id: 'T-001' }, { id: 'T-001' }], false],
      [[{ id: 'T-001' }, { id: 'T-002' }], true],
    ];
    for (const [content, valid] of cases) {
      writeFileSync(data, JSON.stringify(content));
      git('add', data);
      git('commit', '-m', 'registro');
      git('push', '--force', 'origin', 'HEAD:refs/heads/' + registry);
      if (valid) assert.equal(readRegistry().tasks.length, 2);
      else assert.throws(() => readRegistry(), /Registro non valido|map/);
    }
  } finally {
    process.chdir(orig);
    rmSync(dir, { recursive: true, force: true });
  }
});
