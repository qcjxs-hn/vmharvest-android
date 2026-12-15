package com.vmharvest.agent.engine

import com.vmharvest.agent.OcrClient
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** Exercises the production parser, field binding and scan state machine without a device. */
object EngineParityCheck {
    private var checks = 0
    private fun expect(value: Boolean) { check(value); checks++ }
    private fun rejects(work: () -> Unit) { expect(runCatching(work).isFailure) }

    @JvmStatic fun main(args: Array<String>) {
        val fast = SpeedSpec.parse(JSONObject("""{"preset":"fast"}"""))
        expect(fast.afterWait == 0.2 && fast.missingWait == 0.4)
        val implicit = Step.parse(JSONObject("""{"action":"input","value":"abc"}"""))
        expect(fast.apply(implicit).afterWait == 0.2 && implicit.inputValue == "abc")
        val explicit = Step.parse(JSONObject("""{"action":"wait","after_wait":0.5,"retries":3}"""))
        expect(SpeedSpec.parse(JSONObject("""{"preset":"turbo"}""")).apply(explicit).let {
            it.afterWait == 0.5 && it.retries == 3 })
        for (bad in listOf("{\"preset\":\"warp\"}", "{\"retries\":1.5}", "{\"after_wait\":-1}",
                "{\"missing_wait\":true}", "{\"unknown\":1}")) rejects { SpeedSpec.parse(JSONObject(bad)) }

        val script = Script.parse("""{"game":{"key":"demo"},"flow":"collect","speed":{"preset":"fast"},
          "blocks":{"input":{"steps":[{"action":"input_by_ocr","match":{"by":"ocr","text":"账号"},"value":"old"}]}},
          "flows":{"collect":{"blocks":[{"block":"input","dynamic":{"field":"account","target":"text"}}]}}}""")
        expect(script.defaultFlowName() == "collect")
        val fields = TaskFields.from(JSONObject("""{"account":"fallback","base_info":{"account":"task-user","server_name":"S2"}}"""),
            JSONObject("""{"game":{"fields":[{"key":"role_id","default":"7"}]}}"""))
        val bound = fields.apply(script.stepsOf("collect").single())
        expect(bound.inputValue == "task-user" && bound.match?.text == "账号")
        expect(fields.expand("{{SERVER}}/{{role_id}}") == "S2/7")
        expect(script.stepsOf("collect").single().inputValue == "old")
        rejects { fields.expand("{{password}}") }
        expect(Step.parse(JSONObject("""{"action":"wait_code"}""")).timeout == 120.0)
        rejects { Step.parse(JSONObject("""{"action":"scan_tap","match":{"by":"ocr","text":"x"}}""")) }
        rejects { Step.parse(JSONObject("""{"action":"input_by_ocr"}""")) }
        rejects { Script.parse("""{"game":{"key":"demo"},"blocks":{"x":{"steps":[{"action":"branch",
            "then":[{"action":"input_by_ocr"}]}]}},"flows":{}}""") }

        val scan = Step.parse(JSONObject("""{"action":"scan_tap","match":{"by":"ocr","text":"S2","region":[0,0,200,100]},
          "skip":[[0,0,30,30]],"after_wait":0,"timeout":2}"""))
        fun block(text: String, x: Int, y: Int, score: Float = 1f) = OcrClient.Block(text,x,y,x+20,y+10,score)
        val taps = mutableListOf<Pair<Int,Int>>()
        var frame = 0
        val success = ScanTap.run(scan,
            { frame++; listOf(block("skip",0,0), block("low",40,40,0.1f),
                block(if (taps.isEmpty()) "S1" else "changed",40,10), block("S2",100,10)) +
                if (taps.size == 2) listOf(block("S2",50,150)) else emptyList() },
            { taps.add(it); true }, { error("unexpected scroll") }, {}, {})
        expect(success && taps == listOf(50 to 15, 110 to 15))
        expect(frame >= 4) // the target still in the list after the first tap must not pass

        var scrolls = 0
        taps.clear()
        val pages = scan.copy(fromPoint=100 to 90, toPoint=100 to 10, scanMaxScroll=1, scanSkip=emptyList())
        val paged = ScanTap.run(pages,
            { if (scrolls == 0) listOf(block("one",40,10)) else if (taps.size < 2) listOf(block("two",40,10))
                else listOf(block("S2",40,150)) },
            { taps.add(it); true }, { scrolls++; true }, {}, {})
        expect(paged && scrolls == 1 && taps.size == 2)
        rejects { ScanTap.run(scan, { emptyList() }, { true }, { false }, {}, { throw CancellationException() }) }
        expect(!ScanTap.run(scan, { listOf(block("one",40,10)) }, { false }, { false }, {}, {}))
        val folder=java.nio.file.Files.createTempDirectory("vmh-package-").toFile()
        try {
            val file=java.io.File(folder,"python_flows/full.py");requireNotNull(file.parentFile).mkdirs();file.writeText("def run(ctx): pass")
            val tree=JSONObject("""{"python_flows":{"full":{"runtime":"python-v1","path":"python_flows/full.py"}}}""")
            val manifest=JSONObject().put("python_flows/full.py",com.vmharvest.agent.DispatcherClient.sha256(file.readBytes()))
            expect(com.vmharvest.agent.PythonFlowPackage.verify(folder,tree,manifest,"full")=="def run(ctx): pass")
            rejects { com.vmharvest.agent.PythonFlowPackage.verify(folder,tree,null,"full") }
            file.writeText("changed")
            rejects { com.vmharvest.agent.PythonFlowPackage.verify(folder,tree,manifest,"full") }
            rejects { com.vmharvest.agent.PythonFlowPackage.descriptors(JSONObject("""{"python_flows":{"full":{"runtime":"python-v1","path":"../full.py"}}}""")) }
            rejects { com.vmharvest.agent.PythonFlowPackage.descriptors(JSONObject("""{"python_flows":{"full":{"runtime":"shell","path":"python_flows/full.py"}}}""")) }
            val dynamic=TaskFields.from(JSONObject("""{"base_info":{"server":"S2"}}"""),JSONObject())
            val options=dynamic.apply(Step("collection","read_fields",options=JSONObject("""{"nested":[{"text":"{{server}}"}]}""")))
            expect(options.options!!.getJSONArray("nested").getJSONObject(0).getString("text")=="S2")
        } finally {
            java.io.File(folder,"python_flows/full.py").delete();java.io.File(folder,"python_flows").delete();folder.delete()
        }
        println("Android engine parity: $checks checks passed")
    }
}
