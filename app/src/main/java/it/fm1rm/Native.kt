package it.fm1rm

import android.graphics.Bitmap

/** The emulator (native/, Rust): fm1-emu's machine, its panel, audio out. */
object Native {
    init {
        System.loadLibrary("fm1droid")
    }

    /**
     * Boot a firmware package (.fwsc) with its saved flash records; null, or why it failed.
     * [usb]: a USB cable to a computer plugged in from power-on (for a web editor; it costs the
     * emulation about as much again: the firmware's 1 kHz USB frame interrupts).
     */
    @JvmStatic external fun boot(pkg: ByteArray, saved: ByteArray?, mhz: Int, flashPart: Int, jit: Boolean, usb: Boolean): String?

    /** MIDI from the computer over the USB cable: one or more whole messages. */
    @JvmStatic external fun usbSend(data: ByteArray)

    /** What the device sent over the USB cable since the last call: (len16 big-endian, bytes)*, or null. */
    @JvmStatic external fun usbTake(): ByteArray?

    /** The device's USB name once the computer has set it up, else null. */
    @JvmStatic external fun usbProduct(): String?

    /** Stop the machine: its save records (empty if the flash is as booted), null if none ran. */
    @JvmStatic external fun stop(): ByteArray?

    /** The running machine's whole flash as save records, without stopping it (null: none runs). */
    @JvmStatic external fun records(): ByteArray?

    /** The save records when the flash changed since the last call, else null. */
    @JvmStatic external fun takeSave(): ByteArray?

    @JvmStatic external fun running(): Boolean

    /** 0 the FM-1, 1 the SMK-37 (the panel drawn). */
    @JvmStatic external fun board(): Int
    @JvmStatic external fun panelWidth(): Int
    @JvmStatic external fun panelHeight(): Int

    /** Draw the panel into [bitmap] (ARGB_8888, panelWidth x panelHeight); true when it changed. */
    @JvmStatic external fun draw(bitmap: Bitmap): Boolean

    /** A touch in panel pixels: [action] 0 down, 1 move, 2 up. */
    @JvmStatic external fun touch(action: Int, pointer: Int, x: Float, y: Float)

    /** MIDI bytes into the MIDI IN jack. */
    @JvmStatic external fun midi(data: ByteArray, offset: Int, length: Int)

    /**
     * InfeKt-FM1's sounds into a firmware's flash, over an emulated USB cable (the machine must be
     * stopped): `0, len16, report, save records` or `1, len16, error`. See InfeKt.kt.
     */
    @JvmStatic external fun infektInstall(pkg: ByteArray, saved: ByteArray?, jobs: ByteArray, mhz: Int, flashPart: Int, jit: Boolean): ByteArray

    @JvmStatic external fun status(): String
    /** The FM-1's keyboard: 0 its own pill keys, 1 piano keys (as the SMK-37's), the same notes. */
    @JvmStatic external fun setKeyStyle(style: Int)
    /** 0 auto (cap up / down, ring around the knob), 1 up / down only, 2 around the centre only. */
    @JvmStatic external fun setKnobMode(mode: Int)
    /** FM-1: the controller the mod slider sends (0..119). */
    @JvmStatic external fun setModCc(cc: Int)
    @JvmStatic external fun setTheme(id: Int)
    @JvmStatic external fun themeCount(): Int
    @JvmStatic external fun themeName(id: Int): String
    @JvmStatic external fun setGain(milli: Int)
    @JvmStatic external fun version(): String
}
