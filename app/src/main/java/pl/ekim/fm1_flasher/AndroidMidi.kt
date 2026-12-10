package pl.ekim.fm1_flasher

import android.hardware.usb.UsbDevice
import android.media.midi.*
import android.os.Handler
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class UsbMidi(val info: MidiDeviceInfo, val usb: UsbDevice, val generation: Long = 0) {
    val endpoint
        get() = Endpoint(info.id, usb.deviceName, generation)

    val label
        get() =
            "${info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: usb.productName ?: "USB MIDI"}\n" +
                "${usb.deviceName} · %04X:%04X · MIDI #%d"
                    .format(usb.vendorId, usb.productId, info.id)
}

class AndroidMidi(private val manager: MidiManager?, private val main: Handler) {
    private val generations = mutableMapOf<Int, Long>()
    private val paths = mutableMapOf<Int, String>()
    private var sequence = 0L
    private val retired = mutableSetOf<Int>()

    @Synchronized
    fun added(id: Int) {
        retired.remove(id)
    }

    @Synchronized
    fun removed(id: Int) {
        generations.remove(id)
        retired.add(id)
    }

    @Synchronized
    fun removedPath(path: String) {
        paths.filterValues { it == path }.keys.toList().forEach { removed(it) }
    }

    @Synchronized
    fun devices(): List<UsbMidi> {
        val manager = manager ?: return emptyList()
        val infos = manager.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM)
        return infos
            .filter {
                it.id !in retired &&
                    it.type == MidiDeviceInfo.TYPE_USB &&
                    it.inputPortCount > 0 &&
                    it.outputPortCount > 0
            }
            .mapNotNull { info ->
                info.properties
                    .getParcelable(MidiDeviceInfo.PROPERTY_USB_DEVICE, UsbDevice::class.java)
                    ?.let {
                        UsbMidi(info, it, generations.getOrPut(info.id) { ++sequence }).also {
                            paths[info.id] = it.usb.deviceName
                        }
                    }
            }
            .sortedBy { it.usb.deviceName }
    }

    fun open(target: UsbMidi): MidiConnection {
        MidiSessionGuard.acquire()
        try {
            val connection = openUnlocked(target)
            return object : MidiConnection by connection {
                private var closed = false

                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        connection.close()
                    } finally {
                        MidiSessionGuard.release()
                    }
                }
            }
        } catch (failure: Exception) {
            MidiSessionGuard.release()
            throw failure
        }
    }

    private fun openUnlocked(target: UsbMidi): MidiConnection {
        val manager = manager ?: failed(msg("midi_unavailable"))
        check(devices().any { it.endpoint == target.endpoint }) { failed(msg("usb_port_gone")) }
        check(devices().count { it.usb.deviceName == target.usb.deviceName } == 1) {
            failed(msg("fleet_ports_ambiguous"))
        }
        val ready = CountDownLatch(1)
        val lock = Any()
        var opened: MidiDevice? = null
        var expired = false
        manager.openDevice(
            target.info,
            { device ->
                synchronized(lock) {
                    if (expired) device?.close()
                    else {
                        opened = device
                        ready.countDown()
                    }
                }
            },
            main,
        )
        try {
            check(ready.await(8, TimeUnit.SECONDS)) { failed(msg("midi_open_timeout")) }
        } catch (failure: Exception) {
            synchronized(lock) {
                expired = true
                opened?.close()
            }
            throw failure
        }
        check(devices().any { it.endpoint == target.endpoint }) {
            synchronized(lock) { opened?.close() }
            failed(msg("usb_port_gone"))
        }
        val device = synchronized(lock) { opened } ?: failed(msg("midi_busy"))
        try {
            val inputs = target.info.ports.filter { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT }
            val outputs =
                target.info.ports.filter { it.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT }
            val (inputIndex, outputIndex) =
                if (inputs.size == 1 && outputs.size == 1)
                    inputs.first().portNumber to outputs.first().portNumber
                else identifyRoute(device, inputs, outputs)
            val input = device.openInputPort(inputIndex) ?: failed(msg("midi_write_busy"))
            try {
                val output = device.openOutputPort(outputIndex) ?: failed(msg("midi_read_busy"))
                try {
                    return Link(target.endpoint, device, input, output)
                } catch (failure: Exception) {
                    output.close()
                    throw failure
                }
            } catch (failure: Exception) {
                input.close()
                throw failure
            }
        } catch (failure: Exception) {
            device.close()
            throw failure
        }
    }

    // Some firmware exposes an editor port alongside the update port. Probe with a read-only
    // identity query.
    private fun identifyRoute(
        device: MidiDevice,
        inputs: List<MidiDeviceInfo.PortInfo>,
        outputs: List<MidiDeviceInfo.PortInfo>,
    ): Pair<Int, Int> {
        require(inputs.size in 1..8 && outputs.size in 1..8) { "Unsupported number of MIDI ports" }
        val routes = mutableSetOf<Pair<Int, Int>>()
        val smk37 = java.util.concurrent.atomic.AtomicReference<FirmwareIdentity?>()
        for (input in inputs) {
            val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
            val opened = mutableListOf<MidiOutputPort>()
            try {
                for (out in outputs) {
                    val port = device.openOutputPort(out.portNumber) ?: error("MIDI output is busy")
                    opened += port
                    val packets = SysExAssembler {
                        val id = Protocol.identity(it)
                        if (id?.baseModel == "FM-1") seen.add(out.portNumber)
                        else if (id != null && Smk37Models.isSmk37(id)) smk37.set(id)
                    }
                    port.connect(
                        object : MidiReceiver() {
                            override fun onSend(
                                data: ByteArray,
                                offset: Int,
                                count: Int,
                                timestamp: Long,
                            ) = packets.accept(data, offset, count)
                        }
                    )
                }
                (device.openInputPort(input.portNumber) ?: error("MIDI input is busy")).use { port
                    ->
                    port.send(Protocol.identityQuery, 0, Protocol.identityQuery.size)
                    Thread.sleep(700)
                }
            } finally {
                opened.forEach { it.close() }
            }
            seen.minOrNull()?.let { routes += input.portNumber to it }
        }
        return routes.singleOrNull() ?: smk37.get()?.let {
            error("This is an SMK-37 ($it). For now jukebox reads SMK-37s in download mode only.")
        } ?: error("Could not identify one FM-1 command port.")
    }

    private inner class Link(
        override val endpoint: Endpoint,
        private val device: MidiDevice,
        private val input: MidiInputPort,
        private val output: MidiOutputPort,
    ) : MidiConnection {
        private val queue = LinkedBlockingQueue<ByteArray>(128)
        private val failure = AtomicReference<Exception?>()
        @Volatile private var closed = false
        @Volatile private var disconnected = false
        private val callback =
            object : MidiManager.DeviceCallback() {
                override fun onDeviceRemoved(info: MidiDeviceInfo) {
                    if (info.id == endpoint.id) disconnected = true
                }
            }
        private val assembler = SysExAssembler {
            check(queue.offer(it)) { failed(msg("midi_buffer_full")) }
        }
        private val receiver =
            object : MidiReceiver() {
                override fun onSend(data: ByteArray, offset: Int, count: Int, timestamp: Long) {
                    try {
                        assembler.accept(data, offset, count)
                    } catch (problem: Exception) {
                        failure.compareAndSet(null, problem)
                    }
                }
            }

        init {
            manager?.registerDeviceCallback(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM,
                { command -> main.post(command) },
                callback,
            )
            try {
                check(devices().any { it.endpoint == endpoint }) {
                    failed(msg("midi_disconnected"))
                }
                output.connect(receiver)
            } catch (failure: Exception) {
                manager?.unregisterDeviceCallback(callback)
                throw failure
            }
        }

        override fun send(bytes: ByteArray) {
            checkAlive()
            input.send(bytes, 0, bytes.size)
        }

        override fun receive(timeoutMs: Long): ByteArray? {
            val deadline = System.nanoTime() / 1_000_000 + timeoutMs
            while (true) {
                checkAlive()
                val remaining = deadline - System.nanoTime() / 1_000_000
                if (remaining <= 0) return null
                queue.poll(remaining.coerceAtMost(200), TimeUnit.MILLISECONDS)?.let {
                    return it
                }
            }
        }

        private fun checkAlive() {
            failure.get()?.let { throw IOException(it.message, it) }
            if (closed || disconnected) failed(msg("midi_disconnected"))
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { manager?.unregisterDeviceCallback(callback) }
            runCatching { output.disconnect(receiver) }
            runCatching { output.close() }
            runCatching { input.close() }
            runCatching { device.close() }
        }
    }
}
