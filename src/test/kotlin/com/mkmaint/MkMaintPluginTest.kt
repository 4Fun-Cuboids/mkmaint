package com.mkmaint

import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class MkMaintPluginTest {

    private val now = ZonedDateTime.of(2026, 12, 10, 1, 30, 15, 0, ZoneId.of("Europe/Warsaw"))

    @Test
    fun clockTimeMeansNextOccurrence() {
        assertEquals(now.withHour(4).withMinute(0).withSecond(0), parseRestartTime("04:00", now))
        assertEquals(now.withHour(4).withMinute(0).withSecond(0), parseRestartTime("4:00", now))
        assertEquals(now.plusDays(1).withHour(1).withMinute(0).withSecond(0), parseRestartTime("01:00", now))
        assertEquals(now.plusDays(1).withMinute(30).withSecond(0), parseRestartTime("01:30", now))
        assertNull(parseRestartTime("25:00", now))
        assertNull(parseRestartTime("4:7", now))
    }

    @Test
    fun delayIsAddedToNow() {
        assertEquals(now.plusMinutes(30), parseRestartTime("30m", now))
        assertEquals(now.plusHours(2), parseRestartTime("2H", now))
        assertEquals(now.plusMinutes(90), parseRestartTime(" 1h30m ", now))
        assertEquals(now, parseRestartTime("0m", now))
        assertNull(parseRestartTime("", now))
        assertNull(parseRestartTime("30", now))
        assertNull(parseRestartTime("30m1h", now))
        assertNull(parseRestartTime("soon", now))
    }

    @Test
    fun countdownAnnouncesMoreOftenNearTheEnd() {
        assertTrue(COUNTDOWN_SECONDS in ANNOUNCE_AT_SECONDS)
        assertEquals("15 min", formatRemaining(900))
        assertEquals("1 min", formatRemaining(60))
        assertEquals("30 s", formatRemaining(30))
    }

    @Test
    fun messagesRenderWithPrefix() {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("messages.yml"))
        val yaml = stream.bufferedReader(Charsets.UTF_8).use { YamlConfiguration.loadConfiguration(it) }
        fun render(key: String, vararg pairs: Pair<String, String>): String {
            val resolvers = TagResolver.builder().resolver(Placeholder.parsed("prefix", yaml.getString("prefix")!!))
            for ((k, v) in pairs) resolvers.resolver(Placeholder.unparsed(k, v))
            return PlainTextComponentSerializer.plainText()
                .serialize(MiniMessage.miniMessage().deserialize(yaml.getString(key)!!, resolvers.build()))
        }

        assertEquals("Restart | MkMaint v1.0.0", render("help-header", "version" to "1.0.0"))
        assertEquals("Restart | Restart serwera za 5 min.", render("countdown", "time" to "5 min"))
        assertTrue(render("help-restart").contains("/mkmaint restart <czas>"))
    }
}
