import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { board } from './board.mjs';

export const repo = 'elkouaitianas/foto-cleanup';
export const target = 'main';
export const registry = 'coordination/state';
export const data = 'docs/tracking/tasks.json';
export const page = 'docs/TASK_BOARD.md';

function git(args, input, env = process.env) {
  return execFileSync('git', args, {
    input,
    env,
    encoding: 'utf8',
    stdio: ['pipe', 'pipe', 'pipe'],
  }).trim();
}

// Usa un riferimento privato per non leggere il FETCH_HEAD di un altro processo.
export function remoteHead(branch) {
  const ref = 'refs/agent-read/' + randomUUID();
  try {
    git([
      'fetch',
      '--no-tags',
      '--no-write-fetch-head',
      'origin',
      'refs/heads/' + branch + ':' + ref,
    ]);
    return git(['rev-parse', ref]);
  } finally {
    git(['update-ref', '-d', ref]);
  }
}
export function readRegistry() {
  const base = remoteHead(registry);
  const tasks = JSON.parse(git(['show', base + ':' + data]));
  if (
    !Array.isArray(tasks) ||
    !tasks.length ||
    new Set(tasks.map((t) => t.id)).size !== tasks.length
  )
    throw Error('Registro non valido');
  return { base, tasks };
}

// Crea un discendente diretto del registro letto. Non usare mai force o pull/rebase.
export function publish({ base, tasks }, message) {
  const dir = mkdtempSync(join(tmpdir(), 'rekeep-agent-'));
  try {
    const env = { ...process.env, GIT_INDEX_FILE: join(dir, 'index') };
    git(['read-tree', base], undefined, env);
    for (const [name, content] of [
      [data, JSON.stringify(tasks, null, 2) + '\n'],
      [page, board(tasks, new Date().toISOString())],
    ]) {
      const blob = git(['hash-object', '-w', '--stdin'], content);
      git(['update-index', '--add', '--cacheinfo', '100644', blob, name], undefined, env);
    }
    const tree = git(['write-tree'], undefined, env);
    const sha = git(['commit-tree', tree, '-p', base, '-m', message]);
    try {
      git(['push', '--porcelain', 'origin', sha + ':refs/heads/' + registry]);
    } catch {
      throw Error(
        'Pubblicazione non confermata. Controlla i permessi e rileggi lo stato prima di lavorare.',
      );
    }
    return sha;
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// Il percorso vuoto legge il repository stesso.
export function gh(path, method = 'GET', payload) {
  return JSON.parse(
    execFileSync(
      'gh',
      [
        'api',
        'repos/' + repo + (path ? '/' + path : ''),
        '--method',
        method,
        ...(payload ? ['--input', '-'] : []),
      ],
      { encoding: 'utf8', input: payload ? JSON.stringify(payload) : undefined },
    ),
  );
}

function isAncestor(sha, head) {
  try {
    git(['merge-base', '--is-ancestor', sha, head]);
    return true;
  } catch (e) {
    if (e.status === 1) return false;
    throw e;
  }
}

// api e ops sono parametri per i test. ops.head dà la testa del branch di sviluppo.
export function verifyIntegration(
  task,
  api = gh,
  ops = { head: () => remoteHead(target), ancestor: isAncestor },
) {
  if (!/^[a-f0-9]{40}$/.test(task.commit)) return false;
  let sha = task.commit;
  if (task.pr) {
    const p = api('pulls/' + task.pr);
    if (!p.merged || p.head.sha !== sha || p.base.ref !== target || p.base.repo.full_name !== repo)
      return false;
    sha = p.merge_commit_sha;
  }
  if (!/^[a-f0-9]{40}$/.test(sha)) return false;
  return ops.ancestor(sha, ops.head());
}
