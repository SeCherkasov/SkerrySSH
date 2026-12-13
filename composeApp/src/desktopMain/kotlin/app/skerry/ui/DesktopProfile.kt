package app.skerry.ui

import app.skerry.shared.io.PrivateConfig
import app.skerry.ui.terminal.DEFAULT_TERMINAL_FONT_SIZE
import app.skerry.ui.terminal.DEFAULT_TERMINAL_SCROLLBACK
import app.skerry.ui.terminal.TERMINAL_FONT_SIZE_RANGE
import app.skerry.ui.terminal.TERMINAL_SCROLLBACK_OPTIONS
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Skerry config directory. Defaults to `~/.config/skerry`; honors XDG_CONFIG_HOME. Created with
 * mode 0700 (and upgraded if an old install left 0755), so UI prefs and config files inside are
 * not accessible to other local users regardless of their permissions. Internal: shared by the
 * app root and per-feature caches that live in the config dir (see `AiModelCache`).
 */
internal fun configDir(): Path {
    val xdg = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
    val base = xdg?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"), ".config")
    return base.resolve("skerry").also { PrivateConfig.ensureDir(it) }
}

/**
 * Skerry data directory (not config): large artifacts such as downloaded local-AI GGUF models.
 * Defaults to `~/.local/share/skerry`; honors XDG_DATA_HOME. Models are public weights, so 0600
 * hardening is not required.
 */
internal fun dataDir(): Path {
    val xdg = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
    val base = xdg?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"), ".local", "share")
    return base.resolve("skerry").also { Files.createDirectories(it) }
}

/**
 * Stable device identifier for vault records (provenance + sync LWW). Generated once and
 * persisted to `device_id` so it survives restarts.
 */
internal fun deviceId(dir: Path): String {
    val file = dir.resolve("device_id")
    if (Files.exists(file)) return Files.readString(file).trim()
    Files.createDirectories(dir)
    val id = UUID.randomUUID().toString()
    Files.writeString(file, id)
    return id
}

// Reads UI prefs with range/option validation, falling back to the default on an invalid value
// (I/O and unreadable-file defaults live in FilePrefs).

/** Settings → Terminal → typing ssh on a jump host; off unless this device turned it on. */
internal const val JUMP_SHELL_PREF = "experimental_jump_shell"
internal const val TRUSTED_DEVICE_PREF = "experimental_trusted_device"
internal const val SECURITY_KEYS_PREF = "experimental_security_keys"

/** Terminal font size, px: falls back to default outside [TERMINAL_FONT_SIZE_RANGE]. */
internal fun readTerminalFontSize(prefs: FilePrefs): Int =
    prefs.int("terminal_font_size", DEFAULT_TERMINAL_FONT_SIZE)
        .takeIf { it in TERMINAL_FONT_SIZE_RANGE } ?: DEFAULT_TERMINAL_FONT_SIZE

/** Scrollback depth for a new session: falls back to default (10,000) outside [TERMINAL_SCROLLBACK_OPTIONS]. */
internal fun readTerminalScrollback(prefs: FilePrefs): Int =
    prefs.int("terminal_scrollback", DEFAULT_TERMINAL_SCROLLBACK)
        .takeIf { it in TERMINAL_SCROLLBACK_OPTIONS } ?: DEFAULT_TERMINAL_SCROLLBACK
