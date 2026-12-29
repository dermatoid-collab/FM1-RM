# FM1-RM

Emulatore **M-VAVE FM-1** e **M-VAVE SMK-37** per Android (telefoni ARM64, Android 8+).

Il motore è [fm1-emu](https://github.com/joakimeriksson/fm1-emu) di Joakim Eriksson (MIT),
usato **senza modifiche**: CPU a due core con JIT nativo ARM64, periferiche, LCD, flash e audio
del chip. Il pannello (FM-1 e SMK-37) è disegnato dallo stesso codice di fm1-emu, quindi è
identico all'originale. FM1-RM aggiunge la parte Android: audio AAudio a bassa latenza, multitouch,
libreria firmware e salvataggi.

## Struttura

| Percorso | Contenuto |
|---|---|
| `native/` | Rust: interfaccia JNI, thread di emulazione e sincronizzazione audio, AAudio, input touch del pannello. Dipende da fm1-emu fissato a un commit (`Cargo.toml`) |
| `native/src/upstream/` | Codice del pannello copiato da fm1-emu (`crates/fm1-live/src/panel*.rs`) con la sua licenza |
| `app/` | App Kotlin: schermata a tutto schermo, menu, apertura file, salvataggi |
| `.github/workflows/android.yml` | Build dell'APK su GitHub Actions (push su `main`) |

## Stato

**Fase 1** (questa): firmware stock V15 incluso, qualsiasi `.fwsc` apribile da file, pannello FM-1
e SMK-37 completo e multitouch, audio, salvataggio automatico della flash per ogni firmware.

Libreria firmware (menu ☰): per l'FM-1 l'elenco ufficiale di [The Firmware Hub](https://thefirmwarehub.com)
(CC BY 4.0, letto al massimo una volta al giorno come chiedono le sue regole) unito ai test di fm1-emu;
per l'SMK-37 i porting di genkigenki dall'elenco di fm1-emu. Schermate, ricerca, badge (beta, non
testato, problemi noti), download dalle release degli autori con verifica SHA-256, uso offline.

Nell'APK c'è solo il firmware ufficiale M-VAVE V15. Tutti gli altri si scaricano dalla libreria
(dai siti degli autori, verificati) o si aprono da file, e restano sul telefono solo finché li usi;
quelli che tieni (★) vivono nella tua cartella di backup (vedi sotto). Il firmware SMK-37 Pro 016 di
M-VAVE (licenza proprietaria) l'app lo scarica una volta dal server di M-VAVE. SHRUB di Xfer Records
(gratuito, tutti i diritti riservati) si scarica dal sito dell'autore come gli altri.

Prossime fasi: MIDI USB/Bluetooth,
banchi DX7 `.syx`, rifiniture SMK-37.

## Uso

- **☰**: libreria, firmware M-VAVE (FM-1 V15, SMK-37 016), apri `.fwsc` da file, riavvio,
  colore pannello, riga di stato, licenze; con InfeKt, "Suoni InfeKt" (vedi sotto).
- **☰ → ⇄ Passa a SMK-37 / FM-1**: passa all'altro strumento, con l'ultimo firmware usato su
  quello (la prima volta: V15 per l'FM-1, il firmware M-VAVE per l'SMK-37).
- Tasti e pulsanti: tocco (più dita insieme; scorrendo sui tasti si fa glissando).
  Encoder e MASTER, come in EMU-RM: sul cappuccio trascina in su/giù (o a destra/sinistra);
  sul bordo attorno alla manopola ruota il dito attorno al centro (un clic ogni 18°, MASTER
  da un estremo all'altro in 270°). ☰ → Manopole: automatico, solo su/giù o solo ruotando.
- FM-1, aggiunte rispetto all'originale: **PRESET− / PRESET+** accanto alle manopole (un passo
  di PRESETS a tocco, tenuti premuti scorrono), con OCT− / OCT+ spostati sotto; sullo **schermo**
  scorri in su/giù per cambiare preset, a destra/sinistra per SELECT; nella fascia bassa dello schermo
  (dove molti firmware mostrano i parametri delle manopole) su/giù gira KNOB1–4, quella della colonna toccata.
- FM-1, ☰ → Tastiera: i tasti originali a pillola oppure una tastiera a pianoforte come quella
  dell'SMK-37 (tasti bianchi e neri contigui, più grandi), con le stesse 27 note F3–G5: vale per ogni firmware.
- FM-1, **HOLD** (sotto PLAY/REC, dell'app): i tasti suonati restano premuti finché non suoni un nuovo
  accordo (per arpeggiatori e pad, con ogni firmware); toccalo di nuovo per spegnerlo. InfeKt ha anche il
  suo HOLD dell'arpeggiatore: REC nella pagina HOME.
- FM-1, **PITCH e MOD** (dell'app): due wheels a rullo affiancate alla tastiera, alte come lei (la fascia è larga quanto serve a
  lasciare a sinistra, tra wheels e tastiera e a destra dei pulsanti lo stesso margine che il pannello ha
  tra schermo e pulsanti),
  che suonano nel MIDI IN del synth (canale 1, senza costo di CPU). Il rullo segue il dito. PITCH
  quando lasci torna al centro con un ritorno morbido (circa 0,2 s, come la molla di una wheel;
  ripreso al volo riparte da dove si trova); di quanto piega lo decide il firmware (V15 un'ottava,
  InfeKt e Felucca 2 semitoni). MOD resta dove lo lasci e manda un CC, assegnabile da ☰ → Mod wheel
  (CC 1 di serie, oppure 2, 7, 11, 74 o un altro numero). Non tutti i firmware rispondono a ogni CC.
- **Cartella di backup** (☰ → Cartella di backup, o Libreria → Cartella backup): una cartella del
  telefono scelta da te, collegata una volta. Finché non è collegata, l'app lo segnala all'avvio.
  Contiene i firmware preferiti ★ (solo la build più recente di ognuno), i loro suoni e quelli di
  V15 (aggiornati da soli quando chiudi o cambi firmware), tutti gli snapshot e un indice
  `fm1rm-backup.json`. Dopo l'installazione di una nuova build, collegando la stessa cartella torna
  tutto (se un firmware ha già suoni diversi sul telefono, prima li tengo come snapshot "Prima del
  ripristino"). Può contenere firmware non liberi: è per uso tuo, non condividerla.
- **★ preferiti**: la stella in alto a destra (sul firmware che suona) o su ogni riga della libreria
  tiene un firmware: va nella cartella di backup. Toccata di nuovo, lo toglie. Un firmware senza ★
  resta sul telefono solo finché lo usi: quando ne suoni un altro, se ne va (i suoi suoni e snapshot
  restano, per quando lo riscarichi). Scaricando una build nuova di un preferito, prende il posto di
  quella vecchia.
- **Aggiornare un firmware**: quando la libreria ha una build più nuova di quella sul telefono, la
  riga mostra "↑ aggiornamento"; toccala e scegli **Aggiorna a …**. Prima i suoni della build vecchia
  diventano uno snapshot "Prima dell'aggiornamento" (nella cartella di backup con il firmware dentro,
  così si può riaprire anche dopo); un preferito ★ passa alla build nuova.
- **Libreria → Sul telefono**: V15, i preferiti ★ e quello in uso, ognuno con la sua provenienza.
- Riga di stato (nascosta di serie, ☰ → Mostra stato): velocità rispetto al tempo reale (deve restare 1.00x), carico CPU del thread
  di emulazione, buffer audio, underrun.
- L'emulazione si ferma quando l'app va in background e riparte (dalla flash salvata) quando torna
  in primo piano.

### Editor web via USB e snapshot

- **☰ → Editor web via USB**: apre nell'app un editor o installatore web che usa Web MIDI (Chrome
  sul computer), collegato al synth emulato come da un cavo USB. Android non ha Web MIDI: l'app lo
  fornisce con un suo ponte (`assets/webmidi.js`); la pagina è quella del sito, caricata come in un
  browser. Mentre l'editor è aperto il synth gira con il cavo collegato (più pesante); "Suona il synth"
  torna al pannello con l'editor aperto dietro, "Chiudi editor" toglie il cavo. I file che l'editor
  fa scaricare finiscono in Download/FM1-RM. Provato con l'editor di InfeKt (si collega, legge
  patch e wave). **SHRUB**: ☰ → Editor SHRUB apre shrub.audio/editor; sperimentale: nella prova sul
  server (emulazione lenta) l'editor scambia dati con il synth ma resta su "Looking for SHRUB…".
  L'installatore web di SHRUB non funziona (riavvia l'FM-1 in modalità aggiornamento, che
  l'emulatore non ha) e non serve: il firmware lo carica l'app.
- **☰ → Snapshot dei suoni**: salva con un nome tutta la flash del firmware in uso (suoni, banchi,
  impostazioni), senza fermare il synth; ricaricala quando vuoi, esportala come file `.fm1save` o
  importala da file. Il file esportato contiene anche il firmware (la stessa versione): importato
  dopo una reinstallazione o su un altro telefono rimette firmware e suoni, senza rete. Il firmware
  dentro il file è una copia personale: non ridistribuire i file con firmware non liberi (SHRUB, M-VAVE).

### Suoni di InfeKt

Il file firmware di InfeKt non contiene suoni: sull'FM-1 vero l'installatore web li manda via
USB. L'app fa lo stesso dentro l'emulatore (cavo USB emulato, stesso protocollo, con le risposte
del firmware), poi tiene la flash risultante come salvataggio di InfeKt.

- Al primo avvio di InfeKt l'app scarica dal sito di InfeKt il suo pacchetto di installazione
  (`infekt-fm1_installer_1.26.0.zip`, 2,1 MB, verificato) e installa i banchi di fabbrica A e B
  (256 suoni) e le 9 wavetable di Sete. Il pacchetto resta sul telefono.
- **☰ → Suoni InfeKt → Importa suoni da file**: si possono scegliere più file insieme.
  - il pacchetto di installazione `.zip` di InfeKt (scaricato a parte, per esempio senza rete):
    installa banchi A e B e wavetable;
  - `.syx` o `.mid` con suoni InfeKt o Access Virus (single dump): si sceglie il banco A–F, i
    suoni vanno dal posto 1 in poi, un file dopo l'altro; oppure "dove dice il file" per i backup
    di InfeKt e i banchi di fabbrica, che portano scritto il loro banco;
  - `W12_nome.wav`: una forma d'onda a ciclo singolo nella wavetable 12 (da 2 a 63).

I banchi e le wavetable sono degli autori di InfeKt e dei loro sound designer (Vengeance Sound,
Alan Marcero, Sete) e non sono nell'APK.

## Build

Solo GitHub Actions: ogni push su `main` produce l'artefatto `FM1-RM-b<numero>.apk`. L'APK è
firmato con una chiave fissa (`app/fm1rm.keystore`, non segreta) così ogni build si installa come
aggiornamento della precedente.

## Licenze

Codice di FM1-RM: MIT. fm1-emu: MIT (Joakim Eriksson). Firmware V15 incluso: Apache-2.0
(M-VAVE, FM1 Open SDK). Testi completi in `app/src/main/assets/licenses/`.
FM1-RM non è affiliato a M-VAVE.
