# ReKeep · Piano e dipendenze

[Stato corrente](TASK_BOARD.md) · [Regole di consegna](AGENT_WORKFLOW.md)

La compressione video M7 segue M3. Ogni fase richiede conferma esplicita, anche dopo il superamento dei test. I primi tre task ricostruiscono le consegne precedenti.

| Fase | Specifica e criteri | Ruolo | Dipende da |
|---|---|---|---|
| M-1 | [T-001 · Prototipo interattivo offline](tasks/T-001.md) | `android_worker` | — |
| M0 | [T-002 · Applicazione Android e aggiornamento](tasks/T-002.md) | `android_worker` | T-001 |
| M0 | [T-003 · Test automatici e permessi su API 35 e 37](tasks/T-003.md) | `android_worker` | T-002 |
| M1 | [T-101 · Stato dei permessi multimediali](tasks/T-101.md) | `android_worker` | T-003 |
| M1 | [T-102 · Schema Room dell’indice locale](tasks/T-102.md) | `android_worker` | T-003 |
| M1 | [T-103 · Lettura MediaStore](tasks/T-103.md) | `media_worker` | T-101 |
| M1 | [T-104 · Scansione incrementale e ripresa](tasks/T-104.md) | `media_worker` | T-102, T-103 |
| M1 | [T-105 · Dashboard della scansione](tasks/T-105.md) | `android_worker` | T-104 |
| M1 | [T-106 · Collaudo con 30.000 elementi sintetici](tasks/T-106.md) | `media_worker` | T-105 |
| M1 | [T-108 · Scansione durante le modifiche di MediaStore](tasks/T-108.md) | `media_worker` | T-106 |
| M1 | [T-109 · Esito della scansione dopo un giorno e senza memoria](tasks/T-109.md) | `android_worker` | T-108 |
| M1 | [T-107 · Verifica e chiusura M1](tasks/T-107.md) | `reviewer` | T-106, T-108, T-109 |
| M1 | [T-110 · Indice e risultati con accesso parziale o revocato](tasks/T-110.md) | `android_worker` | T-107 |
| M1 | [T-111 · Prova dei totali dopo la revoca e limiti noti prima di M2](tasks/T-111.md) | `android_worker` | T-110 |
| M2 | [T-201 · Duplicati esatti](tasks/T-201.md) | `media_worker` | T-107, T-110, T-111 |
| M2 | [T-202 · Screenshot, provenienza WhatsApp e video](tasks/T-202.md) | `media_worker` | T-201 |
| M2 | [T-204 · Risultati M2 completi e aggiornati](tasks/T-204.md) | `media_worker` | T-202 |
| M2 | [T-205 · Ricerca dei duplicati che non si blocca su un file](tasks/T-205.md) | `media_worker` | T-204 |
| M2 | [T-203 · Verifica categorie M2](tasks/T-203.md) | `reviewer` | T-202 |
| M3 | [T-301 · Griglia, revisione e protezioni](tasks/T-301.md) | `android_worker` | T-203, T-204 |
| M3 | [T-302 · Cestino Android e ripristino](tasks/T-302.md) | `android_worker` | T-301 |
| M3 | [T-303 · Verifica revisione M3](tasks/T-303.md) | `reviewer` | T-302 |
| M3 | [T-304 · Cestino sicuro nei casi rari e con molti file](tasks/T-304.md) | `android_worker` | T-303 |
| M7 | [T-701 · Editor video locale](tasks/T-701.md) | `video_worker` | T-303, T-304 |
| M7 | [T-702 · Compressione ed esportazione video](tasks/T-702.md) | `video_worker` | T-701 |
| M7 | [T-703 · Verifica editor M7](tasks/T-703.md) | `reviewer` | T-702 |
| M7 | [T-704 · Nuovi video con la risoluzione promessa](tasks/T-704.md) | `video_worker` | T-702 |
| M7 | [T-705 · Video TS esclusi e permesso sulla posizione su Android 10](tasks/T-705.md) | `video_worker` | T-704, T-205 |
| M7 | [T-706 · Testo sulla posizione e osservazioni di T-705](tasks/T-706.md) | `video_worker` | T-705 |
| M7 | [T-707 · Parte giusta, audio ed esito dei nuovi video](tasks/T-707.md) | `video_worker` | T-706 |
| M4 | [T-401 · Raggruppamento foto simili](tasks/T-401.md) | `media_worker` | T-703, T-704, T-205, T-705, T-706, T-707 |
| M4 | [T-402 · Rilevamento mosso e verifica M4](tasks/T-402.md) | `media_worker` | T-401 |
| M4 | [T-403 · Stesso foglio rifotografato](tasks/T-403.md) | `media_worker` | T-402 |
| M5 | [T-501 · Classificazione AI sul dispositivo](tasks/T-501.md) | `ai_worker` | T-402 |
| M5 | [T-502 · Verifica AI M5](tasks/T-502.md) | `reviewer` | T-501 |
| M6 | [T-601 · Categorie con regole, esempi e linguaggio naturale](tasks/T-601.md) | `ai_worker` | T-502 |
| M6 | [T-602 · Preferenze, protezioni e verifica M6](tasks/T-602.md) | `android_worker` | T-601 |
| M8 | [T-801 · Tagli intelligenti e highlight](tasks/T-801.md) | `video_worker` | T-602 |
| M8 | [T-802 · Duplicati video e verifica M8](tasks/T-802.md) | `video_worker` | T-801 |
| M9 | [T-901 · Statistiche locali](tasks/T-901.md) | `android_worker` | T-802 |
| M9 | [T-902 · Prestazioni e verifica M9](tasks/T-902.md) | `reviewer` | T-901 |
| M10 | [T-990 · Revisione privacy](tasks/T-990.md) | `reviewer` | T-902 |
| M10 | [T-991 · Preparazione e verifica del rilascio](tasks/T-991.md) | `architect` | T-990 |
