package com.mrndtvndv.term.rdp

import com.mrndtvndv.term.domain.ForwardDirection
import com.mrndtvndv.term.domain.PortForward
import com.mrndtvndv.term.server.PortForwards
import com.mrndtvndv.term.server.ServerCoordinatorAccess
import com.mrndtvndv.term.workspace.remoteDesktopCommand
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * O "Ecrã do PC" de cada servidor, enquanto alguma janela o mostra. Abrir pela primeira vez liga; [close] desliga e
 * esquece-o. Vive no processo, para que a janela possa ser recriada (rodar, mudar de ecrã) sem voltar a ligar.
 */
class RemoteDesktops(private val servers: ServerCoordinatorAccess, filesDir: File) {
    private val configDir = File(filesDir, "freerdp")
    private val desktops = ConcurrentHashMap<String, RemoteDesktop>()

    /** O ecrã do servidor [serverId], a ligar se ainda não existe. */
    fun open(serverId: String): RemoteDesktop = desktops.computeIfAbsent(serverId) {
        RemoteDesktop(serverId, servers, configDir).also { it.connect() }
    }

    /** O ecrã do servidor [serverId], se está aberto. */
    fun get(serverId: String): RemoteDesktop? = desktops[serverId]

    /** Desliga e esquece o ecrã do servidor [serverId]. */
    fun close(serverId: String) {
        desktops.remove(serverId)?.close()
    }
}

/**
 * O ambiente de trabalho de um servidor por RDP, pela ligação SSH que já existe:
 *  1. corre `<comando> start` num canal exec, que liga o servidor RDP e escreve uma linha JSON (host, porta, conta,
 *     palavra-passe e SHA-256 do certificado);
 *  2. abre um encaminhamento local, numa porta livre do telemóvel, para o host e a porta do JSON;
 *  3. liga o cliente RDP a essa porta, aceitando só o certificado com aquela impressão digital.
 * [close] desfaz tudo e corre `<comando> stop`. [retry] volta a tentar depois de um erro.
 */
class RemoteDesktop internal constructor(
    val serverId: String,
    private val servers: ServerCoordinatorAccess,
    private val configDir: File,
) {
    sealed interface State {
        /** A ligar; [step] diz em que passo. */
        data class Connecting(val step: String) : State
        data class Connected(val rdp: RdpConnection) : State
        data class Failed(val message: String) : State

        /** Fechado por [close]: a janela fecha também. */
        data object Closed : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Connecting("Starting"))
    val state: StateFlow<State> = _state.asStateFlow()

    /** O que esta tentativa abriu, para ser fechado. */
    private class Attempt(var forwards: PortForwards? = null, var localPort: Int = 0, var rdp: RdpConnection? = null)

    private var attempt: Attempt? = null
    private var job: Job? = null
    private var command: String? = null

    @Suppress("TooGenericExceptionCaught")
    internal fun connect() {
        val current = Attempt()
        synchronized(this) { attempt = current }
        job = scope.launch {
            try {
                run(current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // o SSH, o encaminhamento ou o RDP: qualquer falha fica no ecrã, nunca derruba a app
                fail(current, e.message ?: "The PC's screen could not be opened")
            }
        }
    }

    /** Depois de um erro: desfaz o que ficou aberto e liga de novo. */
    fun retry() {
        if (_state.value !is State.Failed) return
        _state.value = State.Connecting("Starting")
        connect()
    }

    /** Desliga o RDP e o encaminhamento, e desliga o servidor RDP com `<comando> stop`. */
    fun close() {
        _state.value = State.Closed
        job?.cancel()
        val last = synchronized(this) { attempt.also { attempt = null } }
        last?.let(::release)
        val server = servers.getServer(serverId)
        val ssh = server?.sshSession ?: return
        val stop = remoteDesktopCommand(command ?: server.config.remoteDesktopCommand, "stop")
        // o encerramento não espera por ninguém; se falhar, o servidor RDP desliga-se sozinho sem ligações
        CoroutineScope(Dispatchers.IO).launch { runCatching { ssh.execCommand(stop) } }
    }

    @Suppress("ThrowsCount")
    private suspend fun run(current: Attempt) {
        val server = servers.getServer(serverId)
            ?: throw RemoteDesktopException("The server is not connected. Open it in the main window first.")
        val ssh = server.sshSession ?: throw RemoteDesktopException("The PC's screen needs an SSH server")
        val forwards = server.portForwards ?: throw RemoteDesktopException("The PC's screen needs an SSH server")
        val configured = server.config.remoteDesktopCommand
        command = configured

        // o start pede primeiro uma aprovação no telemóvel (até 60 s) e só depois liga o servidor RDP
        step(current, "À espera da aprovação no telemóvel…")
        val output = try {
            ssh.execCommand(remoteDesktopCommand(configured, "start"))
        } catch (e: IllegalStateException) {
            // a saída de erro, ou o JSON {"erro": …} quando não há
            throw RemoteDesktopException(errorOf(e.message.orEmpty()) ?: e.message ?: "$configured start failed", e)
        }
        val offer = parseOffer(output, configured)

        step(current, "Opening the tunnel")
        val opened = forwards.open(PortForward(ForwardDirection.LOCAL, LOOPBACK, 0, offer.host, offer.port))
        current.forwards = forwards
        current.localPort = opened.port

        step(current, "Connecting")
        val rdp = RdpConnection(configDir.apply { mkdirs() }.absolutePath)
        current.rdp = rdp
        // o tamanho pedido antes de o servidor dizer o seu: o KRdp manda o do ecrã que partilha
        val target = RdpTarget(LOOPBACK, opened.port, offer.user, offer.password, offer.sha256)
        rdp.start(target, DEFAULT_WIDTH, DEFAULT_HEIGHT)
        val reached = rdp.state.first { it != RdpConnection.State.Connecting }
        if (reached is RdpConnection.State.Ended) {
            throw RemoteDesktopException(reached.reason ?: "The RDP connection ended")
        }
        if (isCurrent(current)) _state.value = State.Connected(rdp)
        val ended = rdp.state.first { it is RdpConnection.State.Ended } as RdpConnection.State.Ended
        throw RemoteDesktopException(ended.reason ?: "The PC ended the RDP connection")
    }

    private fun step(current: Attempt, text: String) {
        if (isCurrent(current)) _state.value = State.Connecting(text)
    }

    private fun isCurrent(current: Attempt) = synchronized(this) { attempt === current }

    private suspend fun fail(current: Attempt, message: String) {
        if (!isCurrent(current)) return
        withContext(NonCancellable) { release(current) }
        if (isCurrent(current)) _state.value = State.Failed(message)
    }

    /** Fecha o RDP e o encaminhamento desta tentativa. */
    private fun release(current: Attempt) {
        current.rdp?.stop()
        current.rdp = null
        current.forwards?.cancel(ForwardDirection.LOCAL, current.localPort)
        current.forwards = null
    }

    private class RemoteDesktopException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** A linha JSON de `<comando> start`. */
    @Serializable
    private data class Offer(
        val host: String,
        val port: Int,
        val user: String,
        val password: String,
        val sha256: String,
    )

    @Suppress("ThrowsCount")
    private fun parseOffer(output: String, configured: String): Offer {
        val line = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?: throw RemoteDesktopException("$configured start wrote no JSON line")
        val json = runCatching { JSON.parseToJsonElement(line).jsonObject }.getOrNull()
            ?: throw RemoteDesktopException("$configured start wrote something other than JSON")
        errorOf(json)?.let { throw RemoteDesktopException(it) }
        val offer = runCatching { JSON.decodeFromJsonElement<Offer>(json) }.getOrNull()
            ?: throw RemoteDesktopException("$configured start left out host, port, user, password or sha256")
        val sha256 = offer.sha256.replace(":", "").lowercase()
        if (!SHA256_HEX.matches(sha256)) throw RemoteDesktopException("$configured start gave no valid SHA-256")
        if (offer.port !in 1..MAX_PORT) throw RemoteDesktopException("$configured start gave no valid port")
        return offer.copy(sha256 = sha256)
    }

    /** O "erro" de um JSON de `<comando>`, se o texto é um. */
    private fun errorOf(text: String): String? =
        runCatching { JSON.parseToJsonElement(text.trim()).jsonObject }.getOrNull()?.let(::errorOf)

    private fun errorOf(json: JsonObject): String? = json["erro"]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_WIDTH = 1920
        const val DEFAULT_HEIGHT = 1080
        const val MAX_PORT = 65535
        val SHA256_HEX = Regex("[0-9a-f]{64}")
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
