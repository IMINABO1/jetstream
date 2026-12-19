package dev.jetstream.core

import dev.jetstream.core.screen.Size
import dev.jetstream.core.tools.AgentAction
import dev.jetstream.core.tools.ImagePoint
import dev.jetstream.core.tools.Key
import dev.jetstream.core.tools.ParseResult
import dev.jetstream.core.tools.StrokeSpec
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import dev.jetstream.core.tools.ToolInputParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ToolsTest {
    private val parser = ToolInputParser(Size(1344, 840))

    private fun parse(name: String, vararg input: Pair<String, Any?>) = parser.parse(ToolCall("id", name, mapOf(*input)))

    private fun ok(name: String, vararg input: Pair<String, Any?>): AgentAction =
        assertIs<ParseResult.Ok>(parse(name, *input)).action

    private fun invalid(name: String, vararg input: Pair<String, Any?>): String =
        assertIs<ParseResult.Invalid>(parse(name, *input)).reason

    @Test
    fun `every tool parses a well-formed call`() {
        assertEquals(AgentAction.Tap(ImagePoint(10.0, 20.0)), ok("tap", "x" to 10, "y" to 20.0))
        assertEquals(AgentAction.DoubleTap(ImagePoint(1.0, 2.0)), ok("double_tap", "x" to 1, "y" to 2))
        assertEquals(
            AgentAction.LongPress(ImagePoint(1.0, 2.0), 700),
            ok("long_press", "x" to 1, "y" to 2, "duration_ms" to 700),
        )
        assertEquals(
            AgentAction.Swipe(ImagePoint(600.0, 700.0), ImagePoint(600.0, 200.0), 300),
            ok("swipe", "x1" to 600, "y1" to 700, "x2" to 600, "y2" to 200, "duration_ms" to 300),
        )
        assertEquals(
            AgentAction.Drag(ImagePoint(1.0, 2.0), ImagePoint(3.0, 4.0), 600),
            ok("drag", "x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4, "hold_ms" to 600),
        )
        assertEquals(
            AgentAction.Pinch(ImagePoint(600.0, 400.0), 100.0, 500.0),
            ok("pinch", "center_x" to 600, "center_y" to 400, "start_distance" to 100, "end_distance" to 500),
        )
        assertEquals(
            AgentAction.MultiTouch(
                listOf(StrokeSpec(listOf(ImagePoint(1.0, 1.0), ImagePoint(9.0, 9.0)), 0, 400))
            ),
            ok(
                "multi_touch",
                "strokes" to listOf(
                    mapOf(
                        "points" to listOf(mapOf("x" to 1, "y" to 1), mapOf("x" to 9, "y" to 9)),
                        "start_ms" to 0,
                        "duration_ms" to 400,
                    )
                ),
            ),
        )
        assertEquals(
            AgentAction.TypeText("hi", replace = true, submit = false),
            ok("type_text", "text" to "hi", "replace" to true, "submit" to false),
        )
        assertEquals(AgentAction.PressKey(Key.QUICK_SETTINGS), ok("press_key", "key" to "quick_settings"))
        assertEquals(AgentAction.OpenApp("Settings"), ok("open_app", "name" to "Settings"))
        assertEquals(AgentAction.Wait(500), ok("wait", "ms" to 500))
        assertEquals(AgentAction.TakeScreenshot, ok("screenshot"))
        assertEquals(AgentAction.AskUser("Send it?"), ok("ask_user", "question" to "Send it?"))
    }

    @Test
    fun `logo paths fit the requested box and overlap at the closure`() {
        for (part in listOf("batman_oval", "batman_bat", "superman_shield", "superman_inner", "superman_s")) {
            val action = assertIs<AgentAction.MultiTouch>(ok(
                "draw_logo_part", "part" to part, "left" to 100, "top" to 200, "right" to 1100, "bottom" to 700,
            ))
            val points = action.strokes.single().points
            assertTrue(points.all { it.x in 100.0..1100.0 && it.y in 200.0..700.0 })
            assertTrue(points.size <= ToolInputParser.MAX_POINTS)
            assertEquals(points.take(2), points.takeLast(2))
        }
        assertTrue("positive" in invalid(
            "draw_logo_part", "part" to "batman_bat", "left" to 200, "top" to 200, "right" to 100, "bottom" to 700,
        ))
    }

    @Test
    fun `coordinates outside the screenshot are rejected`() {
        assertTrue("outside" in invalid("tap", "x" to 1345, "y" to 10))
        assertTrue("outside" in invalid("tap", "x" to 10, "y" to -1))
        assertTrue("outside" in invalid("swipe", "x1" to 1, "y1" to 1, "x2" to 1, "y2" to 841, "duration_ms" to 300))
    }

    @Test
    fun `wrong types, missing and unknown fields are rejected`() {
        assertTrue("number" in invalid("tap", "x" to "10", "y" to 10))
        assertTrue("missing" in invalid("tap", "x" to 10))
        assertTrue("unexpected" in invalid("tap", "x" to 10, "y" to 10, "force" to true))
        assertTrue("finite" in invalid("tap", "x" to Double.NaN, "y" to 10))
        assertTrue("true or false" in invalid("type_text", "text" to "a", "replace" to "yes", "submit" to false))
        assertTrue("unknown tool" in invalid("rm_rf"))
    }

    @Test
    fun `ranges are enforced`() {
        assertTrue("between" in invalid("wait", "ms" to 60_000))
        assertTrue("whole" in invalid("wait", "ms" to 100.5))
        assertTrue("between" in invalid("long_press", "x" to 1, "y" to 1, "duration_ms" to 10))
        assertTrue("one of" in invalid("press_key", "key" to "power"))
        assertTrue("empty" in invalid("open_app", "name" to "  "))
        assertTrue("longer" in invalid("type_text", "text" to "a".repeat(4001), "replace" to false, "submit" to false))
        assertTrue("items" in invalid("multi_touch", "strokes" to emptyList<Any>()))
        assertTrue("items" in invalid("multi_touch", "strokes" to List(21) { mapOf("points" to emptyList<Any>()) }))
        assertTrue("between" in invalid("pinch", "center_x" to 1, "center_y" to 1, "start_distance" to -5, "end_distance" to 10))
    }

    @Test
    fun `twenty lines drawn one after another fit one turn, but no more than ten fingers at once`() {
        fun line(i: Int, start: Int) = mapOf(
            "points" to listOf(mapOf("x" to 10, "y" to 10 + i), mapOf("x" to 200, "y" to 10 + i)),
            "start_ms" to start,
            "duration_ms" to 300,
        )
        val drawing = parse("multi_touch", "strokes" to List(20) { line(it, it * 400) })
        assertEquals(20, ((drawing as ParseResult.Ok).action as AgentAction.MultiTouch).strokes.size)
        assertTrue("at most 10 fingers" in invalid("multi_touch", "strokes" to List(11) { line(it, 0) }))
        assertTrue(parse("multi_touch", "strokes" to List(10) { line(it, 0) }) is ParseResult.Ok)
    }

    @Test
    fun `every schema is strict - closed objects with all properties required`() {
        fun check(path: String, schema: Map<*, *>) {
            when (schema["type"]) {
                "object" -> {
                    val properties = schema["properties"] as Map<*, *>
                    assertEquals(false, schema["additionalProperties"], "$path must be closed")
                    assertEquals(properties.keys.toList(), schema["required"], "$path must require every property")
                    properties.forEach { (name, sub) -> check("$path.$name", sub as Map<*, *>) }
                }
                "array" -> check("$path[]", schema["items"] as Map<*, *>)
                else -> assertTrue(schema["type"] in setOf("string", "number", "integer", "boolean"), path)
            }
            assertTrue(schema.keys.none { it in setOf("minimum", "maximum", "minLength", "maxLength", "minItems") }, path)
        }
        ToolCatalog.all.filter { it.strict }.forEach { check(it.name, it.inputSchema) }
        assertEquals(29, ToolCatalog.names.size)
        assertEquals(ToolCatalog.MAX_STRICT_TOOLS, ToolCatalog.all.count { it.strict })
        assertEquals(ToolCatalog.all.size, ToolCatalog.names.size)
    }

    @Test
    fun `the parser knows every tool in the catalog`() {
        ToolCatalog.all.forEach { spec ->
            val result = parser.parse(ToolCall("id", spec.name, emptyMap()))
            if (result is ParseResult.Invalid) assertTrue("unknown tool" !in result.reason, spec.name)
        }
    }
}
