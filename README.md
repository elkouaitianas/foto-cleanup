# ReKeep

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
