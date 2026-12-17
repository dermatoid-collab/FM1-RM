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

Libreria firmware (menu ☰): cataloghi FM-1 (FM-1 Firmware Hub + elenco di fm1-emu) e SMK-37
(porting di genkigenki), con schermate, ricerca, download dai siti degli autori e uso offline.

Prossime fasi: MIDI USB/Bluetooth,
export/import dei salvataggi `.fm1save` e banchi DX7 `.syx`, rifiniture SMK-37.

## Uso

- **☰** in alto a sinistra: firmware incluso, apri `.fwsc` da file, riavvio, colore pannello,
  riga di stato, licenze.
- Tasti e pulsanti: tocco (più dita insieme; scorrendo sui tasti si fa glissando).
  Encoder: trascina in su/giù. MASTER: trascina in su/giù.
- Riga di stato: velocità rispetto al tempo reale (deve restare 1.00x), carico CPU del thread
  di emulazione, buffer audio, underrun.
- L'emulazione si ferma quando l'app va in background e riparte (dalla flash salvata) quando torna
  in primo piano.

## Build

Solo GitHub Actions: ogni push su `main` produce l'artefatto `FM1-RM-b<numero>.apk`. L'APK è
firmato con una chiave fissa (`app/fm1rm.keystore`, non segreta) così ogni build si installa come
aggiornamento della precedente.

## Licenze

Codice di FM1-RM: MIT. fm1-emu: MIT (Joakim Eriksson). Firmware V15 incluso: Apache-2.0
(M-VAVE, FM1 Open SDK). Testi completi in `app/src/main/assets/licenses/`.
FM1-RM non è affiliato a M-VAVE.
