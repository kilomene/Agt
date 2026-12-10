package com.novainc.agt.features

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Extension design fidelity grammar: formatted aggregates,
 * one shared search field, boxed icon tiles, joined metadata,
 * folder counts, folder navigation with parameters, row
 * alignment and chart ordering. Every form is additive, and
 * the older shapes keep their defaults.
 */
class ExtensionFidelityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeEnv(
        val data: Map<String, List<Map<String, Any?>>>
    ) : DataEnv {
        override fun rows(query: Query): List<Map<String, Any?>> =
            data[query.source] ?: emptyList()

        override fun row(source: String, id: String): Map<String, Any?>? =
            data[source]?.firstOrNull { it["id"] == id }
    }

    private val files = listOf(
        mapOf<String, Any?>(
            "id" to "exports", "name" to "exports", "path" to "exports",
            "isDir" to true, "size" to 0.0, "ext" to ""
        ),
        mapOf<String, Any?>(
            "id" to "exports/a.txt", "name" to "a.txt",
            "path" to "exports/a.txt", "isDir" to false,
            "size" to 1024.0, "ext" to "txt"
        ),
        mapOf<String, Any?>(
            "id" to "exports/deep/b.zip", "name" to "b.zip",
            "path" to "exports/deep/b.zip", "isDir" to false,
            "size" to 3072.0, "ext" to "zip"
        ),
        mapOf<String, Any?>(
            "id" to "exports2/c.txt", "name" to "c.txt",
            "path" to "exports2/c.txt", "isDir" to false,
            "size" to 512.0, "ext" to "txt"
        ),
        mapOf<String, Any?>(
            "id" to "notes.txt", "name" to "notes.txt",
            "path" to "notes.txt", "isDir" to false,
            "size" to 512.0, "ext" to "txt"
        )
    )

    private val env = FakeEnv(mapOf("files" to files))

    private fun parseScreen(nodesJson: String): ShellScreen {
        val notes = mutableListOf<String>()
        val parser = Gen2Parse(
            capabilities = CapabilitySchemas { null },
            iconNames = setOf(
                "Squares", "Folder", "File", "FileText", "FilePdf",
                "Image", "Code", "Archive", "Monitor", "Phone", "Grid"
            ),
            gen3 = true
        )
        val el = JsonParser.parseString(
            """{"id":"storage-explorer","title":"Storage Explorer","nodes":$nodesJson}"""
        )
        val screen = parser.parseScreen(el, "screen", notes, emptyMap())
        assertEquals(emptyList<String>(), notes)
        return screen
    }

    @Test
    fun formattedAggregateSumReadsAsHumanBytes() {
        val screen = parseScreen(
            """[{"type":"card","children":[
              {"type":"section","title":"Downloads"},
              {"type":"keyValue","label":"Total size","value":{"expr":
                {"fn":"format.bytes","args":[{"query":{
                  "source":"files","root":"downloads",
                  "filter":[{"field":"isDir","op":"eq","value":false}],
                  "aggregate":{"fn":"sum","field":"size"}}}]}}}
            ]}]"""
        )
        val card = screen.nodes[0] as CardNode
        val kv = card.children[1] as FeatureNode.KeyValue
        val value = (kv.value as ValueSource.Gen2).value
        // 1024 + 3072 + 512 + 512 bytes of files.
        assertEquals(
            "5.0 KB",
            ValueResolve.resolveText(value, EvalScope(), env)
        )
    }

    @Test
    fun joinSkipsEmptyPartsAndConcatJoinsAll() {
        fun eval(json: String, scope: EvalScope = EvalScope()): Any? {
            val expr = ExprParser.parse(JsonParser.parseString(json))
                ?: error("parse failed: $json")
            return ExprEval.eval(expr, scope)
        }
        val scope = EvalScope(
            item = mapOf("folder" to "", "size" to "4.1 KB")
        )
        assertEquals(
            "4.1 KB · 2026-12-09 03:18 UTC",
            eval(
                """{"fn":"join","args":[{"lit":" · "},
                   {"item":"folder"},{"item":"size"},
                   {"lit":"2026-12-09 03:18 UTC"}]}""",
                scope
            )
        )
        assertEquals(
            "exports/",
            eval(
                """{"fn":"concat","args":[{"lit":"exports"},{"lit":"/"}]}"""
            )
        )
    }

    @Test
    fun pluralPhraseCountsFolderItems() {
        val screen = parseScreen(
            """[{"type":"list",
              "query":{"source":"files","root":"downloads",
                "filter":[{"field":"isDir","op":"eq","value":true}]},
              "itemTemplate":[{"type":"card","padY":13,"children":[
                {"type":"iconTile","icon":"Folder",
                 "title":{"item":"name"},
                 "subtitle":{"expr":{"fn":"plural","args":[
                   {"query":{"source":"files","root":"downloads",
                     "filter":[{"field":"path","op":"startsWith",
                       "value":{"expr":{"fn":"concat","args":[
                         {"item":"path"},{"lit":"/"}]}}}] ,
                     "aggregate":{"fn":"count"}}},
                   {"lit":"item"},{"lit":"items"}]}}}
              ]}]}]"""
        )
        val list = screen.nodes[0] as ListNode
        val card = list.itemTemplate[0] as CardNode
        assertEquals(13, card.padY)
        assertEquals(16, card.padX)
        val tile = card.children[0] as IconTile
        assertEquals("Folder", tile.icon)
        val scope = EvalScope(item = files[0], data = env)
        // Two rows sit under exports; the exports2 sibling and
        // the folder itself never count.
        assertEquals(
            "2 items",
            ValueResolve.resolveText(tile.subtitle!!, scope, env)
        )
        val oneScope = EvalScope(
            item = mapOf("path" to "exports/deep"), data = env
        )
        assertEquals(
            "1 item",
            ValueResolve.resolveText(tile.subtitle!!, oneScope, env)
        )
    }

    @Test
    fun startsWithFilterIsAnExactPathPrefix() {
        val q = Query(
            source = "files",
            filter = listOf(
                FilterCond(
                    "path", "startsWith", Gen2Value.Lit("exports/")
                )
            )
        )
        val rows = QueryEngine.apply(env.rows(q), q, EvalScope(), env).rows
        assertEquals(
            listOf("exports/a.txt", "exports/deep/b.zip"),
            rows.map { it["id"] }
        )
    }

    @Test
    fun sharedSearchFieldServesGroupedLists() {
        val screen = parseScreen(
            """[
              {"type":"searchField","id":"storage-search"},
              {"type":"section","title":"Folders"},
              {"type":"list","searchField":"storage-search",
               "query":{"source":"files","root":"downloads"},
               "itemTemplate":[{"type":"caption","text":{"item":"name"}}]},
              {"type":"section","title":"Files"},
              {"type":"list","searchField":"storage-search",
               "query":{"source":"files","root":"downloads"},
               "itemTemplate":[{"type":"caption","text":{"item":"name"}}]}
            ]"""
        )
        val field = screen.nodes[0] as SearchFieldNode
        assertEquals("storage-search", field.id)
        assertEquals("Search", field.placeholder)
        val lists = screen.nodes.filterIsInstance<ListNode>()
        assertEquals(2, lists.size)
        assertTrue(lists.all { it.searchFieldId == "storage-search" })
        assertTrue(lists.none { it.searchable })
    }

    @Test
    fun iconTileMapsGlyphByExtension() {
        val screen = parseScreen(
            """[{"type":"list",
              "query":{"source":"files","root":"downloads"},
              "itemTemplate":[{"type":"iconTile","icon":"File",
                "iconByExt":{"png":"Image","zip":"Archive","txt":"FileText"},
                "title":{"item":"name"},
                "subtitle":{"expr":{"fn":"join","args":[{"lit":" · "},
                  {"fn":"format.bytes","args":[{"item":"size"}]}]}}}]}]"""
        )
        val tile = (screen.nodes[0] as ListNode).itemTemplate[0] as IconTile
        assertEquals("Image", tile.iconByExt["png"])
        assertEquals("Archive", tile.iconByExt["zip"])
        assertEquals("File", tile.icon)
    }

    @Test
    fun rowAlignmentAndWeightsParse() {
        val screen = parseScreen(
            """[
              {"type":"row","align":"spaceBetween","children":[
                {"type":"statusDot","value":"running"},
                {"type":"caption","text":"Port 8080"}]},
              {"type":"row","weights":[2,0,1],"children":[
                {"type":"caption","text":"a"},
                {"type":"caption","text":"b"},
                {"type":"caption","text":"c"}]},
              {"type":"row","children":[
                {"type":"caption","text":"a"},
                {"type":"caption","text":"b"}]}
            ]"""
        )
        val meta = screen.nodes[0] as RowNode
        assertEquals("spaceBetween", meta.align)
        val weighted = screen.nodes[1] as RowNode
        assertEquals(listOf(2.0, 0.0, 1.0), weighted.weights)
        val legacy = screen.nodes[2] as RowNode
        assertEquals("equal", legacy.align)
        assertEquals(emptyList<Double>(), legacy.weights)
    }

    @Test
    fun folderNavigationCarriesParamsIntoTargetQuery() {
        val screen = parseScreen(
            """[{"type":"list",
              "query":{"source":"files","root":"downloads"},
              "tapAction":{"type":"nav.screen","screen":"folder-view",
                "params":{"folder":{"item":"path"}}},
              "itemTemplate":[{"type":"caption","text":{"item":"name"}}]}]"""
        )
        val list = screen.nodes[0] as ListNode
        val nav = list.tapAction as NavScreen
        assertEquals("folder-view", nav.screenId)
        assertEquals(ParamValue.FromItem("path"), nav.params["folder"])

        // The target screen reads the parameter in its query.
        val target = parseScreen(
            """[{"type":"list",
              "query":{"source":"files","root":"downloads",
                "filter":[{"field":"path","op":"startsWith",
                  "value":{"expr":{"fn":"concat","args":[
                    {"param":"folder"},{"lit":"/"}]}}}]},
              "itemTemplate":[{"type":"caption","text":{"item":"name"}}]}]"""
        )
        val query = (target.nodes[0] as ListNode).query
        val scope = EvalScope(params = mapOf("folder" to "exports"))
        val rows = QueryEngine.apply(env.rows(query), query, scope, env).rows
        assertEquals(
            listOf("exports/a.txt", "exports/deep/b.zip"),
            rows.map { it["id"] }
        )
        // Param values and template placeholders read it too.
        assertEquals(
            "exports",
            ValueResolve.resolveText(
                Gen2Value.ParamRef("folder"), scope, env
            )
        )
        assertEquals(
            "exports",
            TemplateText.resolve("{param.folder}", scope)
        )
    }

    @Test
    fun navParamsResolveThroughTheExecutor() {
        val ops = object : DeploymentOps {
            override fun exists(id: String): Boolean = false
            override fun start(id: String): String = ""
            override fun stop(id: String): String = ""
            override fun restart(id: String): String = ""
            override fun snapshot(id: String): String = ""
            override fun delete(id: String, windowDays: Int): String = ""
            override fun createFromTemplate(
                templateId: String, params: Map<String, String>
            ): String = ""
        }
        val executor = ActionExecutor(
            CapabilityRegistry(emptyList()), ops,
            ActionLog(File(tmp.root, "log.jsonl")),
            dataEnv = EmptyDataEnv
        )
        val action = NavScreen(
            "folder-view",
            mapOf("folder" to ParamValue.FromItem("path"))
        )
        val feature = ValidatedFeature(
            id = "gen2-feature", title = "Gen2", icon = "Squares",
            iconWasSubstituted = false, version = 1,
            minCoreVersion = null, requires = FeatureRequires(),
            nodes = listOf(FeatureNode.Button("Open", null, action)),
            hiddenByCoreVersion = false, disabled = false
        )
        val spec = ValidatedSpec(
            specFormat = 4, specVersion = 25, deviceId = "agt-test",
            issuedAt = null, minCoreVersion = 1, rollbackOf = null,
            disabledIds = emptySet(), features = listOf(feature),
            rejectedFeatures = emptyList(), nodeNotes = emptyList(),
            shell = null, gen2 = ValidatedGen2()
        )
        val prepared = executor.prepare(
            feature, 25, action, emptyMap(),
            itemValues = mapOf("path" to "exports")
        ) ?: error("prepare failed")
        val outcome = executor.executePrepared(prepared) { spec }
        val target = (outcome as ActionExecutor.Outcome.Navigate)
            .target as NavTarget.Screen
        assertEquals("folder-view", target.screenId)
        assertEquals(mapOf("folder" to "exports"), target.params)
    }

    @Test
    fun chartOrderAndLabelTonesIgnoreArrivalOrder() {
        val pairs = listOf("failed" to 2.0, "done" to 98.0)
        val ordered = RenderLogic.chartOrder(pairs)
        assertEquals(listOf("done", "failed"), ordered.map { it.first })
        assertEquals(
            listOf("gold", "emerald"),
            RenderLogic.chartTones(ordered)
        )
        // Owners tie at one and break by label.
        val owners = RenderLogic.chartOrder(
            listOf(
                "instinct-commerce" to 1.0,
                "instinct" to 1.0,
                "phoenix" to 3.0
            )
        )
        assertEquals(
            listOf("phoenix", "instinct", "instinct-commerce"),
            owners.map { it.first }
        )
        // The chart node defaults to the approved order and a
        // spec may keep query order.
        val screen = parseScreen(
            """[
              {"type":"chart","kind":"pie","labelField":"status",
               "valueField":"value",
               "query":{"source":"jobs","groupBy":"status",
                 "aggregate":{"fn":"count"}}},
              {"type":"chart","kind":"bar","labelField":"status",
               "valueField":"value","order":"query",
               "query":{"source":"jobs","groupBy":"status",
                 "aggregate":{"fn":"count"}}}
            ]"""
        )
        assertEquals(
            "valueDesc", (screen.nodes[0] as ChartNode).order
        )
        assertEquals("query", (screen.nodes[1] as ChartNode).order)
    }

    @Test
    fun statusTonesCoverLiveWords() {
        assertEquals("emerald", RenderLogic.statusToneOf("running"))
        assertEquals("danger", RenderLogic.statusToneOf("stopped"))
        assertEquals("amber", RenderLogic.statusToneOf("starting"))
        assertEquals("danger", RenderLogic.statusToneOf("crash-looping"))
        assertEquals("dim", RenderLogic.statusToneOf("mystery"))
    }

    @Test
    fun searchMatchesNamesNotPortsOrIds() {
        val row = mapOf<String, Any?>(
            "id" to "dep-8080", "name" to "watch-gate",
            "port" to 8080.0, "status" to "running", "owner" to "phoenix"
        )
        assertTrue(RenderLogic.searchMatches(row, "watch"))
        assertEquals(false, RenderLogic.searchMatches(row, "8080"))
        assertEquals(false, RenderLogic.searchMatches(row, "running"))
        assertEquals(false, RenderLogic.searchMatches(row, "phoenix"))
        // A row with no name like field falls back to its fields.
        val bare = mapOf<String, Any?>("text" to "hello world")
        assertTrue(RenderLogic.searchMatches(bare, "hello"))
    }

    @Test
    fun rhythmMatchesApprovedMargins() {
        assertEquals(20, RenderLogic.gapAfterDp("card", "section"))
        assertEquals(8, RenderLogic.gapAfterDp("section", "button"))
        assertEquals(10, RenderLogic.gapAfterDp("button", "button"))
        assertEquals(0, RenderLogic.gapAfterDp("keyValue", "keyValue"))
        assertEquals(7, RenderLogic.gapAfterDp("heading3", "row"))
        assertEquals(5, RenderLogic.gapAfterDp("row", "caption"))
        assertEquals(12, RenderLogic.gapAfterDp("searchField", "list"))
        assertEquals(3, RenderLogic.gapAfterDp("caption", "heading2"))
        assertEquals(12, RenderLogic.gapAfterDp("grid", "keyValue"))
    }

    @Test
    fun olderShapesKeepTheirDefaults() {
        // The delivered v24 service template shape: searchable
        // list, plain card, equal row, statusDot. It parses with
        // every new key absent.
        val screen = parseScreen(
            """[{"type":"list","searchable":true,
              "query":{"source":"deployments",
                "sort":[{"field":"name","dir":"asc"}]},
              "emptyText":"No deployments yet",
              "itemTemplate":[{"type":"card","children":[
                {"type":"heading","level":3,"text":{"item":"name"}},
                {"type":"row","children":[
                  {"type":"statusDot","value":{"item":"status"}},
                  {"type":"keyValue","label":"",
                   "value":{"template":"Port {item.port}"}}]},
                {"type":"caption",
                 "text":{"template":"{item.slug}-agt.novamail.store"}}
              ]}]}]"""
        )
        val list = screen.nodes[0] as ListNode
        assertTrue(list.searchable)
        assertNull(list.searchFieldId)
        val card = list.itemTemplate[0] as CardNode
        assertEquals(16, card.padX)
        assertEquals(16, card.padY)
        val row = card.children[1] as RowNode
        assertEquals("equal", row.align)
    }

    @Test
    fun malformedNewFormsSkipTheNode() {
        val notes = mutableListOf<String>()
        val parser = Gen2Parse(
            capabilities = CapabilitySchemas { null },
            iconNames = setOf("Squares"),
            gen3 = true
        )
        val el = JsonParser.parseString(
            """{"id":"s","title":"S","nodes":[
              {"type":"row","align":"sideways","children":[]},
              {"type":"searchField","id":"Not A Slug"},
              {"type":"caption","text":"kept"}
            ]}"""
        )
        val screen = parser.parseScreen(el, "screen", notes, emptyMap())
        assertEquals(1, screen.nodes.size)
        assertEquals(2, notes.size)
    }

    @Test
    fun cardTextLineCapsParseAndDefaultUncapped() {
        val screen = parseScreen(
            """[{"type":"heading","level":3,"maxLines":1,
                "text":{"item":"name"}},
               {"type":"caption","maxLines":1,
                "text":{"item":"description"}},
               {"type":"caption","text":"plain"}]"""
        )
        assertEquals(1, (screen.nodes[0] as Heading).maxLines)
        assertEquals(1, (screen.nodes[1] as Caption).maxLines)
        assertNull((screen.nodes[2] as Caption).maxLines)
    }
}
