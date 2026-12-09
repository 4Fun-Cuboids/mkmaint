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
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.function.Supplier

private val MINI_MESSAGE = MiniMessage.miniMessage()
private val TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM HH:mm")
private val DELAY_PATTERN = Regex("""(?:(\d{1,3})h)?(?:(\d{1,4})m)?""")

const val COUNTDOWN_SECONDS = 15 * 60
val ANNOUNCE_AT_SECONDS = setOf(900, 600, 300, 180, 120, 60, 30, 10, 5, 4, 3, 2, 1)

/** Accepts a clock time (`04:00`, next occurrence) or a delay (`30m`, `2h`, `1h30m`). */
internal fun parseRestartTime(input: String, now: ZonedDateTime): ZonedDateTime? {
    val text = input.trim().lowercase()
    if (':' in text) {
        val time = try {
            LocalTime.parse(text, DateTimeFormatter.ofPattern("H:mm"))
        } catch (_: DateTimeParseException) {
            return null
        }
        val today = now.with(time).withSecond(0).withNano(0)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }
    val match = DELAY_PATTERN.matchEntire(text) ?: return null
    val (hours, minutes) = match.destructured
    if (hours.isEmpty() && minutes.isEmpty()) return null
    val delay = Duration.ofHours(hours.toLongOrNull() ?: 0).plusMinutes(minutes.toLongOrNull() ?: 0)
    return now.plus(delay)
}

internal fun formatRemaining(seconds: Int): String =
    if (seconds >= 60) "${seconds / 60} min" else "$seconds s"

class MkMaintPlugin : JavaPlugin(), Listener {

    private lateinit var messages: YamlConfiguration

    private var restartAt: ZonedDateTime? = null
    /** Seconds left while the final countdown runs; null while waiting for the due time or an empty server. */
    private var countdownLeft: Int? = null
    private var tickTask: BukkitTask? = null

    /** Read by other plugins from any thread, so it is replaced whole on every change. */
    @Volatile
    private var publicState: Map<String, Any?> = emptyMap()

    override fun onEnable() {
        loadMessages()
        server.pluginManager.registerEvents(this, this)
        // Lets other plugins (e.g. MkBridge) show the restart state: "state" is scheduled, waiting, countdown or
        // restarting; "time" is the planned time (or the countdown end) as an Instant. Empty when nothing is planned.
        server.servicesManager.register(Supplier::class.java, Supplier { publicState }, this, ServicePriority.Normal)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            registerCommands(event.registrar())
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if (countdownLeft == null) return
        countdownLeft = null
        publishState()
        server.broadcast(renderMessage("countdown-paused", "player" to event.player.name))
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
                    Commands.literal("restart").then(
                        Commands.argument("time", StringArgumentType.greedyString())
                            .suggests { _, builder ->
                                listOf("04:00", "30m", "1h").filter { it.startsWith(builder.remaining) }.forEach(builder::suggest)
                                builder.buildFuture()
                            }
                            .executes(::handleSchedule)
                    )
                )
                .then(Commands.literal("cancel").executes(::handleCancel))
                .then(Commands.literal("status").executes(::handleStatus))
                .build(),
            "Zaplanuj restart serwera",
            emptyList()
        )
    }

    private fun handleSchedule(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        val at = parseRestartTime(StringArgumentType.getString(context, "time"), ZonedDateTime.now())
        if (at == null) {
            sendMessage(sender, "invalid-time")
            return Command.SINGLE_SUCCESS
        }
        restartAt = at
        countdownLeft = null
        publishState()
        if (tickTask == null) {
            tickTask = server.scheduler.runTaskTimer(this, Runnable { tick() }, 20L, 20L)
        }
        sendMessage(sender, "scheduled", "time" to at.format(TIME_FORMAT))
        return Command.SINGLE_SUCCESS
    }

    private fun handleCancel(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        if (restartAt == null) {
            sendMessage(sender, "nothing-scheduled")
            return Command.SINGLE_SUCCESS
        }
        val wasCountingDown = countdownLeft != null
        stopSchedule()
        if (wasCountingDown) {
            server.broadcast(renderMessage("cancelled"))
        } else {
            sendMessage(sender, "cancelled")
        }
        return Command.SINGLE_SUCCESS
    }

    private fun handleStatus(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        val at = restartAt
        val left = countdownLeft
        when {
            at == null -> sendMessage(sender, "nothing-scheduled")
            left != null -> sendMessage(sender, "status-countdown", "time" to formatRemaining(left))
            at.isAfter(ZonedDateTime.now()) -> sendMessage(sender, "status-scheduled", "time" to at.format(TIME_FORMAT))
            else -> sendMessage(sender, "status-waiting", "time" to at.format(TIME_FORMAT))
        }
        return Command.SINGLE_SUCCESS
    }

    private fun handleHelp(context: CommandContext<CommandSourceStack>): Int {
        val sender = context.source.sender
        for (key in listOf("help-header", "help-divider", "help-restart", "help-cancel", "help-status", "help-footer")) {
            sendMessage(sender, key, "version" to pluginMeta.version)
        }
        return Command.SINGLE_SUCCESS
    }

    private fun tick() {
        val at = restartAt ?: return
        val left = countdownLeft ?: run {
            if (ZonedDateTime.now().isBefore(at)) return
            if (server.onlinePlayers.isNotEmpty()) {
                if (publicState["state"] != "waiting") publishState()
                return
            }
            countdownLeft = COUNTDOWN_SECONDS
            publishState()
            COUNTDOWN_SECONDS
        }
        if (left <= 0) {
            stopSchedule()
            publicState = mapOf("state" to "restarting")
            server.dispatchCommand(server.consoleSender, "restart")
            return
        }
        if (left in ANNOUNCE_AT_SECONDS) {
            server.broadcast(renderMessage("countdown", "time" to formatRemaining(left)))
        }
        countdownLeft = left - 1
    }

    private fun stopSchedule() {
        tickTask?.cancel()
        tickTask = null
        restartAt = null
        countdownLeft = null
        publishState()
    }

    private fun publishState() {
        val at = restartAt
        val left = countdownLeft
        val now = ZonedDateTime.now()
        publicState = when {
            at == null -> emptyMap()
            left != null -> mapOf("state" to "countdown", "time" to now.plusSeconds(left.toLong()).toInstant())
            at.isAfter(now) -> mapOf("state" to "scheduled", "time" to at.toInstant())
            else -> mapOf("state" to "waiting", "time" to at.toInstant())
        }
    }

    internal fun renderMessage(key: String, vararg placeholders: Pair<String, String>): Component {
        val template = messages.getString(key) ?: key
        val prefix = messages.getString("prefix") ?: ""
        val resolvers = TagResolver.builder().resolver(Placeholder.parsed("prefix", prefix))
        for ((name, value) in placeholders) {
            resolvers.resolver(Placeholder.unparsed(name, value))
        }
        return MINI_MESSAGE.deserialize(template, resolvers.build())
    }

    private fun sendMessage(sender: CommandSender, key: String, vararg placeholders: Pair<String, String>) {
        sender.sendMessage(renderMessage(key, *placeholders))
    }
}
