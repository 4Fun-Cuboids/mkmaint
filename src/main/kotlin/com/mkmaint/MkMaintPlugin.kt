package com.mkmaint

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.function.Consumer
import java.util.function.Supplier

private val MINI_MESSAGE = MiniMessage.miniMessage()
private val DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM HH:mm")
private val CLOCK_FORMAT = DateTimeFormatter.ofPattern("H:mm")
private val WINDOW_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
private val DATE_PATTERN = Regex("""(\d{1,2})\.(\d{1,2})\s+(\d{1,2}:\d{2})""")
private val DELAY_PATTERN = Regex("""(?:(\d{1,3})h)?(?:(\d{1,4})m)?""")

const val COUNTDOWN_SECONDS = 15 * 60
const val SOFT_EMPTY_SECONDS = 15 * 60L
val ANNOUNCE_AT_SECONDS = listOf(900, 600, 300, 180, 120, 60, 30, 10, 5, 4, 3, 2, 1)

/** Hours in which a soft restart may run; wraps past midnight when [start] is after [end]. */
data class RestartWindow(val start: LocalTime, val end: LocalTime) {
    operator fun contains(time: LocalTime): Boolean = when {
        start == end -> true
        start < end -> time >= start && time < end
        else -> time >= start || time < end
    }

    override fun toString(): String = "${start.format(WINDOW_FORMAT)}–${end.format(WINDOW_FORMAT)}"

    companion object {
        val DEFAULT = RestartWindow(LocalTime.of(2, 0), LocalTime.of(6, 0))
    }
}

/**
 * Accepts a date with time (`24.12 04:00`), a clock time (`04:00`) or a delay (`30m`, `2h`, `1h30m`).
 * Dates and clock times mean their next occurrence.
 */
internal fun parseRestartTime(input: String, now: ZonedDateTime): ZonedDateTime? {
    val text = input.trim().lowercase()
    DATE_PATTERN.matchEntire(text)?.let { match ->
        val (day, month, clock) = match.destructured
        val time = parseClock(clock) ?: return null
        val monthDay = try {
            MonthDay.of(month.toInt(), day.toInt())
        } catch (_: DateTimeException) {
            return null
        }
        val thisYear = LocalDateTime.of(monthDay.atYear(now.year), time).atZone(now.zone)
        return if (thisYear.isAfter(now)) thisYear else thisYear.plusYears(1)
    }
    if (':' in text) {
        val time = parseClock(text) ?: return null
        val today = now.with(time).withSecond(0).withNano(0)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }
    val match = DELAY_PATTERN.matchEntire(text) ?: return null
    val (hours, minutes) = match.destructured
    if (hours.isEmpty() && minutes.isEmpty()) return null
    val delay = Duration.ofHours(hours.toLongOrNull() ?: 0).plusMinutes(minutes.toLongOrNull() ?: 0)
    return now.plus(delay)
}

/** Splits `<time> [reason]`, where the time may itself be two words (`24.12 04:00`). */
internal fun parseForceArgs(input: String, now: ZonedDateTime): Pair<ZonedDateTime, String?>? {
    val words = input.trim().split(Regex("""\s+"""))
    for (timeWords in listOf(2, 1)) {
        if (words.size < timeWords) continue
        val at = parseRestartTime(words.take(timeWords).joinToString(" "), now) ?: continue
        return at to words.drop(timeWords).joinToString(" ").ifBlank { null }
    }
    return null
}

internal fun parseClock(text: String): LocalTime? = try {
    LocalTime.parse(text.trim(), CLOCK_FORMAT)
} catch (_: DateTimeParseException) {
    null
}

internal fun formatRemaining(seconds: Int): String =
    if (seconds >= 60) "${seconds / 60} min" else "$seconds s"

class MkMaintPlugin : JavaPlugin() {

    private lateinit var messages: YamlConfiguration
    private var softWindow = RestartWindow.DEFAULT

    /** Forced restart: runs at this time whatever happens, after a chat countdown. */
    private var forcedAt: ZonedDateTime? = null
    private var forcedReason: String? = null
    /** Countdown thresholds not announced yet for the forced restart, largest first. */
    private var pendingAnnouncements = ArrayDeque<Int>()

    /** Soft restart: runs inside [softWindow] once the server has been empty there for [SOFT_EMPTY_SECONDS]. */
    private var softPending = false
    private var softReason: String? = null
    private var emptySince: ZonedDateTime? = null

    private var tickTask: BukkitTask? = null

    /** Read by other plugins from any thread, so it is replaced whole on every change. */
    @Volatile
    private var publicState: Map<String, Any?> = emptyMap()

    override fun onEnable() {
        loadSettings()
        loadMessages()
        // Lets other plugins (e.g. MkBridge) show the restart state: "state" is scheduled, countdown, soft or
        // restarting; "time" is the planned time or the countdown end (Instant); "window" is the soft restart hours;
        // "reason" is the optional reason. Empty when nothing is planned.
        server.servicesManager.register(Supplier::class.java, Supplier { publicState }, this, ServicePriority.Normal)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            registerCommands(event.registrar())
        }
    }

    private fun loadSettings() {
        saveDefaultConfig()
        val start = parseClock(config.getString("soft-restart.window-start") ?: "")
        val end = parseClock(config.getString("soft-restart.window-end") ?: "")
        if (start == null || end == null) {
            logger.warning("Nieprawidłowe soft-restart.window-start/window-end (oczekiwano HH:mm), używam $softWindow.")
            return
        }
        softWindow = RestartWindow(start, end)
    }

    private fun loadMessages() {
        val file = File(dataFolder, "messages.yml")
        if (!file.exists()) {
            saveResource("messages.yml", false)
        }
        messages = YamlConfiguration.loadConfiguration(file)
        try {
            getResource("messages.yml")?.use { stream ->
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    messages.setDefaults(YamlConfiguration.loadConfiguration(reader))
                }
            }
        } catch (e: IOException) {
            logger.warning("Nie udało się wczytać domyślnego messages.yml: ${e.message}")
        }
    }

    private fun registerCommands(registrar: Commands) {
        registrar.register(
            Commands.literal("mkmaint")
                .requires { it.sender.hasPermission("mkmaint.admin") }
                .executes(::handleHelp)
                .then(Commands.literal("help").executes(::handleHelp))
                .then(
                    Commands.literal("force").then(
                        Commands.argument("time_reason", StringArgumentType.greedyString())
                            .suggests { _, builder ->
                                listOf("04:00", "30m", "1h").filter { it.startsWith(builder.remaining) }.forEach(builder::suggest)
                                builder.buildFuture()
                            }
                            .executes(::handleForce)
                    )
                )
                .then(
                    Commands.literal("soft")
                        .executes { handleSoft(it, null) }
                        .then(
                            Commands.argument("reason", StringArgumentType.greedyString())
                                .executes { handleSoft(it, StringArgumentType.getString(it, "reason")) }
                        )
                )
                .then(Commands.literal("cancel").executes(::handleCancel))
                .then(Commands.literal("status").executes(::handleStatus))
                .build(),
            "Zaplanuj restart serwera",
            emptyList()
        )
    }

    private fun handleForce(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        val now = ZonedDateTime.now()
        val parsed = parseForceArgs(StringArgumentType.getString(context, "time_reason"), now)
        if (parsed == null) {
            sendMessage(sender, "invalid-time")
            return Command.SINGLE_SUCCESS
        }
        val (at, reason) = parsed
        forcedAt = at
        forcedReason = reason
        val secondsLeft = Duration.between(now, at).seconds
        // Skip thresholds already passed, so a restart planned 5 minutes ahead does not announce "15 min".
        pendingAnnouncements = ArrayDeque(ANNOUNCE_AT_SECONDS.filter { it <= secondsLeft })
        startTicking()
        sendMessage(sender, "forced-scheduled", "time" to at.format(DATE_TIME_FORMAT), "reason" to reason)
        return Command.SINGLE_SUCCESS
    }

    private fun handleSoft(context: CommandContext<CommandSourceStack>, reason: String?): Int {
        softPending = true
        softReason = reason
        emptySince = null
        startTicking()
        sendMessage(context.source.sender, "soft-scheduled", "window" to softWindow.toString(), "reason" to reason)
        return Command.SINGLE_SUCCESS
    }

    private fun handleCancel(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        if (forcedAt == null && !softPending) {
            sendMessage(sender, "nothing-scheduled")
            return Command.SINGLE_SUCCESS
        }
        val forced = forcedAt
        val countdownRunning = forced != null && Duration.between(ZonedDateTime.now(), forced).seconds <= COUNTDOWN_SECONDS
        stopAll()
        if (countdownRunning) {
            announce(renderMessage("cancelled"))
        } else {
            sendMessage(sender, "cancelled")
        }
        return Command.SINGLE_SUCCESS
    }

    private fun handleStatus(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        val now = ZonedDateTime.now()
        val forced = forcedAt
        if (forced == null && !softPending) {
            sendMessage(sender, "nothing-scheduled")
        }
        if (forced != null) {
            val secondsLeft = Duration.between(now, forced).seconds.toInt()
            if (secondsLeft <= COUNTDOWN_SECONDS) {
                sendMessage(
                    sender,
                    "status-forced-countdown",
                    "time" to formatRemaining(secondsLeft.coerceAtLeast(0)),
                    "reason" to forcedReason,
                )
            } else {
                sendMessage(sender, "status-forced", "time" to forced.format(DATE_TIME_FORMAT), "reason" to forcedReason)
            }
        }
        if (softPending) {
            val since = emptySince
            if (since != null) {
                val secondsLeft = SOFT_EMPTY_SECONDS - Duration.between(since, now).seconds
                sendMessage(
                    sender,
                    "status-soft-countdown",
                    "time" to formatRemaining(secondsLeft.toInt().coerceAtLeast(0)),
                    "reason" to softReason,
                )
            } else {
                sendMessage(sender, "status-soft", "window" to softWindow.toString(), "reason" to softReason)
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun handleHelp(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        for (key in listOf("help-header", "help-divider", "help-force", "help-soft", "help-cancel", "help-status", "help-footer")) {
            sendMessage(sender, key, "version" to pluginMeta.version, "window" to softWindow.toString())
        }
        return Command.SINGLE_SUCCESS
    }

    private fun startTicking() {
        publishState()
        if (tickTask == null) {
            tickTask = server.scheduler.runTaskTimer(this, Runnable { tick() }, 20L, 20L)
        }
    }

    private fun tick() {
        val now = ZonedDateTime.now()

        val forced = forcedAt
        if (forced != null) {
            val secondsLeft = Duration.between(now, forced).seconds
            if (secondsLeft <= 0) {
                restart()
                return
            }
            // A late tick can skip past several thresholds; announce only the latest one.
            var due: Int? = null
            while (pendingAnnouncements.isNotEmpty() && pendingAnnouncements.first() >= secondsLeft) {
                due = pendingAnnouncements.removeFirst()
            }
            if (due != null) {
                announce(renderMessage("countdown", "time" to formatRemaining(due), "reason" to forcedReason))
            }
        }

        if (softPending) {
            if (server.onlinePlayers.isNotEmpty() || now.toLocalTime() !in softWindow) {
                emptySince = null
            } else {
                val since = emptySince ?: now.also { emptySince = it }
                if (Duration.between(since, now).seconds >= SOFT_EMPTY_SECONDS) {
                    restart()
                    return
                }
            }
        }

        publishState()
    }

    private fun restart() {
        val reason = if (softPending && emptySince != null) softReason else forcedReason
        stopAll()
        publicState = mapOf("state" to "restarting", "reason" to reason)
        announce(renderMessage("restarting", "reason" to reason))
        server.dispatchCommand(server.consoleSender, "restart")
    }

    private fun stopAll() {
        tickTask?.cancel()
        tickTask = null
        forcedAt = null
        forcedReason = null
        pendingAnnouncements = ArrayDeque()
        softPending = false
        softReason = null
        emptySince = null
        publishState()
    }

    /**
     * Sends a line to everyone through dChat, which also passes it on to the Discord chat (via MkBridge).
     * Without dChat it is a plain broadcast.
     */
    private fun announce(line: Component) {
        @Suppress("UNCHECKED_CAST")
        val dchat = server.servicesManager.getRegistrations(Consumer::class.java)
            .firstOrNull { it.plugin.name.equals("dChat", ignoreCase = true) }
            ?.provider as? Consumer<Any>
        if (dchat != null) {
            dchat.accept(line)
        } else {
            server.broadcast(line)
        }
    }

    /** Shows whichever restart comes first: a running soft countdown, then the forced restart, then the soft wait. */
    private fun publishState() {
        val now = ZonedDateTime.now()
        val forced = forcedAt
        val since = emptySince
        publicState = when {
            softPending && since != null -> mapOf(
                "state" to "countdown",
                "time" to since.plusSeconds(SOFT_EMPTY_SECONDS).toInstant(),
                "reason" to softReason,
            )
            forced != null && Duration.between(now, forced).seconds <= COUNTDOWN_SECONDS ->
                mapOf("state" to "countdown", "time" to forced.toInstant(), "reason" to forcedReason)
            forced != null -> mapOf("state" to "scheduled", "time" to forced.toInstant(), "reason" to forcedReason)
            softPending -> mapOf("state" to "soft", "window" to softWindow.toString(), "reason" to softReason)
            else -> emptyMap()
        }
    }

    /** A `reason` placeholder renders through the `reason` template, or as nothing when there is no reason. */
    internal fun renderMessage(key: String, vararg placeholders: Pair<String, String?>): Component {
        val template = messages.getString(key) ?: key
        val prefix = messages.getString("prefix") ?: ""
        val resolvers = TagResolver.builder().resolver(Placeholder.parsed("prefix", prefix))
        var reason: Component = Component.empty()
        for ((name, value) in placeholders) {
            if (name == "reason") {
                if (value != null) reason = renderMessage("reason", "text" to value)
            } else {
                resolvers.resolver(Placeholder.unparsed(name, value ?: ""))
            }
        }
        resolvers.resolver(Placeholder.component("reason", reason))
        return MINI_MESSAGE.deserialize(template, resolvers.build())
    }

    private fun sendMessage(sender: CommandSender, key: String, vararg placeholders: Pair<String, String?>) {
        sender.sendMessage(renderMessage(key, *placeholders))
    }
}
