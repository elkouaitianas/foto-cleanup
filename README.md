# ReKeep per Android
[Dashboard task](https://github.com/elkouaitianas/foto-cleanup/blob/coordination/state/docs/TASK_BOARD.md) · [Coordinamento](docs/AGENT_COORDINATION.md) · [Specifiche e dipendenze](docs/REQUIREMENTS_TRACEABILITY.md)


## M0 · Installazione e aggiornamento

Applicazione nativa Kotlin e Jetpack Compose, Android 8 o successivo. Questa fase mostra il numero di build e consente di cambiare tema. Non accede alla rete né alla galleria. Il tema resta nelle preferenze locali. L’analisi dei contenuti inizierà nella M1 dopo conferma.

Per provare l’aggiornamento, installa la prima APK firmata, attiva il tema chiaro e poi installa la seconda APK firmata senza disinstallare la prima. Verifica che il numero di build sia aumentato e che il tema sia rimasto chiaro.

### Build riproducibile

Usa JDK 17 e Android SDK 35 con Build Tools 35.0.0. Su Windows esegui da PowerShell

```powershell
$env:REKEEP_VERSION_CODE = "2"
.\gradlew.bat testDebugUnitTest lintDebug assembleRelease
```

Su Linux e macOS esegui `REKEEP_VERSION_CODE=2 ./gradlew testDebugUnitTest lintDebug assembleRelease`. La CI esegue questi controlli e verifica i permessi del pacchetto. Il risultato della CI è un artefatto **non firmato**. Per installarlo occorre prima firmarlo con apksigner. La firma di sviluppo resta separata dalla CI pubblica. Per aggiornare occorrono lo stesso certificato e un numero di build crescente. Non caricare chiavi, password o file personali nel repository.

## M-1 · Prototipo HTML

Prototipo interattivo per la revisione di foto e video su Android. Fase M-1.

Scarica [ReKeep-M-1.html](prototype/ReKeep-M-1.html) tramite il pulsante di download del file e aprilo in un browser moderno. Non serve un server. Immagini sintetiche e dati dimostrativi sono incorporati nel file.

## Prova guidata

1. Cambia tema e apri le foto simili. Confronta gli scatti e prova la revisione con uno scorrimento laterale.
2. Rivedi la selezione, annulla oppure conferma il cestino simulato.
3. In Video modifica il taglio e la qualità. Controlla la dimensione stimata.
4. In Smart crea una categoria con una descrizione, regole ed esempi. Controlla anche Dati.

La demo non legge la galleria, non richiede rete e non scrive file. Le elaborazioni, inclusi AI, video e conferma del cestino, sono simulazioni. Ricaricando la pagina si riparte dai dati iniziali.

## Sviluppo

I profili dei ruoli sono in [.codex/agents](.codex/agents). Ogni fase richiede revisione indipendente e conferma dell'utente prima di passare alla successiva. Dopo M-1 sono previste la configurazione Android, la scansione locale, le categorie di base e la revisione con cestino. La compressione video viene subito dopo M3.

## Test automatici su emulatore

Apri [ReKeep Emulator](https://github.com/elkouaitianas/foto-cleanup/actions/workflows/upgrade.yml), scegli **Run workflow**, seleziona il ramo e conferma. Non serve Android Studio. Anche le modifiche Android su main e nelle pull request avviano i test. Ogni esecuzione crea due dispositivi temporanei separati, Android 15 (API 35) e Android 17 (API 37). Le immagini Google non riproducono Samsung One UI.

Su ciascun dispositivo il workflow installa la build debug 1, cambia tema, aggiorna alla 2 e verifica la preferenza. Poi azzera i dati della sola app di prova sull’emulatore e avvia i test Compose su avvio e versione, tema dopo ricreazione della schermata e permessi. I controlli sui permessi riflettono la M0. Per la M1 vanno adattati ai permessi di lettura approvati.

Nella pagina della singola esecuzione, sotto **Artifacts**, scarica rekeep-emulator-api-35 o rekeep-emulator-api-37. I pacchetti contengono le schermate e i report prodotti fino a quel momento, conservati per sette giorni. Nel repository pubblico sono visibili anche i risultati. Usa solo dati simulati.

Per eseguire i test Compose in locale da Windows con SDK e JDK configurati, collega esclusivamente un emulatore dedicato e usa `.\gradlew.bat connectedDebugAndroidTest`. Gradle può installare e disinstallare la variante di prova sui dispositivi collegati. Non collegare il telefono personale a questa esecuzione.
