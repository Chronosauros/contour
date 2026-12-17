package io.github.chronosauros.contour.core.native

/** Pure session contract used by the Android transport AND fake-transport tests. */
interface NativePort {
    val deviceKey: String
    fun guard()
    fun pause(ms: Long)
    fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray)
    fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray
    /** Payload bytes (after the report ID) of the descriptor's [kind] report [id]. Only the families that check exact
     * input lengths ask (native Moondrop); the app's own port keeps this default, the bench tool answers it. */
    fun payloadSize(id: Int, kind: NativeHidReports.Kind): Int = error("This port does not know the HID report descriptor")
    /**
     * One class request to the HID interface the app holds, on the control pipe: [toDevice] true is `21`, false `A1`; [request], [value] and the high byte of wIndex ([entity]) are the caller's, the low byte of wIndex is the
     * interface. Returns the bytes moved, below 0 when the DAC or the port does not take it (the bench tool has no control pipe). Only UAC volume uses it.
     */
    fun classRequest(toDevice: Boolean, request: Int, value: Int, entity: Int, data: ByteArray): Int = -1
    /** A note from a session for the operator (the bench tool prints it); the app ignores it. */
    fun log(message: String) {}
}
/** A recorded exchange spanning USB connections. A live phone port must end its session at SET. */
interface SettingReplayPort : NativePort {
    /** True only when the log records a detach and return after the frame just consumed. */
    val reconnectedAfterLastFrame: Boolean
}
