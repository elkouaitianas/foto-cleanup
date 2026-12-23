import { available, approvalPending, stale, assignee, validTaskId } from './state.mjs';

// Le note possono contenere Markdown, menzioni e separatori di colonna.
function cell(value) {
  return String(value || '—')
    .replace(/\s+/gu, ' ')
    .replace(/[&<>|\\`*_~[\]@#!:$]/gu, (c) => `&#${c.codePointAt(0)};`);
}

function owners(task) {
  const events = task.history?.filter((e) => ['claim', 'reassign'].includes(e.command)) ?? [];
  return events.map((e) => cell(assignee(e))).join(' → ') || cell(task.developer || task.owner);
}

function table(columns, rows) {
  const line = (fields) => '| ' + fields.join(' | ') + ' |';
  return [line(columns), line(columns.map(() => '---')), ...rows.map(line)].join('\n');
}

function date(timestamp) {
  if (!timestamp) return '—';
  return new Date(timestamp).toISOString().slice(0, 16).replace('T', ' ');
}

export function board(tasks, now, repo = 'elkouaitianas/foto-cleanup') {
  if (!/^[\w-]+\/[\w.-]+$/.test(repo) || /\/\.{1,2}$/.test(repo)) {
    throw new Error('Repository non valido');
  }
  const link = (kind, n) =>
    Number.isSafeInteger(n) && n > 0 ? `[#${n}](https://github.com/${repo}/${kind}/${n})` : '—';
  const knownIds = new Set(tasks.map((t) => t.id).filter(validTaskId));
  const taskLink = (id) =>
    knownIds.has(id) ? `[${id}](https://github.com/${repo}/blob/main/docs/tasks/${id}.md)` : cell(id);
  const ready = tasks.filter((t) => available(tasks, t));
  const done = tasks.filter((t) => t.status === 'DONE');
  const idle = tasks.filter((t) => stale(t, now));
  const agents = new Set(
    tasks
      .flatMap((t) => [t.owner, t.developer, t.reviewer, t.completedBy, t.integratedBy])
      .filter(Boolean),
  );
  const rows = [
    '# ReKeep · Coordinamento',
    `Aggiornamento del ${date(now)} UTC · **${done.length}/${tasks.length} integrati** · ${ready.length} disponibili · ${idle.length} inattivi`,
    'Questo file è generato. Prima di scegliere un task esegui `npm run agent -- list`. Un task inattivo resta assegnato.',
    '## Disponibili',
    ready.map((t) => `- **${taskLink(t.id)}** · ${cell(t.role)} · ${cell(t.title)}`).join('\n') ||
      'Nessun task disponibile.',
    '## Piano',
    table(
      ['Task', 'Issue', 'Stato', 'Responsabile', 'Dipendenze', 'Attività'],
      tasks.map((t) => [
        `${cell(t.milestone)} · ${taskLink(t.id)}`,
        link('issues', t.issue),
        (/^[A-Z_]+$/.test(t.status) ? t.status : cell(t.status)) +
          (idle.includes(t) ? ' · **STALE**' : '') +
          (approvalPending(t) ? ' · **APPROVAL PENDING**' : ''),
        cell(t.owner),
        t.deps.map(taskLink).join(', ') || '—',
        `${cell(t.role)} · ${cell(t.title)}`,
      ]),
    ),
  ];
  const working = tasks.filter((t) => t.status !== 'TODO' || t.history?.length);
  if (working.length) {
    rows.push(
      '## Consegne',
      table(
        [
          'Task',
          'Prese in carico',
          'Sviluppatore',
          'Revisore',
          'Round',
          'Respinte',
          'Completato da',
          'Integrato da',
          'PR',
          'Aggiornato (UTC)',
        ],
        working.map((t) => [
          taskLink(t.id),
          owners(t),
          cell(t.developer),
          cell(t.reviewer),
          cell(t.rounds),
          cell(String(t.rejections ?? 0)),
          cell(t.completedBy),
          cell(t.integratedBy),
          link('pull', t.pr),
          date(t.updatedAt),
        ]),
      ),
    );
  }
  const notes = tasks.filter((t) => t.reason || t.checkpoint || t.branch);
  if (notes.length) {
    rows.push(
      '## Passaggi di consegne',
      table(
        ['Task', 'Branch', 'Checkpoint', 'Motivo'],
        notes.map((t) => [taskLink(t.id), cell(t.branch), cell(t.checkpoint), cell(t.reason)]),
      ),
    );
  }
  if (agents.size) {
    rows.push(
      '## Attività per agente',
      table(
        ['Agente', 'In carico', 'Sviluppatore', 'Revisore', 'Completati', 'Integrati'],
        [...agents]
          .sort()
          .map((agent) => [
            cell(agent),
            tasks.filter((t) => t.owner === agent && t.status !== 'DONE').length,
            tasks.filter((t) => t.developer === agent).length,
            tasks.filter((t) => t.reviewer === agent).length,
            tasks.filter((t) => t.completedBy === agent).length,
            done.filter((t) => t.integratedBy === agent).length,
          ]),
      ),
    );
  }
  return rows.join('\n\n') + '\n';
}
