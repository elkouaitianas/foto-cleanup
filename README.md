# ReKeep per Android
[Dashboard task](https://github.com/elkouaitianas/foto-cleanup/blob/coordination/state/docs/TASK_BOARD.md) · [Coordinamento](docs/AGENT_COORDINATION.md) · [Specifiche e dipendenze](docs/REQUIREMENTS_TRACEABILITY.md)


## M7 · Editor video

Dalla revisione, la scheda di un video apre **Taglia o riduci questo video**. La pagina mostra solo la parte scelta, con un cursore e con pulsanti che fanno le stesse cose, e propone le qualità che riducono davvero quel video, ciascuna con una stima della dimensione. Il file originale viene solo letto. Prova sul telefono: [docs/testing/T-701.md](docs/testing/T-701.md).

**Salva come nuovo video** crea un file nuovo in `Movies/ReKeep`, tutto sul dispositivo. Il lavoro continua mentre si usa un'altra app, con una notifica che mostra l'avanzamento e permette di annullare. Il file resta nascosto finché non è completo e controllato; se il lavoro si interrompe, ReKeep elimina soltanto il proprio file incompleto, al più tardi all'avvio successivo. L'originale non viene mai segnato in automatico. Prova: [docs/testing/T-702.md](docs/testing/T-702.md).

| Permesso | Perché |
|---|---|
| `FOREGROUND_SERVICE`, con i tipi `MEDIA_PROCESSING` e `DATA_SYNC` | Continuare il salvataggio mentre si usa un'altra app |
| `POST_NOTIFICATIONS` | Mostrare avanzamento e annullamento. Chiesto al primo salvataggio; senza, il salvataggio funziona lo stesso |
| `WRITE_EXTERNAL_STORAGE`, solo fino ad Android 9 | Creare il nuovo file |

## M3 · Revisione

A scansione completata la schermata iniziale apre quattro categorie: duplicati identici, screenshot, WhatsApp e video. Ogni elemento si può conservare o segnare per il cestino, dalla griglia o uno alla volta, con uno swipe o con i pulsanti. Nulla è scelto in anticipo, un elemento conservato è protetto e in ogni gruppo di duplicati una copia non può essere segnata. Da Android 11 la pagina **Cestino** sposta i file segnati nel cestino di Android e li ripristina, sempre dopo la conferma di sistema. Prima ReKeep rilegge i file e confronta ogni duplicato con la copia che resta. Con `ACCESS_MEDIA_LOCATION` confronta anche la posizione. Senza quel permesso restano dove sono i duplicati e i file che possono avere una copia non confrontata. Un file senza altre copie resta dov’è finché nel cestino di Android ce n’è uno identico, chiunque l’abbia spostato. L’elenco dei file spostati resta sul dispositivo, senza nomi né percorsi, anche se l’accesso viene ristretto: serve per ripristinarli. Prima di Android 11 non c’è un cestino di sistema e nessun file viene spostato. ReKeep non elimina mai in modo definitivo. Le scelte restano sul dispositivo, fuori dai backup, e si azzerano se l’accesso a foto e video viene ristretto. Prova con TalkBack: [docs/testing/T-301.md](docs/testing/T-301.md).

## M1 · Indice locale

La schermata iniziale chiede l’accesso a foto e video dopo un gesto esplicito, mostra l’ambito concesso e avvia, sospende, riprende o ripete la scansione. A scansione completata mostra numero e spazio occupato. L’indice conserva solo identificativi, dimensioni e date, resta sul dispositivo e non modifica i file.

## M0 · Installazione e aggiornamento

Applicazione nativa Kotlin e Jetpack Compose, Android 8 o successivo. L’app mostra il numero di build e consente di cambiare tema. Non accede alla rete. Il tema resta nelle preferenze locali.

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

Apri [ReKeep Emulator](https://github.com/elkouaitianas/foto-cleanup/actions/workflows/upgrade.yml), scegli **Run workflow**, seleziona il ramo e conferma. Non serve Android Studio. Anche le modifiche Android su main e nelle pull request avviano i test. Ogni esecuzione crea tre dispositivi temporanei separati, Android 15 (API 35) e Android 17 (API 37), oltre ad Android 8 (API 26). Le immagini Google non riproducono Samsung One UI.

Su ciascun dispositivo il workflow installa la build debug 1, cambia tema, aggiorna alla 2 e verifica la preferenza. Poi azzera i dati della sola app di prova sull’emulatore e avvia i test Compose su avvio e versione, tema dopo ricreazione della schermata e permessi. I controlli sui permessi riflettono la M1. La revisione è provata su copie reali, anche con la schermata ricreata e in un nuovo processo. Il workflow aggiunge anche una piccola galleria sintetica, la scansiona dalla schermata e confronta i conteggi con MediaStore. Il collaudo con 30.000 elementi si avvia a parte: vedi [docs/testing/T-106.md](docs/testing/T-106.md).

Nella pagina della singola esecuzione, sotto **Artifacts**, scarica rekeep-emulator-api-26, rekeep-emulator-api-35 o rekeep-emulator-api-37. I pacchetti contengono le schermate e i report prodotti fino a quel momento, conservati per sette giorni. Nel repository pubblico sono visibili anche i risultati. Usa solo dati simulati.

Per eseguire i test Compose in locale da Windows con SDK e JDK configurati, collega esclusivamente un emulatore dedicato e usa `.\gradlew.bat connectedDebugAndroidTest`. Gradle può installare e disinstallare la variante di prova sui dispositivi collegati. Non collegare il telefono personale a questa esecuzione.
