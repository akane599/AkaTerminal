package com.ivarna.akassh.core.vault

import com.ivarna.akassh.core.vault.SshConfigWarning.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshConfigParserTest {

    private fun parse(text: String, defaultUsername: String = "") =
        SshConfigParser.parse(text.trimIndent(), defaultUsername)

    private fun SshConfigImport.entry(alias: String) = entries.single { it.alias == alias }

    private fun SshConfigImport.host(alias: String) = entry(alias).host

    private fun SshConfigImport.jumpOf(alias: String) =
        host(alias).jumpHostId?.let { id -> entries.single { it.host.id == id } }

    @Test
    fun hosts_getTheirSettings_inOrder() {
        val import = parse(
            """
            # my machines
            Host web
                HostName web.example.com
                User deploy
                Port 2222
                IdentityFile ~/.ssh/id_web
                ServerAliveInterval 30

            Host db backup
                User admin
            """,
            defaultUsername = "me",
        )
        assertEquals(listOf("web", "db", "backup"), import.entries.map { it.alias })
        val web = import.host("web")
        assertEquals("web", web.name)
        assertEquals("deploy@web.example.com:2222", web.endpointLabel)
        assertEquals(30, web.keepAliveSeconds)
        assertEquals(listOf("~/.ssh/id_web"), import.entry("web").identityFiles)

        val db = import.host("db")
        assertEquals("admin@db", db.endpointLabel)
        assertNull(db.keepAliveSeconds)
        assertEquals(3, import.hosts.map { it.id }.toSet().size)
        assertTrue(import.warnings.isEmpty())
    }

    @Test
    fun emptyOrHostlessConfig_importsNothing() {
        assertTrue(parse("").entries.isEmpty())
        assertTrue(parse("# nothing\nUser me\nHost *\n  Port 1").entries.isEmpty())
    }

    @Test
    fun missingUser_fallsBackToTheDefault() {
        assertEquals("me", parse("Host a", defaultUsername = "me").host("a").username)
        assertEquals("", parse("Host a").host("a").username)
    }

    @Test
    fun syntax_allowsEqualsQuotesCommentsAndCrlf() {
        val import = SshConfigParser.parse(
            "\uFEFFHOST=\"my box\" other # trailing\r\n" +
                "\thostname = box.example.com\r\n" +
                "  User=\"some one\"\r\n" +
                "  port 2200 # not 22\r\n" +
                "  IdentityFile \"~/my keys/id\"\r\n" +
                "  identityfile ~/a#b\r\n",
        )
        assertEquals(listOf("my box", "other"), import.entries.map { it.alias })
        val box = import.host("my box")
        assertEquals("box.example.com", box.hostname)
        assertEquals("some one", box.username)
        assertEquals(2200, box.port)
        assertEquals(listOf("~/my keys/id", "~/a#b"), import.entry("my box").identityFiles)
        assertTrue(import.warnings.isEmpty())
    }

    @Test
    fun wildcards_fillGaps_andTheFirstValueWins() {
        val import = parse(
            """
            ServerAliveInterval 1m30s
            Host prod-1
                User root
            Host prod-* !prod-2
                User deploy
                Port 2222
            Host prod-?
                Port 3333
                HostName %h.example.com
            Host *
                User fallback
                IdentityFile ~/.ssh/default
            Host prod-2 dev
            """,
        )
        assertEquals("root@prod-1.example.com:2222", import.host("prod-1").endpointLabel)
        assertEquals("fallback@prod-2.example.com:3333", import.host("prod-2").endpointLabel)
        assertEquals("fallback@dev", import.host("dev").endpointLabel)
        assertEquals(listOf("prod-1", "prod-2", "dev"), import.entries.map { it.alias })
        assertTrue(import.entries.all { it.host.keepAliveSeconds == 90 })
        assertTrue(import.entries.all { it.identityFiles == listOf("~/.ssh/default") })
    }

    @Test
    fun wildcardBeforeTheHost_wins() {
        val import = parse("Host *\n  User early\nHost a\n  User late")
        assertEquals("early", import.host("a").username)
    }

    @Test
    fun repeatedAlias_isOneHost() {
        val import = parse("Host a\n  User x\nHost a\n  User y\n  Port 24")
        assertEquals("x@a:24", import.hosts.single().endpointLabel)
    }

    @Test
    fun patternCharacters_areNotRegexSyntax() {
        val import = parse("Host a.b\n  Port 23\nHost a+b\nHost axb")
        assertEquals(listOf(23, 22, 22), import.hosts.map { it.port })
    }

    @Test(timeout = 10_000L)
    fun alternatingWildcards_doNotBacktrackExponentially() {
        // Exponential backtracking requires O(2^repeats) steps (~10^18 for repeats = 60) and times out.
        for ((repeats, targetLen) in listOf(20 to 50, 60 to 160)) {
            val pattern = "*a".repeat(repeats) + "*b"
            val target = "a".repeat(targetLen)
            val matchingTarget = target + "b"
            val import = parse(
                """
                Host $pattern
                    User matched
                Host $target
                    User direct
                Host $matchingTarget
                    User direct
                """,
            )
            assertEquals("repeats=$repeats non-matching", "direct", import.host(target).username)
            assertEquals("repeats=$repeats matching", "matched", import.host(matchingTarget).username)
        }
    }

    @Test
    fun proxyJump_linksAliases_inAnyOrder() {
        val import = parse(
            """
            Host db
                ProxyJump inner
            Host inner
                ProxyJump bastion
            Host bastion
                HostName bastion.example.com
                User jump
            Host direct
                ProxyJump none
            Host *
                ProxyJump bastion
            """,
        )
        assertEquals("inner", import.jumpOf("db")?.alias)
        assertEquals("bastion", import.jumpOf("inner")?.alias)
        assertNull("the bastion doesn't jump through itself", import.jumpOf("bastion"))
        assertNull(import.jumpOf("direct"))
        assertEquals(4, import.entries.size)
        assertTrue(import.warnings.isEmpty())
    }

    @Test
    fun proxyJump_byAddress_reusesTheMatchingHost() {
        val import = parse(
            """
            Host bastion
                HostName bastion.example.com
                User jump
                Port 2222
            Host a
                ProxyJump jump@bastion.example.com:2222
            Host b
                ProxyJump jump@bastion
            """,
        )
        assertEquals("bastion", import.jumpOf("a")?.alias)
        assertEquals("bastion", import.jumpOf("b")?.alias)
        assertEquals(3, import.entries.size)
    }

    @Test
    fun proxyJump_byAddress_doesNotTakeOverTheJumpOfAnotherHost() {
        val import = parse(
            """
            Host bastion
                HostName bastion.example.com
            Host db
                HostName 10.0.0.5
                ProxyJump bastion
            Host web
                ProxyJump 10.0.0.5
            """,
        )
        val jump = import.jumpOf("web")
        assertEquals("10.0.0.5", jump?.host?.hostname)
        assertNull("`ssh 10.0.0.5` doesn't go through the bastion", jump?.host?.jumpHostId)
        assertEquals("bastion", import.jumpOf("db")?.alias)
    }

    @Test
    fun proxyJump_byAddress_reusesAHostWithTheSameJump() {
        val import = parse(
            """
            Host db
                HostName 10.0.0.5
            Host web
                ProxyJump 10.0.0.5
            Host *
                ProxyJump bastion.example.com
            """,
        )
        assertEquals("db", import.jumpOf("web")?.alias)
    }

    @Test
    fun proxyJump_toAnUnlistedHost_importsItOnce() {
        val import = parse(
            """
            Host a b
                ProxyJump ops@gate.example.com:2022
            Host *
                LocalForward 8080 localhost:80
            """,
        )
        val gate = import.jumpOf("a")
        assertEquals("ops@gate.example.com:2022", gate?.host?.endpointLabel)
        assertEquals(gate, import.jumpOf("b"))
        assertEquals(3, import.entries.size)
        assertTrue("no forwards on a jump connection", gate?.tunnels.orEmpty().isEmpty())
    }

    @Test
    fun proxyJump_chain_connectsTheFirstHopFirst() {
        val import = parse("Host target\n  ProxyJump one,me@two:23\nHost one")
        val two = import.jumpOf("target")
        assertEquals("me@two:23", two?.host?.endpointLabel)
        assertEquals("one", import.entries.single { it.host.id == two?.host?.jumpHostId }.alias)
    }

    @Test
    fun proxyJump_wildcardChain_terminates() {
        val import = parse("Host a\nHost *\n  ProxyJump x.example,y.example")
        val y = import.jumpOf("a")
        assertEquals("y.example", y?.alias)
        assertEquals("x.example", import.entries.single { it.host.id == y?.host?.jumpHostId }.alias)
        assertEquals(3, import.entries.size)
    }

    @Test
    fun proxyJump_loop_isCutAndReported() {
        val import = parse("Host a\n  ProxyJump b\nHost b\n  ProxyJump a\nHost c\n  ProxyJump a")
        assertNull(import.host("a").jumpHostId)
        assertNull(import.host("b").jumpHostId)
        assertEquals("a", import.jumpOf("c")?.alias)
        assertEquals(
            listOf(
                SshConfigWarning(2, "proxyjump", Reason.PROXY_JUMP_LOOP),
                SshConfigWarning(4, "proxyjump", Reason.PROXY_JUMP_LOOP),
            ),
            import.warnings,
        )
    }

    @Test
    fun serverAliveInterval_overflowAndLongInput_doNotCrash() {
        val twentyDigits = parse("Host a\n  ServerAliveInterval 11111111111111111111")
        assertNull(twentyDigits.host("a").keepAliveSeconds)
        assertEquals(
            listOf(SshConfigWarning(2, "serveraliveinterval", Reason.INVALID_VALUE)),
            twentyDigits.warnings,
        )

        val longOverflow = parse("Host b\n  ServerAliveInterval ${"999999999w".repeat(16_000)}")
        assertNull(longOverflow.host("b").keepAliveSeconds)
        assertEquals(
            listOf(SshConfigWarning(2, "serveraliveinterval", Reason.INVALID_VALUE)),
            longOverflow.warnings,
        )

        val longValid = parse("Host c\n  ServerAliveInterval ${"1s".repeat(16_000)}")
        assertEquals(16_000, longValid.host("c").keepAliveSeconds)
        assertTrue(longValid.warnings.isEmpty())

        val intOverflow = parse("Host d\n  ServerAliveInterval 2147483648")
        assertNull(intOverflow.host("d").keepAliveSeconds)
        assertEquals(
            listOf(SshConfigWarning(2, "serveraliveinterval", Reason.INVALID_VALUE)),
            intOverflow.warnings,
        )

        val sumOverflow = parse("Host e\n  ServerAliveInterval 2147483647s1s")
        assertNull(sumOverflow.host("e").keepAliveSeconds)
        assertEquals(
            listOf(SshConfigWarning(2, "serveraliveinterval", Reason.INVALID_VALUE)),
            sumOverflow.warnings,
        )

        val maxValid = parse("Host f\n  ServerAliveInterval 2147483647")
        assertEquals(Int.MAX_VALUE, maxValid.host("f").keepAliveSeconds)
        assertTrue(maxValid.warnings.isEmpty())
    }

    @Test
    fun proxyJump_excessiveHopsAndDeepChains_doNotOverflowStack() {
        val manyHops = (0 until 4_000).joinToString(",") { "h$it" }
        val overLimit = parse("Host t\n  ProxyJump $manyHops")
        assertNull(overLimit.host("t").jumpHostId)
        assertEquals(
            listOf(SshConfigWarning(2, "proxyjump", Reason.INVALID_VALUE)),
            overLimit.warnings,
        )

        val atLimit = (1..16).joinToString(",") { "hop$it" }
        val maxChain = parse("Host t\n  ProxyJump $atLimit")
        assertEquals("hop16", maxChain.jumpOf("t")?.alias)
        assertTrue(maxChain.warnings.isEmpty())

        // Deep chain of single-hop unnamed jumps triggered via wildcard blocks (no recursion allowed).
        val deepConfig = buildString {
            appendLine("Host target")
            appendLine("  ProxyJump j0x")
            for (i in 0 until 2_000) {
                appendLine("Host j${i}?")
                appendLine("  ProxyJump j${i + 1}x")
            }
        }
        val deep = parse(deepConfig)
        assertEquals("j0x", deep.jumpOf("target")?.alias)
        assertTrue(deep.warnings.isEmpty())
    }

    @Test
    fun forwards_becomeRules() {
        val import = parse(
            """
            Host a
                LocalForward 8080 db.internal:5432
                LocalForward 0.0.0.0:8081 localhost:80
                LocalForward *:8082 [fd00::1]:80
                RemoteForward 9000 localhost:3000
                RemoteForward [::1]:9001 10.0.0.2:3001
                DynamicForward 1080
                DynamicForward [::1]:1081
            """,
        )
        val rules = import.entry("a").tunnels
        assertEquals(
            listOf(
                "L 127.0.0.1:8080 -> db.internal:5432",
                "L 0.0.0.0:8081 -> localhost:80",
                "L 0.0.0.0:8082 -> fd00::1:80",
                "R 127.0.0.1:9000 -> localhost:3000",
                "R ::1:9001 -> 10.0.0.2:3001",
                "D 127.0.0.1:1080 (SOCKS5)",
                "D ::1:1081 (SOCKS5)",
            ),
            rules.map { it.summary },
        )
        assertTrue(rules.all { it.hostId == import.host("a").id && it.autoStartWithSession })
        assertEquals(rules.size, rules.map { it.id }.toSet().size)
        assertEquals(rules, import.tunnels)
        assertTrue(import.warnings.isEmpty())
    }

    @Test
    fun forwards_addUpAcrossBlocks_withARulePerHost() {
        val import = parse("Host a\n  DynamicForward 1080\nHost a b\n  DynamicForward 1081")
        assertEquals(listOf(1080, 1081), import.entry("a").tunnels.map { it.localPort })
        assertEquals(listOf(1081), import.entry("b").tunnels.map { it.localPort })
        assertEquals(3, import.tunnels.map { it.id }.toSet().size)
    }

    @Test
    fun unusableLines_areReported_andTheRestIsImported() {
        val import = parse(
            """
            Include other.conf
            Host a
                Port 70000
                Port 23
                ServerAliveInterval soon
                User "open quote
                LocalForward 8080
                LocalForward 8080 nohost
                LocalForward /tmp/s localhost:80
                RemoteForward 1080
                ProxyCommand ssh -W %h:%p bastion
            Match host a
                User matched
            Match all
                User everyone
            """,
        )
        assertEquals("everyone@a:23", import.host("a").endpointLabel)
        assertTrue(import.tunnels.isEmpty())
        assertEquals(
            listOf(
                SshConfigWarning(1, "include", Reason.UNSUPPORTED),
                SshConfigWarning(3, "port", Reason.INVALID_VALUE),
                SshConfigWarning(5, "serveraliveinterval", Reason.INVALID_VALUE),
                SshConfigWarning(6, "user", Reason.INVALID_VALUE),
                SshConfigWarning(7, "localforward", Reason.INVALID_VALUE),
                SshConfigWarning(8, "localforward", Reason.INVALID_VALUE),
                SshConfigWarning(9, "localforward", Reason.UNSUPPORTED),
                SshConfigWarning(10, "remoteforward", Reason.UNSUPPORTED),
                SshConfigWarning(11, "proxycommand", Reason.UNSUPPORTED),
                SshConfigWarning(12, "match", Reason.UNSUPPORTED),
            ),
            import.warnings.sortedBy { it.line },
        )
    }

    @Test
    fun ipv6HostName_isKept() {
        assertEquals("2001:db8::1", parse("Host six\n  HostName 2001:db8::1").host("six").hostname)
    }

    @Test
    fun quickConnect_acceptsTheUsualForms() {
        val expected = mapOf(
            "example.com" to QuickConnectTarget(null, "example.com"),
            "  me@example.com  " to QuickConnectTarget("me", "example.com"),
            "me@example.com:2222" to QuickConnectTarget("me", "example.com", 2222),
            "192.168.1.5:22" to QuickConnectTarget(null, "192.168.1.5"),
            "me@corp.com@gate" to QuickConnectTarget("me@corp.com", "gate"),
            "2001:db8::1" to QuickConnectTarget(null, "2001:db8::1"),
            "me@[2001:db8::1]:2222" to QuickConnectTarget("me", "2001:db8::1", 2222),
            "[::1]" to QuickConnectTarget(null, "::1"),
            "fe80::1%wlan0" to QuickConnectTarget(null, "fe80::1%wlan0"),
            "ssh://me@example.com:2222/" to QuickConnectTarget("me", "example.com", 2222),
            "SSH://example.com" to QuickConnectTarget(null, "example.com"),
        )
        for ((input, target) in expected) {
            assertEquals(input, target, SshConfigParser.parseQuickConnect(input))
        }
    }

    @Test
    fun quickConnect_rejectsMalformedInput() {
        val malformed = listOf(
            "", "   ", "@host", "   @host", "me@", "host:", "host:0", "host:65536", "host:+22", "host:abc", ":22",
            "me@:22", "a b", "ACİL DR@a b", "me@host/path", "http://ACİL DR@host", "ACİL\tDR@host", "ACİL\nDR@host",
            "[::1", "[::1]22", "[::1]:", "[]:22", "[example.com]:22",
            "::1]", "1:2:zz", "-oProxyCommand=x", "me@-host", "ssh://", "ssh://me:secret@host",
            "ssh://me%3Asecret@host", "ssh://me%2Fbad@host", "ssh://me%0A@host", "ssh://me%ZZ@host", "http://host",
        )
        for (input in malformed) assertNull(input, SshConfigParser.parseQuickConnect(input))
    }

    @Test
    fun quickConnect_acceptsSpacedAndUnicodeUsernames() {
        val expected = mapOf(
            "ACİL DR@192.168.1.10" to QuickConnectTarget("ACİL DR", "192.168.1.10", 22),
            "ACİL DR@192.168.1.10:2222" to QuickConnectTarget("ACİL DR", "192.168.1.10", 2222),
            "  ACİL DR @192.168.1.10  " to QuickConnectTarget("ACİL DR", "192.168.1.10", 22),
            "ACİL DR@[2001:db8::1]:2222" to QuickConnectTarget("ACİL DR", "2001:db8::1", 2222),
            "HOSPITAL\\ACİL DR@192.168.1.10" to QuickConnectTarget("HOSPITAL\\ACİL DR", "192.168.1.10", 22),
            "ACİL DR@corp.local@192.168.1.10" to QuickConnectTarget("ACİL DR@corp.local", "192.168.1.10", 22),
            "ssh://ACİL DR@192.168.1.10:2222/" to QuickConnectTarget("ACİL DR", "192.168.1.10", 2222),
            "ssh://AC%C4%B0L%20DR@192.168.1.10:2222" to QuickConnectTarget("ACİL DR", "192.168.1.10", 2222),
            "ssh://me+1%20two@host" to QuickConnectTarget("me+1 two", "host", 22),
        )
        for ((input, target) in expected) {
            assertEquals(input, target, SshConfigParser.parseQuickConnect(input))
        }
    }

    @Test
    fun configImport_supportsQuotedAndUnquotedSpacedUnicodeUsersAndProxyJump() {
        val import = parse(
            """
            Host klinik-quoted
                HostName 10.0.0.10
                User "ACİL DR"
            Host klinik-unquoted
                HostName 10.0.0.11
                User ACİL DR
            Host klinik-escaped
                HostName 10.0.0.12
                User ACİL\ DR
            Host klinik-domain
                HostName 10.0.0.13
                User "HOSPITAL\\ACİL DR"
            Host behind-jump
                HostName 10.0.0.20
                User "ACİL DR"
                ProxyJump ACİL DR@bastion.example.com:2222
            """,
        )
        assertEquals("ACİL DR", import.host("klinik-quoted").username)
        assertEquals("ACİL DR", import.host("klinik-unquoted").username)
        assertEquals("ACİL DR", import.host("klinik-escaped").username)
        assertEquals("HOSPITAL\\ACİL DR", import.host("klinik-domain").username)
        assertEquals("ACİL DR@bastion.example.com:2222", import.jumpOf("behind-jump")?.host?.endpointLabel)
        assertTrue(import.warnings.isEmpty())
    }

    @Test
    fun expandHostName_percentHBombRejectedWithoutOom_sec017() {
        val mediumAlias = "a".repeat(100)
        val over255 = parse("Host $mediumAlias\n  HostName %h%h%h%h")
        assertEquals(
            "Expanded HostName > 255 chars must be rejected with INVALID_VALUE",
            listOf(SshConfigWarning(2, "hostname", Reason.INVALID_VALUE)),
            over255.warnings,
        )
        assertEquals(mediumAlias, over255.host(mediumAlias).hostname)

        // 64 KiB %h amplification bomb that previously expanded to >1 GiB and threw OutOfMemoryError.
        val hugeAlias = "a".repeat(32_768)
        val bombConfig = "Host $hugeAlias\n  HostName ${"%h".repeat(16_384)}\n"
        val startNs = System.nanoTime()
        val bomb = SshConfigParser.parse(bombConfig)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("64 KiB %h bomb should be rejected quickly (< 500 ms), took ${elapsedMs}ms", elapsedMs < 500)
        assertTrue("Huge invalid host alias must not leak into imported entries", bomb.entries.isEmpty())
        assertTrue(
            "Expected INVALID_VALUE warning for hostname",
            SshConfigWarning(2, "hostname", Reason.INVALID_VALUE) in bomb.warnings,
        )
    }

    @Test
    fun endpoint_rejectsControlBiDiWhitespaceAndLeadingDashHostnames_sec017() {
        val import = parse(
            """
            Host bidi-hn
                HostName evil${"\u202E"}.example.com
            Host ctrl-hn
                HostName "bad${"\u0007"}host"
            Host dash-hn
                HostName -oProxyCommand=id
            Host space-hn
                HostName "two words"
            Host "evil${"\u202E"}.example.com"
            Host "-oProxyCommand=id"
            Host ok-pct
                HostName fe80::1%%wlan0
            """,
        )
        assertEquals("bidi-hn", import.host("bidi-hn").hostname)
        assertEquals("ctrl-hn", import.host("ctrl-hn").hostname)
        assertEquals("dash-hn", import.host("dash-hn").hostname)
        assertEquals("space-hn", import.host("space-hn").hostname)
        assertEquals("fe80::1%wlan0", import.host("ok-pct").hostname)
        assertEquals(
            listOf("bidi-hn", "ctrl-hn", "dash-hn", "space-hn", "ok-pct"),
            import.entries.map { it.alias },
        )
        assertTrue(SshConfigWarning(2, "hostname", Reason.INVALID_VALUE) in import.warnings)
        assertTrue(SshConfigWarning(4, "hostname", Reason.INVALID_VALUE) in import.warnings)
        assertTrue(SshConfigWarning(6, "hostname", Reason.INVALID_VALUE) in import.warnings)
        assertTrue(SshConfigWarning(8, "hostname", Reason.INVALID_VALUE) in import.warnings)
        assertTrue(SshConfigWarning(9, "host", Reason.INVALID_VALUE) in import.warnings)
        assertTrue(SshConfigWarning(10, "host", Reason.INVALID_VALUE) in import.warnings)

        assertNull(SshConfigParser.parseQuickConnect("evil\u202E.example.com"))
        assertNull(SshConfigParser.parseQuickConnect("bad\u0007.example.com"))
        assertNull(SshConfigParser.parseQuickConnect("a".repeat(256)))
    }

    @Test
    fun parse_largeProxyJumpConfig_completesNearLinearly_perf003() {
        fun buildConfig(count: Int): String = buildString {
            appendLine("Host *")
            appendLine("  ProxyJump bastion")
            appendLine("Host bastion")
            appendLine("  HostName bastion.example.com")
            for (i in 0 until count) {
                appendLine("Host h$i")
            }
        }

        val mediumStartNs = System.nanoTime()
        val medium = SshConfigParser.parse(buildConfig(500))
        val mediumElapsedMs = (System.nanoTime() - mediumStartNs) / 1_000_000L
        assertEquals(501, medium.entries.size)
        assertTrue("Expected 500 ProxyJump hosts to parse in < 500 ms, took ${mediumElapsedMs}ms", mediumElapsedMs < 500)

        val largeStartNs = System.nanoTime()
        val large = SshConfigParser.parse(buildConfig(2_000))
        val largeElapsedMs = (System.nanoTime() - largeStartNs) / 1_000_000L
        assertEquals(2_001, large.entries.size)
        val bastionId = large.host("bastion").id
        assertNull(large.host("bastion").jumpHostId)
        assertEquals(bastionId, large.host("h0").jumpHostId)
        assertEquals(bastionId, large.host("h1999").jumpHostId)
        assertTrue("Expected 2000 ProxyJump hosts to parse in < 500 ms, took ${largeElapsedMs}ms", largeElapsedMs < 500)

        // Shared endpoint across many hosts must also stay near-linear (O(1) endpoint-set lookup).
        val sharedConfig = buildString {
            appendLine("Host *")
            appendLine("  HostName shared.example.com")
            appendLine("  ProxyJump shared.example.com")
            for (i in 0 until 1_000) {
                appendLine("Host s$i")
            }
        }
        val sharedStartNs = System.nanoTime()
        val shared = SshConfigParser.parse(sharedConfig)
        val sharedElapsedMs = (System.nanoTime() - sharedStartNs) / 1_000_000L
        assertEquals(1_000, shared.entries.size)
        assertTrue("Expected 1000 shared-endpoint hosts to parse in < 500 ms, took ${sharedElapsedMs}ms", sharedElapsedMs < 500)
    }

    @Test
    fun parse_honorsCooperativeCancellation_perf003() {
        val config = buildString {
            for (i in 0 until 500) {
                appendLine("Host h$i")
                appendLine("  HostName h$i.example.com")
            }
        }
        var checks = 0
        var cancelled = false
        try {
            SshConfigParser.parse(
                config,
                checkCancelled = {
                    if (++checks >= 3) throw java.util.concurrent.CancellationException("cancelled")
                },
            )
        } catch (_: java.util.concurrent.CancellationException) {
            cancelled = true
        }
        assertTrue("Expected parse to abort promptly when checkCancelled throws", cancelled)
        assertEquals(3, checks)
    }

    @Test
    fun parseAndQuickConnect_rejectSupplementaryPlaneFormatCodePoints() {
        val tagChar = "\uDB40\uDC01" // U+E0001 LANGUAGE TAG (Unicode Cf in Plane 14)
        val parsed = SshConfigParser.parse(
            """
            Host good-alias
              HostName good${tagChar}.example.com
            Host bad${tagChar}alias
              HostName 10.0.0.1
            """.trimIndent(),
        )
        assertEquals(listOf("good-alias"), parsed.entries.map { it.alias })
        assertEquals("good-alias", parsed.entries.single().host.hostname)
        assertTrue(
            "Expected INVALID_VALUE warning for supplementary Cf HostName: ${parsed.warnings}",
            parsed.warnings.any { it.keyword == "hostname" && it.reason == SshConfigWarning.Reason.INVALID_VALUE },
        )
        assertTrue(
            "parseQuickConnect must reject supplementary Cf hostname",
            SshConfigParser.parseQuickConnect("user@host${tagChar}.example.com") == null,
        )
        assertTrue(
            "isValidUsername must reject supplementary Cf",
            !SshConfigParser.isValidUsername("user${tagChar}"),
        )
    }
}
