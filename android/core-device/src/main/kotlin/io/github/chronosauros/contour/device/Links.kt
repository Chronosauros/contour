package io.github.chronosauros.contour.device

enum class ReportKind { INPUT, OUTPUT, FEATURE }

data class LinkCapabilities(
    val supportsGetInputReport: Boolean,
    val supportsUacClassRequest: Boolean,
    val reportSizes: Map<Int, Int> = emptyMap(),
    /** A size by ID alone cannot prove that a particular report kind exists. */
    private val descriptorSize: ((Int, ReportKind) -> Int?)? = null,
) {
    fun payloadSize(reportId: Int, kind: ReportKind): Int? = descriptorSize?.invoke(reportId, kind)
}

data class ClassRequest(
    val requestType: Int,
    val request: Int,
    val value: Int,
    val index: Int,
    val length: Int = 0,
    /** IN fills this buffer, OUT transmits it. wIndex holds the entity in its high byte.
     * The native adapter supplies the physical interface in the low byte. */
    val data: ByteArray = ByteArray(length.also { require(it in 0..65535) }),
) {
    constructor(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray) :
        this(requestType, request, value, index, data.size, data)

    val input get() = requestType and 0x80 != 0

    /** Immutable transfer snapshot for classification and deterministic comparison. */
    fun frame(): WireFrame {
        require(requestType in 0..255 && request in 0..255)
        require(value in 0..65535 && index in 0..65535 && length in 0..65535 && length == data.size)
        val setup = byteArrayOf(
            requestType.toByte(), request.toByte(), value.toByte(), (value shr 8).toByte(),
            index.toByte(), (index shr 8).toByte(), length.toByte(), (length shr 8).toByte(),
        )
        return WireFrame(TransportKind.USB_HID, null, if (input) setup else setup + data)
    }
}

const val CLASS_REQUEST_UNSUPPORTED: Int = -1

class LinkClosedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
/** The attached unit runs a firmware from before the maker added the EQ. No frame was sent. */
class FirmwareWithoutEqException(message: String) : RuntimeException(message)

class LinkTimeoutException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Payloads exclude the report ID. The adapter checks the physical endpoint on every transfer.
 * It offers each candidate input to matches and throws LinkTimeoutException on expiry.
 * Only adapters wait in real time. Replay accounts for the same pauses without sleeping.
 */
interface ReportLink {
    val capabilities: LinkCapabilities
    suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray)
    suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray
    suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray?
    suspend fun classRequest(req: ClassRequest): Int = CLASS_REQUEST_UNSUPPORTED
    suspend fun pause(ms: Int)
    /** How long the unit has kept output reports waiting since the link opened, in ms. 0 where the adapter cannot tell. */
    val heldUpMs: Long get() = 0
}

interface PacketLink {
    /** Optional protocol diagnostics, separate from the byte-exact wire log. */
    fun note(message: String) {}
    val maxPacket: Int
    suspend fun write(bytes: ByteArray)

    /** Null means silence. EOF (including Android 17 read returning -1) throws LinkClosedException. */
    suspend fun read(timeoutMs: Int): ByteArray?
    suspend fun pause(ms: Int)
}

interface GattLink {
    suspend fun writeCharacteristic(serviceUuid: String, charUuid: String, value: ByteArray, withResponse: Boolean)
    suspend fun readCharacteristic(serviceUuid: String, charUuid: String): ByteArray
    suspend fun awaitNotification(serviceUuid: String, charUuid: String, timeoutMs: Int): ByteArray?
    suspend fun pause(ms: Int)
}

sealed interface DeviceLink {
    data class UsbHid(val link: ReportLink) : DeviceLink
    data class BtRfcomm(val link: PacketLink) : DeviceLink
    data class BleGatt(val link: GattLink) : DeviceLink
}
