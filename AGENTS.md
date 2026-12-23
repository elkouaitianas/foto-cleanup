# ReKeep

Leggi [coordinamento](docs/AGENT_COORDINATION.md) e [revisione](docs/AGENT_WORKFLOW.md).
Controlla il registro remoto con `npm run agent -- list`, leggi la specifica in `docs/tasks` e prenota prima di sviluppare. Se non puoi scrivere sul registro, chiedi al coordinatore di registrare il passaggio per te. Attendi conferma. Non avviare una fase senza OK esplicito dell’utente. Un dubbio sui requisiti va riportato all’utente.

Solo GPT-6.3 Astra coordina e revisiona, in sessioni distinte. I worker usano GPT-6.2 Sol. Segnala indisponibilità senza sostituzioni. Ogni sessione usa un ID univoco. Lavora in un worktree isolato del branch del task. Solo il coordinatore integra e chiude.

Usa dati sintetici. Nessuna foto, metadato privato, chiave o credenziale nel repository, nei report o nelle Issue. Analisi locale. Mai cancellare, spostare o sovrascrivere autonomamente contenuti personali. Ogni esportazione crea una nuova copia.
