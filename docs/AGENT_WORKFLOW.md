# Sviluppo e revisione

1. Il coordinatore Astra usa la [dashboard](TASK_BOARD.md), verifica l’OK di fase e delimita per ogni task requisiti, dipendenze, file, interfacce, test e criteri. I task indipendenti possono procedere in parallelo su worktree diversi. Prima di assegnare file condivisi, concordare le interfacce e serializzare gli interventi in conflitto.
2. Il worker Sol registra la prenotazione, implementa e testa. Scrive il [report](reports/TEMPLATE.md) in `docs/reports/T-NNN.md`. Pubblica lo SHA da verificare. Nessuna conclusione basata su una simulazione se il criterio richiede un comportamento effettivo.
3. Un reviewer Astra distinto riceve specifica, vincoli e diff del commit esatto. Ripete le prove in un checkout pulito. Controlla regressioni, privacy, accessi ai file, casi di interruzione, permessi, prestazioni e duplicazioni. Prima scrive il proprio esito, poi confronta il report del worker. Registra il [verbale](reviews/TEMPLATE.md) in `docs/reviews/T-NNN-rN.md` in un commit documentale separato dal codice approvato. Integra il verbale separatamente mantenendo inalterata la testa della PR verificata.
4. Ogni criterio è PASS, FAIL o NON VERIFICABILE QUI. Indicare il test mancante e chi lo eseguirà. Un difetto o una verifica obbligatoria mancante impedisce il PASS. In caso di FAIL il worker riceve i soli rilievi riproducibili e corregge. Dopo due respingimenti avvisare l’utente. Un cambio di requisito richiede accordo esplicito.
5. Il PM controlla SHA, CI e integrazione su main, aggiorna [la tracciabilità](REQUIREMENTS_TRACEABILITY.md), poi registra DONE. A fine fase consegna risultati, eventuale APK firmata e procedura di prova. Attende il successivo OK. L’integrazione tecnica non equivale al collaudo personale.

## Prove

- Coordinamento con `npm run test:agent` in Node 22 o successivo.
- Android con `./gradlew testDebugUnitTest lintDebug assembleRelease` e workflow ReKeep Emulator su API 35 e 37. Su Windows usare `.\gradlew.bat`. Solo emulatori dedicati e contenuti sintetici.
- I controlli specifici M0 vanno adattati nella fase che cambia i permessi o la schermata iniziale. Il reviewer confronta ogni modifica alle autorizzazioni con lo scopo concordato.
