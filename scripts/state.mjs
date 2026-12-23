// La prenotazione scade solo per segnalazione. Il PM decide se riassegnare.
const active = ['CLAIMED', 'IN_PROGRESS', 'IN_REVIEW'];
export const pmAgent = 'codex-pm';
export const validTaskId = (id) => typeof id === 'string' && /^T-\d{3}$/.test(id);

// Chi ha preso in carico il task: per reassign è il nuovo titolare, non il PM.
export const assignee = (e) => e.assignee ?? e.agent;

export function stale(t, now = new Date().toISOString()) {
  return active.includes(t.status) && Date.parse(now) - Date.parse(t.updatedAt) >= 60 * 60 * 1000;
}

export const approvalPending = (t) => t.status === 'TODO' && t.gated === true;

export function available(tasks, t) {
  return (
    t.status === 'TODO' &&
    !approvalPending(t) &&
    t.deps.every((id) => tasks.some((dep) => dep.id === id && dep.status === 'DONE'))
  );
}

function check(condition, message) {
  if (!condition) throw new Error(message);
}

function required(options, key) {
  const value = options[key];
  check(typeof value === 'string' && value.trim() && !/[\r\n]/.test(value), 'Specifica --' + key);
  return value.trim();
}

function revision(options) {
  const sha = required(options, 'commit');
  check(/^[0-9a-f]{40}$/i.test(sha), 'Usa lo SHA completo di 40 cifre esadecimali.');
  return sha.toLowerCase();
}

function branch(options) {
  const name = required(options, 'branch');
  check(
    /^[a-zA-Z0-9_][a-zA-Z0-9_./-]*$/.test(name) &&
      !/(\.\.|\/\.|\/\/|\.lock(?:\/|$)|[./]$)/.test(name),
    'Branch non valido.',
  );
  return name;
}

// Aggiunge un task approvato nel piano. Non tocca lo stato e la storia degli altri task.
export function add(tasks, id, options) {
  const agent = required(options, 'agent');
  check(
    options.pm === true && agent === pmAgent,
    'Serve la conferma del PM (--pm, solo ' + pmAgent + ').',
  );
  check(validTaskId(id), 'ID non valido. Usa T-000.');
  check(!tasks.some((t) => t.id === id), 'Task già presente: ' + id);
  const title = required(options, 'title');
  const role = required(options, 'role');
  // L'approvazione resta nel messaggio del commit: la storia parte con la prenotazione.
  required(options, 'approval');
  const list = (key) =>
    options[key] == null
      ? []
      : required(options, key)
          .split(',')
          .map((x) => x.trim());
  const deps = list('deps');
  const blocks = list('blocks');
  for (const x of [...deps, ...blocks])
    check(
      tasks.some((t) => t.id === x),
      'Task sconosciuto: ' + x,
    );
  check(new Set(deps).size === deps.length, 'Dipendenza ripetuta.');
  // Un task che dipende, anche indirettamente, da un task bloccato creerebbe un ciclo.
  const seen = new Set();
  const visit = (x) => {
    if (seen.has(x)) return;
    seen.add(x);
    tasks.find((t) => t.id === x)?.deps.forEach(visit);
  };
  deps.forEach(visit);
  for (const x of blocks) {
    check(!seen.has(x), 'Dipendenza ciclica con ' + x);
    check(
      tasks.find((t) => t.id === x).status === 'TODO',
      x + ' è già iniziato: non aggiungere dipendenze.',
    );
  }
  for (const x of blocks) {
    const t = tasks.find((y) => y.id === x);
    if (!t.deps.includes(id)) t.deps = [...t.deps, id];
  }
  const milestone = id.startsWith('T-99') ? 'M10' : 'M' + id[2];
  const task = {
    id,
    title,
    role,
    milestone,
    ...(tasks.some((t) => t.milestone === milestone && approvalPending(t)) ? { gated: true } : {}),
    deps,
    status: 'TODO',
    owner: null,
    developer: null,
    reviewer: null,
    completedBy: null,
    integratedBy: null,
    rounds: 0,
    updatedAt: null,
    issue: null,
    branch: null,
    commit: null,
    pr: null,
    checkpoint: null,
    reason: null,
    review: null,
    history: [],
  };
  tasks.push(task);
  return task;
}

// Applica tutte le modifiche insieme. Un errore non lascia uno stato parziale.
export function transition(tasks, command, id, options, now = new Date().toISOString()) {
  const t = tasks.find((task) => task.id === id);
  check(t, 'Task sconosciuto: ' + id);
  const agent = required(options, 'agent');
  check(/^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$/.test(agent), 'Identificativo agente non valido.');
  const next = { ...t };
  const event = { at: now, agent, command, from: t.status };
  const inState = (...states) =>
    check(states.includes(t.status), command + ' non ammesso da ' + t.status);
  const owner = () => check(t.owner === agent, 'Task riservato a ' + t.owner);
  const reason = () => (event.reason = required(options, 'reason'));
  const approval = () => (event.approval = required(options, 'approval'));
  const pm = () =>
    check(
      options.pm === true && agent === pmAgent,
      'Serve la conferma del PM (--pm, solo ' + pmAgent + ').',
    );
  function checkpoint() {
    if (options.checkpoint != null) next.checkpoint = required(options, 'checkpoint');
    if (options.commit != null) next.commit = revision(options);
  }
  switch (command) {
    case 'unlock': {
      pm();
      approval();
      check(approvalPending(t) && t.milestone, 'Il task non è in attesa di approvazione.');
      const milestones = [...new Set(tasks.map((task) => task.milestone))];
      const earlier = new Set(milestones.slice(0, milestones.indexOf(t.milestone)));
      check(
        tasks.every((task) => !earlier.has(task.milestone) || task.status === 'DONE'),
        'Completa tutti i milestone precedenti prima di sbloccare questo milestone.',
      );
      for (const task of tasks) {
        if (task.milestone === t.milestone && task.status === 'TODO') {
          task.gated = false;
          task.updatedAt = now;
          task.history = [...task.history, { ...event, to: 'TODO' }];
        }
      }
      return t;
    }
    case 'claim':
      check(!approvalPending(t), 'In attesa di approvazione: ' + id);
      check(available(tasks, t), 'Task occupato o dipendenze aperte: ' + id);
      next.status = 'CLAIMED';
      next.owner = next.developer = agent;
      next.branch = options.branch != null ? branch(options) : null;
      next.reason = null;
      break;
    case 'start':
      inState('CLAIMED');
      owner();
      next.branch = options.branch != null || !t.branch ? branch(options) : t.branch;
      next.status = 'IN_PROGRESS';
      break;
    case 'heartbeat':
      inState(...active);
      owner();
      check(
        t.status !== 'IN_REVIEW' || options.commit == null || revision(options) === t.commit,
        'Commit in revisione bloccato.',
      );
      checkpoint();
      break;
    case 'block':
    case 'pause':
      inState('CLAIMED', 'IN_PROGRESS');
      owner();
      next.reason = reason();
      checkpoint();
      next.status = command === 'pause' ? 'PAUSED' : 'BLOCKED';
      break;
    case 'resume':
      inState('BLOCKED', 'PAUSED');
      owner();
      next.status = t.history.at(-1)?.from === 'IN_PROGRESS' ? 'IN_PROGRESS' : 'CLAIMED';
      next.reason = null;
      break;
    case 'release':
      inState('CLAIMED', 'IN_PROGRESS', 'BLOCKED', 'PAUSED');
      owner();
      next.reason = reason();
      checkpoint();
      next.status = 'TODO';
      next.owner = next.developer = null;
      break;
    case 'reassign': {
      pm();
      const to = required(options, 'to');
      check(/^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$/.test(to), 'Identificativo agente non valido.');
      const delivered = ['APPROVED', 'PR_OPEN'].includes(t.status);
      check(
        delivered || stale(t, now) || ['PAUSED', 'BLOCKED'].includes(t.status),
        'Il task non è sospeso, bloccato, inattivo o consegnato.',
      );
      check(to.toLowerCase() !== t.owner.toLowerCase(), 'Scegli un altro agente.');
      approval();
      reason();
      event.assignee = to;
      next.status = 'CLAIMED';
      next.owner = next.developer = to;
      next.reason = null;
      next.branch = branch(options);
      // Il lavoro consegnato perde esito, revisore e PR: serve una nuova revisione.
      if (delivered) next.reviewer = next.review = next.completedBy = next.pr = null;
      break;
    }
    case 'rework':
      inState('APPROVED', 'PR_OPEN');
      owner();
      next.reason = reason();
      next.status = 'IN_PROGRESS';
      next.reviewer = next.review = next.completedBy = next.pr = null;
      break;
    case 'review':
      inState('IN_PROGRESS');
      owner();
      next.commit = revision(options);
      next.status = 'IN_REVIEW';
      next.reason = next.reviewer = next.review = null;
      break;
    case 'approve':
    case 'reject':
      inState('IN_REVIEW');
      check(
        agent.toLowerCase() !== t.developer.toLowerCase() &&
          !t.history.some(
            (e) =>
              ['claim', 'reassign'].includes(e.command) &&
              assignee(e).toLowerCase() === agent.toLowerCase(),
          ),
        'Serve un revisore indipendente.',
      );
      check(
        revision(options) === t.commit,
        'Il commit non corrisponde alla richiesta di revisione.',
      );
      next.review = required(options, 'review');
      next.reviewer = agent;
      next.rounds = (t.rounds ?? 0) + 1;
      if (command === 'reject') next.rejections = (t.rejections ?? 0) + 1;
      if (command === 'approve') {
        next.status = 'APPROVED';
        next.completedBy = t.developer;
      } else {
        next.status = 'IN_PROGRESS';
        next.reason = reason();
      }
      break;
    case 'pr': {
      inState('APPROVED');
      if (agent !== t.owner) pm();
      const number = Number(options.pr);
      check(
        /^[1-9]\d*$/.test(String(options.pr)) && Number.isSafeInteger(number),
        'Specifica --pr con il numero della pull request.',
      );
      next.pr = number;
      next.status = 'PR_OPEN';
      break;
    }
    case 'done':
      inState('APPROVED', 'PR_OPEN');
      pm();
      check(options.verified === true, 'Manca la verifica di integrazione del commit approvato.');
      if (t.manual === true) approval();
      next.status = 'DONE';
      next.completedBy = t.developer;
      next.integratedBy = agent;
      break;
    default:
      throw new Error('Comando sconosciuto: ' + command);
  }
  if (['approve', 'reject', 'pr', 'done'].includes(command) && options.commit != null) {
    check(revision(options) === t.commit, 'Il commit approvato non può cambiare.');
  }
  next.updatedAt = now;
  event.to = next.status;
  for (const key of ['branch', 'commit', 'checkpoint', 'pr', 'review']) {
    if (next[key] != null && (next[key] !== t[key] || key === 'commit')) event[key] = next[key];
  }
  next.history = [...t.history, event];
  Object.assign(t, next);
  return t;
}
