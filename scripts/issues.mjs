import { gh, publish, readRegistry, repo, registry, page } from './registry.mjs';
import { pathToFileURL } from 'node:url';

const start = '<!-- agent-state:start -->';
const end = '<!-- agent-state:end -->';
const marker = (t) => '<!-- agent-task:' + t.id + ' -->';

function section(t) {
  const short = (v) => String(v || '').replace(/[^a-zA-Z0-9._-]/g, '') || '—';
  return [
    start,
    '**' + short(t.status) + '** · ' + short(t.milestone),
    'Responsabile `' +
      short(t.owner) +
      '` · Sviluppo `' +
      short(t.developer) +
      '` · Revisione `' +
      short(t.reviewer) +
      '`',
    'Completato da `' + short(t.completedBy) + '` · Integrato da `' + short(t.integratedBy) + '`',
    (t.pr ? 'PR #' + Number(t.pr) + ' · ' : '') +
      '[Dashboard](https://github.com/' +
      repo +
      '/blob/' +
      registry +
      '/' +
      page +
      ')',
    end,
  ].join('\n\n');
}

const bot = 'github-actions[bot]';

// Fidati solo il bot di GitHub Actions e il proprietario del repository (letto dall'API).
function trustedAuthors(api) {
  const owner = api('')?.owner?.login;
  if (typeof owner !== 'string' || !owner) throw Error('Proprietario del repository non letto');
  return [bot, owner].map((name) => name.toLowerCase());
}

const trusted = (authors, i) =>
  typeof i.user?.login === 'string' && authors.includes(i.user.login.toLowerCase());

export function syncIssue(t, api = gh, warn = console.warn) {
  if (!t.issue && !t.history.some((e) => e.command === 'claim')) return null;
  let issue;
  if (t.issue) {
    issue = api('issues/' + t.issue);
    if (!trusted(trustedAuthors(api), issue)) throw Error('Autore della Issue non fidato');
  } else {
    const authors = trustedAuthors(api);
    // Recupera anche una creazione interrotta prima della registrazione del numero.
    for (let n = 1; ; n++) {
      const batch = api('issues?state=all&per_page=100&page=' + n);
      issue = batch.find((i) => {
        if (
          i.pull_request ||
          !i.title.startsWith('[' + t.id + '] ') ||
          !i.body?.startsWith(marker(t))
        )
          return false;
        if (trusted(authors, i)) return true;
        warn('Issue #' + Number(i.number) + ' ignorata per ' + t.id + ': autore non fidato.');
        return false;
      });
      if (issue || batch.length < 100) break;
    }
    if (!issue) {
      const title = '[' + t.id + '] ' + t.title.slice(0, 200);
      issue = api('issues', 'POST', { title, body: marker(t) + '\n\n' + section(t) });
    }
  }
  if (
    issue.pull_request ||
    !issue.body?.startsWith(marker(t)) ||
    !issue.body.includes(start) ||
    issue.body.indexOf(end) < issue.body.indexOf(start)
  )
    throw Error('Issue non gestita per ' + t.id);
  const body =
    issue.body.slice(0, issue.body.indexOf(start)) +
    section(t) +
    issue.body.slice(issue.body.indexOf(end) + end.length);
  const state = t.status === 'DONE' ? 'closed' : 'open';
  if (body !== issue.body || state !== issue.state)
    api('issues/' + issue.number, 'PATCH', { body, state });
  return issue.number;
}

export function sync(snapshot = readRegistry(), api = gh, save = publish, warn = console.warn) {
  const failures = [];
  let changed = false;
  for (const t of snapshot.tasks) {
    try {
      const n = syncIssue(t, api, warn);
      if (n && t.issue !== n) {
        t.issue = n;
        changed = true;
      }
    } catch {
      failures.push(t.id);
    }
  }
  if (changed) save(snapshot, 'Coordina le Issue dei task');
  if (failures.length) throw Error('Sincronizzazione incompleta: ' + failures.join(', '));
}
if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) sync();
