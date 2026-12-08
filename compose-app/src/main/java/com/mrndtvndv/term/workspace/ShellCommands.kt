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
 * Attaches a tile of the display of Viewarchy to the skiff session [name]: it takes the lead at once, so that the session
 * takes the tile's size, and reports the size when another client takes the lead from it.
 */
fun skiffDisplayCommand(name: String): String =
    loginScript("exec env ZMX_REPORT_SIZE=1 ZMX_LEAD=1 skiff open ${shellQuote(name)}")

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
