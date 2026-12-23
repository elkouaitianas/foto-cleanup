import { execFileSync } from 'node:child_process';
import { parseArgs } from 'node:util';
import { pathToFileURL } from 'node:url';
import { add, transition, available, approvalPending, stale } from './state.mjs';
import { readRegistry, publish, verifyIntegration, gh, repo, target, remoteHead } from './registry.mjs';
import { board } from './board.mjs';

// Controlla che la PR registrata contenga il commit approvato. Può essere aperta o già integrata:
// l'integrazione può precedere la revisione e done la verifica comunque su main.
export function checkPullRequest(item, api = gh) {
  const p = api('pulls/' + item.pr);
  if (
    (p.state !== 'open' && p.merged !== true) ||
    p.base.ref !== target ||
    p.head.repo?.full_name !== repo ||
    p.head.ref !== item.branch ||
    p.head.sha !== item.commit
  )
    throw Error('PR o commit non corrispondente');
}

// La base esplicita serve anche per riesami, squash e consegne già integrate.
export function reviewPack({ id, branch, commit }, base, head = remoteHead) {
  if (!/^T-\d+$/.test(id) || !branch || !/^[a-f0-9]{40}$/.test(commit))
    throw Error('Consegna senza branch o SHA completo.');
  if (base !== undefined && !/^[a-f0-9]{7,40}$/.test(base)) throw Error('Base non valida.');
  if (head(branch) !== commit) throw Error('Branch diverso dallo SHA registrato.');
  const git = (...args) => execFileSync('git', args, { encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 });
  const from = (base ? git('rev-parse', '--verify', base + '^{commit}')
    : git('merge-base', head(target), commit)).trim();
  if (from === commit || git('merge-base', from, commit).trim() !== from)
    throw Error('Indica con --base uno SHA precedente e antenato della consegna.');
  const spec = git('show', commit + ':docs/tasks/' + id + '.md');
  const diff = git('diff', '--no-ext-diff', '--no-textconv', '--no-color', '--no-renames',
    from, commit, '--', ':(top,exclude)docs/reports', ':(top,exclude)docs/reviews');
  return [id + ' · ' + from + ' → ' + commit, spec, diff];
}

// Restituisce le righe da stampare. Le dipendenze sono parametri per i test.
export function run(argv, deps = {}) {
  const d = { readRegistry, publish, verifyIntegration, gh, ...deps };
  const strings = [
    'agent',
    'to',
    'branch',
    'reason',
    'commit',
    'pr',
    'checkpoint',
    'review',
    'approval',
    'title',
    'role',
    'deps',
    'blocks',
    'base',
  ];
  const {
    positionals: [cmd, id, ...extra],
    values: o,
  } = parseArgs({
    args: argv,
    allowPositionals: true,
    options: {
      ...Object.fromEntries(strings.map((k) => [k, { type: 'string' }])),
      pm: { type: 'boolean' },
      json: { type: 'boolean' },
    },
  });
  if (!cmd || cmd === 'help')
    return [
      'list | status [ID] | board | review-pack ID [--base SHA] | claim/start/heartbeat/pause/block/resume/release/reassign/review/approve/reject/rework/pr/done ID --agent SESSIONE | add/unlock ID (solo PM). Leggi docs/AGENT_COORDINATION.md.',
    ];
  if (extra.length) throw Error('Troppi argomenti');
  const snapshot = d.readRegistry();
  const { tasks } = snapshot;
  const item = tasks.find((t) => t.id === id);
  if (cmd === 'add') {
    add(tasks, id, o);
    const sha = d.publish(snapshot, id + ' add · ' + o.agent + ' · ' + o.approval);
    return [[id, 'TODO', '-', sha].join(' ')];
  }
  if (id && !item) throw Error('Task sconosciuto');
  if (cmd === 'board') return [board(tasks, new Date().toISOString())];
  if (cmd === 'status' || cmd === 'list') {
    const rows = (item ? [item] : tasks)
      .filter((t) => cmd !== 'list' || available(tasks, t))
      .map((t) => ({
        ...t,
        rejections: t.rejections ?? 0,
        stale: stale(t),
        approvalPending: approvalPending(t),
        waiting: t.deps.filter((x) => tasks.find((y) => y.id === x)?.status !== 'DONE'),
      }));
    if (o.json || item) return [JSON.stringify(item ? (rows[0] ?? null) : rows, null, 2)];
    return rows.map((t) =>
      [
        t.id,
        t.status,
        ...(t.approvalPending ? ['APPROVAL PENDING'] : []),
        t.stale ? 'STALE' : '',
        t.role,
        t.owner ?? '-',
        t.waiting.join(','),
        'respinte=' + t.rejections,
        t.title,
      ].join(' '),
    );
  }
  if (!item) throw Error('Specifica il task');
  if (cmd === 'review-pack') return reviewPack(item, o.base, d.remoteHead);
  if (cmd === 'done') o.verified = d.verifyIntegration(item);
  transition(tasks, cmd, id, o);
  if (cmd === 'pr') checkPullRequest(item, d.gh);
  const sha = d.publish(snapshot, id + ' ' + cmd + ' · ' + o.agent);
  return [[id, item.status, item.owner, sha].join(' ')];
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  try {
    for (const line of run(process.argv.slice(2))) console.log(line);
  } catch (e) {
    console.error(e.message);
    process.exitCode = 1;
  }
}
