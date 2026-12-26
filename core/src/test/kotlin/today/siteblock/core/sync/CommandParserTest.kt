package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {
    /** 2026-12-01 12:00 UTC. */
    private val now = 1_796_126_400_000L

    private fun command(type: String, devices: List<String> = listOf("mac", "android"), extra: Map<String, FsValue> = emptyMap()): Map<String, FsValue> =
        mapOf(
            "type" to FsValue.Str(type), "devices" to FsValue.Arr(devices.map { FsValue.Str(it) }),
            "createdAt" to FsValue.Int64(1_000), "createdBy" to FsValue.Str("nell"),
        ) + extra

    private fun target(kind: String, value: String) = FsValue.MapV(mapOf("kind" to FsValue.Str(kind), "value" to FsValue.Str(value)))

    @Test fun addBlockForThisPhone() {
        assertEquals(
            ParsedCommand("c1", 1_000, CommandDecision.Apply(RemoteCommand.AddBlock(BlockTarget(BlockTarget.Kind.DOMAIN, "reddit.com")))),
            CommandParser.parse("c1", command("add_block", extra = mapOf("target" to target("domain", "reddit.com"))), now),
        )
    }

    @Test fun commandsForTheMacAreSkipped() {
        assertEquals(CommandDecision.NotForThisDevice, CommandParser.parse("c1", command("blocking_on", listOf("mac")), now).decision)
    }

    @Test fun anythingUnknownOrWeakeningIsIgnored() {
        for (type in listOf("remove_block", "blocking_off", "end_focus", "pause", "")) {
            val decision = CommandParser.parse("c1", command(type, extra = mapOf("target" to target("domain", "reddit.com"))), now).decision
            assertTrue(type, decision is CommandDecision.Ignore)
        }
        val foreign = command("blocking_on") + ("createdBy" to FsValue.Str("someone"))
        assertTrue(CommandParser.parse("c1", foreign, now).decision is CommandDecision.Ignore)
    }

    @Test fun targetsMustBeCanonicalAndBlockable() {
        val bad = listOf(
            target("domain", "https://reddit.com/r/x"), target("domain", "Reddit.com"), target("app", "com.android.settings"),
            target("app", "not an id"), target("file", "x"),
        )
        for (t in bad) {
            assertTrue(t.toString(), CommandParser.parse("c1", command("add_block", extra = mapOf("target" to t)), now).decision is CommandDecision.Ignore)
        }
        assertEquals(
            CommandDecision.Apply(RemoteCommand.AddBlock(BlockTarget(BlockTarget.Kind.APP, "com.instagram.android"))),
            CommandParser.parse("c1", command("add_block", extra = mapOf("target" to target("app", "com.instagram.android"))), now).decision,
        )
    }

    @Test fun aFastPhoneClockDoesNotDropAFocusWindow() {
        val fields = command(
            "focus_window",
            extra = mapOf(
                "startsAt" to FsValue.Int64(now), "endsAt" to FsValue.Int64(now + 4 * 3_600_000L),
                "approvedProposalId" to FsValue.Str("p"), "targets" to FsValue.Arr(listOf(target("domain", "x.com"))),
            ),
        ) + ("createdAt" to FsValue.Int64(now))
        // The phone's clock may be 5 hours fast (past endsAt): it isn't consulted. Only the server's time may call it over.
        assertTrue(CommandParser.parse("f1", fields, serverNowMs = now).decision is CommandDecision.Apply)
        assertTrue(CommandParser.parse("f1", fields, serverNowMs = null).decision is CommandDecision.Apply)
        assertTrue(CommandParser.parse("f1", fields, serverNowMs = now + 4 * 3_600_000L).decision is CommandDecision.Ignore)
        // Without a server time it is over only if nell created it after its end.
        val createdLate = fields + ("createdAt" to FsValue.Int64(now + 4 * 3_600_000L))
        assertTrue(CommandParser.parse("f1", createdLate, serverNowMs = null).decision is CommandDecision.Ignore)
    }

    @Test fun focusWindowsMustEndByThemselvesWithin12Hours() {
        val start = now + 600_000
        fun focus(from: Long = start, end: Long, targets: List<FsValue> = listOf(target("domain", "x.com"), target("domain", "bad/url"))) =
            CommandParser.parse(
                "f1",
                command(
                    "focus_window",
                    extra = mapOf(
                        "startsAt" to FsValue.Int64(from), "endsAt" to FsValue.Int64(end),
                        "approvedProposalId" to FsValue.Str("prop001"), "targets" to FsValue.Arr(targets),
                    ),
                ),
                now,
            ).decision
        assertEquals(
            CommandDecision.Apply(
                RemoteCommand.StartFocus(
                    FocusWindowSpec("f1", "prop001", listOf(BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), start, start + 3_600_000, createdAtMs = 1_000, serverNowMs = now),
                ),
            ),
            focus(end = start + 3_600_000),
        )
        for (end in listOf(start + 13 * 3_600_000L, start, start - 60_000)) assertTrue("$end", focus(end = end) is CommandDecision.Ignore)
        assertTrue(focus(from = now - 7_200_000, end = now - 60_000) is CommandDecision.Ignore)
        assertTrue(focus(end = start + 3_600_000, targets = listOf(target("domain", "nope"))) is CommandDecision.Ignore)
    }
}
