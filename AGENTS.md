# ReKeep

Leggi [coordinamento](docs/AGENT_COORDINATION.md) e [revisione](docs/AGENT_WORKFLOW.md).
Controlla il registro remoto con `npm run agent -- list`, leggi la specifica in `docs/tasks` e prenota prima di sviluppare. Se non puoi scrivere sul registro, chiedi al coordinatore di registrare il passaggio per te. Attendi conferma. Non avviare una fase senza OK esplicito dell’utente. Un dubbio sui requisiti va riportato all’utente.

GPT-6.3 Astra coordina. I worker usano GPT-6.2 Sol. Il PM assegna la revisione indipendente a GPT-6.2 Sol per modifiche circoscritte a basso rischio, a GPT-6.3 Astra per permessi, privacy, file, persistenza, concorrenza, controlli di processo o rischio incerto. Questa scelta prevale sui riferimenti al reviewer Astra nelle guide. Segnala indisponibilità senza sostituzioni. Ogni sessione usa un ID univoco. Lavora in un worktree isolato del branch del task. Solo il coordinatore integra e chiude.

Usa dati sintetici. Nessuna foto, metadato privato, chiave o credenziale nel repository, nei report o nelle Issue. Analisi locale. Mai cancellare, spostare o sovrascrivere autonomamente contenuti personali. Ogni esportazione crea una nuova copia.

1. Salva i log completi fuori dal repository. Riporta il codice di uscita originale e solo gli errori pertinenti. Conserva le prove richieste nel verbale.
2. Avvia una sessione nuova per ogni task, distinta per coordinatore, worker e reviewer. Passa solo requisiti, vincoli e riferimenti alle prove.
3. Il coordinatore verifica SHA, verbale, CI e integrazione senza rileggere il codice già revisionato.
4. Preferisci la CLI al browser. Prepara la revisione con `npm run --silent agent -- review-pack T-NNN --base SHA > ../pacchetto.txt` salvando il file fuori dal repository. Leggi il report di sviluppo solo dopo il tuo esito.
5. Dal secondo round esamina solo correzioni e regressioni rispetto allo SHA precedente. Ripeti tutti i controlli obbligatori e mantieni aperti i criteri senza prova.
