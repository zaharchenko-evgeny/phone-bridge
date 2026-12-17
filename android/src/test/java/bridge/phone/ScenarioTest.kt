package bridge.phone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScenarioTest {
    private class Recorder(val fail: Set<String> = emptySet()) : ScenarioTools {
        val calls = mutableListOf<Pair<String, Map<String, Any?>>>()
        override suspend fun run(tool: String, args: Map<String, Any?>): ToolResult {
            calls.add(tool to args)
            return if (tool in fail) ToolResult.fail("not_done", "$tool failed") else ToolResult(true, mapOf("tool" to tool))
        }
    }

    private val yaml = """
        name: morning
        steps:
          - id: timer
            tool: call_intent
            args: { intent: com.android.deskclock/set_timer, args: { minutes: 5 } }
          - tool: screen_task
            args: { app: Clock, goal: start the stopwatch }
            on_error: continue
          - tool: device_status
    """.trimIndent()

    @Test fun yamlAndJsonParseToTheSameScenario() {
        val (a, pa) = Scenarios.parse(yaml)
        assertTrue(pa.isEmpty())
        val json = """{"name":"morning","steps":[{"id":"timer","tool":"call_intent","args":{"intent":"com.android.deskclock/set_timer","args":{"minutes":5}}},
            {"tool":"screen_task","args":{"app":"Clock","goal":"start the stopwatch"},"on_error":"continue"},{"tool":"device_status"}]}"""
        val (b, pb) = Scenarios.parse(json)
        assertTrue(pb.isEmpty())
        assertEquals(a, b)
        assertEquals(listOf("timer", "step2", "step3"), a!!.steps.map { it.id })
        assertTrue(a.steps[1].continueOnError)
    }

    @Test fun everyProblemIsReportedWithAPath() {
        val (s, problems) = Scenarios.parse("""
            steps:
              - tool: shell
                args: { cmd: ls }
              - tool: call_intent
                args: { intent: "com.x.y/set_timer", args: { minutes: 90 } }
              - tool: call_intent
                args: { intent: "android.intent.action.VIEW" }
              - tool: wait
                args: { seconds: 60 }
              - tool: screen_task
                args: { app: Clock }
                retry: 3
              - { tool: device_status, id: a }
              - { tool: device_status, id: a }
        """.trimIndent())
        assertNull(s)
        val got = problems.map { it.code to it.path }
        assertTrue(got.contains("unknown_tool" to "steps[0].tool"))
        assertTrue(got.contains("bad_args" to "steps[1].args.args.minutes"))
        assertTrue(got.contains("bad_args" to "steps[2].args.intent"))
        assertTrue(got.contains("bad_args" to "steps[3].args.seconds"))
        assertTrue(got.contains("bad_args" to "steps[4].args.goal"))
        assertTrue(got.contains("bad_step" to "steps[4].retry"))
        assertTrue(got.contains("bad_step" to "steps[6].id"))
        assertTrue(problems.first { it.code == "unknown_tool" }.message.contains("call_intent"))
    }

    @Test fun malformedDocumentsFailClearly() {
        assertEquals("parse_error", Scenarios.parse("steps: [ {tool: ").second.single().code)
        assertEquals("bad_scenario", Scenarios.parse("[1, 2]").second.single().code)
        assertEquals("bad_scenario", Scenarios.parse("steps: []").second.single().code)
        assertEquals("too_large", Scenarios.parse("x".repeat(Scenarios.MAX_CHARS + 1)).second.single().code)
        // YAML tags that build objects are refused by the safe loader.
        assertEquals("parse_error", Scenarios.parse("steps: !!javax.script.ScriptEngineManager []").second.single().code)
        val many = "steps:\n" + (1..13).joinToString("\n") { "  - tool: device_status" }
        assertEquals("bad_scenario", Scenarios.parse(many).second.single().code)
    }

    @Test fun stopsOnFirstErrorUnlessContinue() = runBlocking {
        val scenario = Scenarios.parse(yaml).first!!
        val tools = Recorder(fail = setOf("screen_task"))
        val result = Scenarios.run(scenario, tools)
        assertEquals("completed_with_errors", result["status"])
        assertEquals(3, tools.calls.size)
        @Suppress("UNCHECKED_CAST") val steps = result["steps"] as List<Map<String, Any?>>
        assertEquals(listOf("ok", "error", "ok"), steps.map { it["status"] })
        assertEquals("not_done", (steps[1]["error"] as Map<*, *>)["code"])

        val strict = Scenarios.parse(yaml.replace("    on_error: continue\n", "")).first!!
        val r2 = Scenarios.run(strict, Recorder(fail = setOf("screen_task")))
        assertEquals("failed", r2["status"])
        @Suppress("UNCHECKED_CAST") val s2 = r2["steps"] as List<Map<String, Any?>>
        assertEquals("skipped", s2[2]["status"])
        assertEquals("step 'step2' failed", s2[2]["reason"])
    }

    @Test fun deadlineStopsRemainingSteps() = runBlocking {
        var n = 0
        val tools = Recorder()
        val r = Scenarios.run(Scenarios.parse(yaml).first!!, tools, expired = { n++ >= 1 })
        @Suppress("UNCHECKED_CAST") val steps = r["steps"] as List<Map<String, Any?>>
        assertEquals(listOf("ok", "error", "skipped"), steps.map { it["status"] })
        assertEquals(listOf("completed", "timed_out", "skipped"), steps.map { it["outcome"] })
        assertEquals("timeout", (steps[1]["error"] as Map<*, *>)["code"])
        assertEquals(listOf("call_intent"), tools.calls.map { it.first })
    }

    @Test fun mixedScenarioReturnsDispatchAndVerificationWithoutPrivateContent() = runBlocking {
        val calls = mutableListOf<String>()
        val tools = object : ScenarioTools {
            override suspend fun run(tool: String, args: Map<String, Any?>): ToolResult {
                calls.add(tool)
                return when (tool) {
                    "call_intent" -> {
                        assertEquals(mapOf("minutes" to 5), args["args"])
                        ToolResult(true, mapOf("status" to "launched"))
                    }
                    "screen_task" -> scenarioScreenResult("launched",
                        LoopResult(Outcome.DONE, listOf("private plan"),
                            listOf(Step(Control(Operation.TYPE, "private label", text = "private input"), "private effect")),
                            "private reason"), 1)
                    "device_status" -> ToolResult(true, mapOf("platform" to "android"))
                    else -> error("Unexpected tool")
                }
            }
        }
        var clock = 0L
        val report = Scenarios.run(Scenarios.parse(yaml).first!!, tools, clock = { ++clock })
        val steps = report["steps"] as List<*>
        val launch = steps[0] as Map<*, *>
        val screen = steps[1] as Map<*, *>
        assertEquals(listOf("call_intent", "screen_task", "device_status"), calls)
        assertEquals("completed", report["status"])
        assertEquals("launched", launch["outcome"])
        assertNull(launch["goal_achieved"])
        assertNull(report["goal_achieved"])
        assertEquals("completed", screen["outcome"])
        assertEquals(true, screen["goal_achieved"])
        assertEquals(1L, screen["duration_ms"])
        assertEquals(7L, report["duration_ms"])
        assertEquals(mapOf("status" to "done_verified", "goal_achieved" to true, "steps" to 1, "reason" to "verified"),
            screen["result"])
        assertFalse(Scenarios.json(report).contains("private"))
        assertFalse(Scenarios.json(report).contains("start the stopwatch"))
    }

    @Test fun launchSignalAloneDoesNotVerifyScreenGoal() {
        val result = scenarioScreenResult("launched", null, 0)
        assertFalse(result.ok)
        assertNull(result.data["goal_achieved"])
        assertEquals("screen_unavailable", result.problem?.code)
    }

    @Test fun contextLossStopsEvenContinueSteps() = runBlocking {
        val calls = mutableListOf<String>()
        val tools = object : ScenarioTools {
            override suspend fun run(tool: String, args: Map<String, Any?>): ToolResult {
                calls.add(tool)
                return if (tool == "screen_task")
                    scenarioScreenResult("denied", LoopResult(Outcome.STOPPED, emptyList(), emptyList(), "context lost"), 1)
                else ToolResult(true, mapOf("status" to "launched"))
            }
        }
        val result = Scenarios.run(Scenarios.parse(yaml).first!!, tools)
        assertEquals("failed", result["status"])
        assertEquals(listOf("call_intent", "screen_task"), calls)
        val steps = result["steps"] as List<*>
        assertEquals("stopped", (steps[1] as Map<*, *>)["outcome"])
        assertEquals("skipped", (steps[2] as Map<*, *>)["outcome"])
    }

    @Test fun mayCancelAWaitingStepWithoutRunningLaterSteps() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val tools = object : ScenarioTools {
            override suspend fun run(tool: String, args: Map<String, Any?>): ToolResult {
                calls.add(tool)
                if (tool == "wait") {
                    waiting.complete(Unit)
                    awaitCancellation()
                }
                return ToolResult(true)
            }
        }
        val scenario = Scenarios.parse("steps:\n  - { tool: wait, args: { seconds: 1 }, on_error: continue }\n  - { tool: device_status }").first!!
        val running = launch { Scenarios.run(scenario, tools) }
        waiting.await()
        running.cancelAndJoin()
        assertEquals(listOf("wait"), calls)
    }

    @Test fun invalidArgumentKeysDoNotLeakValues() {
        val samples = listOf(
            "steps: [{ tool: 'private value' }]",
            "steps: [{ tool: call_intent, args: { intent: com.x.y/set_timer, args: {'private value': 5} } }]",
            "steps: [{ tool: call_intent, args: { intent: com.x.y/set_timer, args: {42: 5} } }]",
            "steps: [{ tool: call_intent, args: {42: 5} }]",
            "steps: [{ tool: 'private value', args: [ }]"
        )
        for (text in samples) {
            val (scenario, problems) = Scenarios.parse(text)
            assertNull(scenario)
            assertTrue(problems.isNotEmpty())
            assertFalse(Scenarios.json(Scenarios.invalid(problems)).contains("private value"))
        }
    }

    @Test fun intentArgumentsAreTyped() {
        val timer = IntentKinds.all.getValue("set_timer")
        assertEquals(mapOf("minutes" to 5), IntentKinds.check(timer, mapOf("minutes" to 5.0)).first)
        assertEquals("bad_args", IntentKinds.check(timer, mapOf("minutes" to 5.5)).second?.code)
        assertEquals("args.extra", IntentKinds.check(timer, mapOf("minutes" to 5, "extra" to 1)).second?.path)
        assertEquals("args.minutes", IntentKinds.check(timer, emptyMap()).second?.path)
        assertEquals("bad_args", IntentKinds.check(timer, mapOf("minutes" to 5, "label" to "a\nb")).second?.code)
        assertNull(IntentKinds.split("set_timer"))
        assertNull(IntentKinds.split("com.android.deskclock/launch_missiles"))
        assertNull(IntentKinds.split("../x/set_timer"))
        assertEquals("com.android.deskclock", IntentKinds.split("com.android.deskclock/set_alarm")?.pkg)
        // Screens found on the phone: a class name only, never a raw action or extra.
        val screen = IntentKinds.split("com.android.settings/open_screen:.Settings\$WifiSettingsActivity")
        assertEquals("com.android.settings.Settings\$WifiSettingsActivity", screen?.screen)
        assertEquals("open_screen", screen?.kind?.kind)
        assertNull(IntentKinds.split("com.android.settings/open_screen"))
        assertNull(IntentKinds.split("com.android.settings/open_screen:a/b"))
        assertNull(IntentKinds.split("com.android.settings/open_screen:android.intent.action.CALL x"))
        assertNull(IntentKinds.split("com.x/open_screen:" + "a".repeat(201)))
        val sms = IntentKinds.all.getValue("send_sms")
        assertEquals("bad_args", IntentKinds.check(sms, mapOf("to" to "*#06#")).second?.code)
        assertEquals("bad_args", IntentKinds.check(sms, mapOf("to" to "tel:123")).second?.code)
        assertEquals(mapOf("to" to "+1 555 0100", "text" to "hi\nthere"),
            IntentKinds.check(sms, mapOf("to" to "+1 555 0100", "text" to "hi\nthere")).first)
        val url = IntentKinds.all.getValue("open_url")
        assertEquals("bad_args", IntentKinds.check(url, mapOf("url" to "intent://x#Intent;end")).second?.code)
        assertEquals("bad_args", IntentKinds.check(url, mapOf("url" to "javascript:alert(1)")).second?.code)
        val settings = IntentKinds.all.getValue("open_settings")
        assertEquals("args.page", IntentKinds.check(settings, mapOf("page" to "developer")).second?.path)
        assertEquals(mapOf("page" to "wifi"), IntentKinds.check(settings, mapOf("page" to "wifi")).first)
        assertEquals(listOf("hour", "minutes"), IntentKinds.all.getValue("set_alarm").schema()["required"])
    }

    @Test fun anyIntentOfAnEnabledAppIsParsed() {
        val raw = IntentKinds.split("com.google.android.apps.maps/intent")
        assertEquals(IntentKinds.RAW, raw?.kind?.kind)
        assertEquals("com.google.android.apps.maps", raw?.pkg)
        // Navigation by address: a raw URI the app declares, no catalog entry needed.
        val (nav, problem) = RawIntent.parse(mapOf("action" to "android.intent.action.VIEW", "data" to "google.navigation:q=Berlin+Hbf"))
        assertNull(problem)
        assertEquals(RawIntent(action = "android.intent.action.VIEW", data = "google.navigation:q=Berlin+Hbf"), nav)
        val (full, _) = RawIntent.parse(mapOf("target" to "broadcast", "component" to ".Receiver", "categories" to listOf("c"),
            "flags" to listOf("FLAG_ACTIVITY_CLEAR_TOP", 4.0), "type" to "text/plain",
            "extras" to mapOf("s" to "x", "n" to 5.0, "big" to 5_000_000_000.0, "d" to 1.5, "b" to true, "l" to listOf("a", "b"), "i" to listOf(1, 2), "t" to "7"),
            "extra_types" to mapOf("t" to "long")))
        assertEquals("broadcast", full?.target)
        assertEquals(listOf("FLAG_ACTIVITY_CLEAR_TOP", 4), full?.flags)
        assertEquals(mapOf("s" to RawIntent.Extra("string", "x"), "n" to RawIntent.Extra("int", 5), "big" to RawIntent.Extra("long", 5_000_000_000L),
            "d" to RawIntent.Extra("double", 1.5), "b" to RawIntent.Extra("boolean", true), "l" to RawIntent.Extra("string_array", listOf("a", "b")),
            "i" to RawIntent.Extra("int_array", listOf(1, 2)), "t" to RawIntent.Extra("long", 7L)), full?.extras)
        // Through the catalog check and scenario validation as well.
        assertNotNull(IntentKinds.check(raw!!.kind, mapOf("data" to "https://wa.me/15550100")).first)
        val (scenario, problems) = Scenarios.parse("steps: [{ tool: call_intent, args: { intent: com.whatsapp/intent, args: { data: 'https://wa.me/15550100', extras: { k: 1 } } } }]")
        assertTrue(problems.toString(), problems.isEmpty())
        assertNotNull(scenario)
        // Malformed arguments are reported with a path; nothing is restricted by policy.
        for ((args, path) in listOf(
            mapOf("shell" to "ls") to "args.shell",
            mapOf("target" to "provider") to "args.target",
            mapOf("component" to "a/b") to "args.component",
            mapOf("flags" to listOf("rm -rf")) to "args.flags",
            mapOf("extras" to mapOf("x" to mapOf("y" to 1))) to "args.extras.x",
            mapOf("extras" to mapOf("x" to "a"), "extra_types" to mapOf("x" to "int")) to "args.extras.x",
            mapOf("extra_types" to mapOf("x" to "int")) to "args.extra_types.x",
            mapOf("data" to "") to "args.data"))
            assertEquals(path, RawIntent.parse(args).second?.path)
    }

    @Test fun resultsSerializeAsJson() {
        assertEquals("""{"a":[1,"x\"y",null,true],"b":{}}""", Scenarios.json(mapOf("a" to listOf(1, "x\"y", null, true), "b" to emptyMap<String, Any>())))
        assertEquals("2", Scenarios.json(2.0))
    }
}
