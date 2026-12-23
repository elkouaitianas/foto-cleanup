# Coordinamento ReKeep

[Dashboard](https://github.com/elkouaitianas/foto-cleanup/blob/coordination/state/docs/TASK_BOARD.md) · [Registro](https://github.com/elkouaitianas/foto-cleanup/blob/coordination/state/docs/tracking/tasks.json) · [Specifiche](REQUIREMENTS_TRACEABILITY.md) · [Revisione](AGENT_WORKFLOW.md)

## Stato condiviso

La fonte operativa è `docs/tracking/tasks.json` su `coordination/state`. Ogni comando di scrittura aggiorna registro e dashboard nello stesso commit. Su main vivono specifiche, script, report e verbali. Usa gli script della versione aggiornata di main in un clone completo con Node 22+, Git configurato e origin scrivibile. Non servono dipendenze npm. Le operazioni sulle PR richiedono anche GitHub CLI autenticata.

```sh
npm run test:agent
npm run agent -- list
npm run agent -- board
npm run agent -- status T-101
npm run agent -- status --json
```

Gli stati DONE documentano l'integrazione tecnica. Ogni fase successiva resta bloccata fino all’OK esplicito dell’utente. Il PM registra solo un riferimento pubblico alla decisione, mai il messaggio privato. La CLI richiede le fasi precedenti integrate e un riferimento, ma non può verificare da sola l’autenticità del consenso. L’ordine è M-1, M0, M1, M2, M3, M7, M4, M5, M6, M8, M9, M10.

## Apertura di una fase

Esempio riservato al coordinatore, da eseguire solo dopo il consenso per M1. Sostituire il riferimento con quello reale. Lo sblocco riguarda la fase intera. Le dipendenze dei singoli task rimangono in vigore.

```sh
npm run agent -- unlock T-101 --agent codex-pm --pm --approval "$RIFERIMENTO_OK"
```

Il PM Astra usa `codex-pm`. Ogni worker Sol e reviewer Astra usa un identificativo di sessione distinto. Gli identificativi dichiarano il ruolo, senza autenticazione separata per chi condivide lo stesso account GitHub.

## Prenotazione e sviluppo

Controlla prima la specifica del task e i file in comune con altre attività. Un solo titolare per task. Esempio Bash dopo lo sblocco, con identificativi da personalizzare.

```sh
git fetch origin main
npm run agent -- claim T-101 --agent sol-101-a --branch codex/t-101
git worktree add -b codex/t-101 ../rekeep-101 origin/main
cd ../rekeep-101
npm run agent -- start T-101 --agent sol-101-a
```

Inizia solo a conferma della scrittura remota. Aggiorna il checkpoint ogni 15 minuti di attività. Pubblica il codice nel branch del task prima di sottoporlo al reviewer.

```sh
SHA=$(git rev-parse HEAD)
npm run agent -- heartbeat T-101 --agent sol-101-a --commit "$SHA" --checkpoint "Prove di revoca da completare"
npm run agent -- review T-101 --agent sol-101-a --commit "$SHA"
```

Il push del registro è un avanzamento lineare. Se un altro agente pubblica per primo, rileggi lo stato prima di riprovare, anche se il conflitto riguarda un altro task. Mai forzare, unire o ribasare il registro. Se il worker non ha accesso Git, il PM può registrare il passaggio a suo nome solo dopo verifica della richiesta. Gli agenti che usano il connettore devono applicare le stesse transizioni e aggiornare il riferimento solo se la revisione di partenza coincide ancora.

## Revisione e chiusura

Il revisore verifica lo SHA e produce un verbale indipendente. Il worker apre la PR su main con il commit approvato. Il PM verifica la CI, integra e registra la chiusura. Sostituire SHA e PR con i valori effettivi.

```sh
npm run agent -- approve T-101 --agent astra-review-101-b --commit "$SHA" --review docs/reviews/T-101-r1.md
npm run agent -- pr T-101 --agent sol-101-a --pr "$PR"
npm run agent -- done T-101 --agent codex-pm --pm
```

- In caso di FAIL usare `reject` con SHA, verbale e `--reason`. Il task torna in sviluppo. Dopo due respingimenti il PM avvisa l’utente.
- Se il codice cambia dopo il PASS usare `rework` con motivo e richiedere nuova revisione.
- La CLI verifica PR, destinazione e integrazione. Se la PR è stata integrata prima della revisione, registrarla con `pr` dopo il PASS. La sua testa deve coincidere con il commit approvato. Senza PR verifica che il commit approvato sia antenato di main. Per un task marcato `manual` fornire anche `--approval` per la chiusura.
- La chiusura dell’ultimo task non sblocca la fase seguente.

## Sospensioni e passaggi

Usare `pause` o `block` con `--reason`, checkpoint e commit disponibili. Il titolare usa `resume` per riprendere e `release` con motivo per restituire il task. Dopo 60 minuti senza aggiornamenti CLAIMED, IN_PROGRESS e IN_REVIEW risultano STALE. Lo stato si calcola al momento della lettura e si riflette sulla dashboard alla scrittura successiva. Nessuna liberazione automatica.

Il PM può riassegnare un task sospeso, bloccato, inattivo o già consegnato. Leggere prima lo storico e recuperare il commit pubblicato. Una consegna riassegnata richiede nuova revisione.

```sh
npm run agent -- reassign T-101 --agent codex-pm --pm --to sol-101-c --branch codex/t-101-c --approval "$DECISIONE" --reason "Passaggio di sessione"
```

## Estensioni e Issue

Per un nuovo task concordato, predisporre la specifica e aggiornare la tracciabilità. Esempio di inserimento tra due task ancora da completare.

```sh
npm run agent -- add T-108 --agent codex-pm --pm --role media_worker --title "Verifica aggiuntiva" --deps T-106 --blocks T-107 --approval "$DECISIONE"
```

[ReKeep Tasks](https://github.com/elkouaitianas/foto-cleanup/actions/workflows/tasks.yml) esegue i test e sincronizza in serie le Issue del registro. La prima prenotazione apre la Issue, DONE la chiude. Le consegne storiche importate non generano Issue. Scrivere commenti fuori dalla sezione gestita. In caso di errore controllare il registro e rilanciare il workflow da main. Solo in assenza di una sincronizzazione attiva il PM può usare `node scripts/issues.mjs` con gh autenticato. Per aggiornare il protocollo pubblicare gli script su main e riallineare la copia su coordination/state preservando registro e storico.
