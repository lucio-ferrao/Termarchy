package com.mrndtvndv.term.workspace

/** POSIX single-quote quoting. */
fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

// sshd runs exec commands through the user's login shell, which may be fish, so wrap everything in sh.
// That shell skips login setup, so Homebrew and similar dirs can be missing from PATH. Append the PATH
// a login shell would have, so tools resolve the same way they do in a terminal, and last ~/.local/bin, where
// herdr is often installed but which some login shells only add when interactive.
private fun loginScript(script: String): String = "sh -c " + shellQuote(
    "PATH=\"\$PATH:\$(\"\${SHELL:-/bin/sh}\" -l -c 'printenv PATH' 2>/dev/null):\$HOME/.local/bin\"; export PATH; $script",
)

/** A plain login shell in the tab's directory. Ends with the SSH connection, as it always has. */
fun plainShellCommand(tab: Tab.Terminal): String =
    loginScript("cd ${shellQuote(tab.cwd)} 2>/dev/null; exec \"\${SHELL:-/bin/sh}\" -l")

/**
 * Direct attach to a herdr terminal over a PTY. The attach client finds its socket from HERDR_SOCKET_PATH, so
 * exporting the control socket points both clients at the same server. Never takes over another client: an
 * occupied terminal fails the attach, and the tab reports that it ended.
 */
fun herdrAttachCommand(terminalId: String, controlSocketPath: String): String = loginScript(
    "HERDR_SOCKET_PATH=${shellQuote(controlSocketPath)}; export HERDR_SOCKET_PATH; " +
        "exec herdr terminal attach ${shellQuote(terminalId)}",
)

/**
 * Attaches to the skiff session [name] on the server, creating it if needed. Closing the tab only detaches. The zmx
 * client reports the session's size, so that the terminal lays the session out at it while another client leads it.
 */
fun skiffOpenCommand(name: String): String = loginScript("exec env ZMX_REPORT_SIZE=1 skiff open ${shellQuote(name)}")

/**
 * Attaches a tile of the display of Viewarchy to the skiff session [name], reporting the session's size so that the tile
 * lays it out at it. With [lead] (the session has just come to the display) the tile takes the lead at once, and the
 * session its size; otherwise only by being written in.
 */
fun skiffDisplayCommand(name: String, lead: Boolean): String =
    loginScript("exec env ZMX_REPORT_SIZE=1 ${if (lead) "ZMX_LEAD=1 " else ""}skiff open ${shellQuote(name)}")

/** A skiff command, for its exit status and output. */
fun skiffCommand(vararg args: String): String =
    loginScript("exec skiff " + args.joinToString(" ") { shellQuote(it) })

/**
 * Herdr's normal full UI on the persistent session, on the configured control socket. Unlike [herdrAttachCommand],
 * it launches the normal frontend rather than attaching a single pane or requesting takeover.
 */
fun herdrFullUiCommand(controlSocketPath: String): String = loginScript(
    "HERDR_SOCKET_PATH=${shellQuote(controlSocketPath)}; export HERDR_SOCKET_PATH; exec herdr",
)

/**
 * O comando do servidor RDP do "Ecrã do PC" ([com.mrndtvndv.term.domain.ServerConfig.remoteDesktopCommand]) com
 * [action] (`start` ou `stop`), com o PATH de um shell de login: é muitas vezes um script em ~/.local/bin.
 */
fun remoteDesktopCommand(command: String, action: String): String = loginScript("$command ${shellQuote(action)}")
