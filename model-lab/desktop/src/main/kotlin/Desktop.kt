package bridge.lab

import com.google.gson.GsonBuilder
import java.io.File

fun main(args: Array<String>) {
    val dir = File(args[0])
    val out = File(args[1]).apply { mkdirs() }
    val models = if (args.size == 3) listOf(Model.valueOf(args[2])) else Model.entries
    for (model in models) {
        val report = benchmark(model, dir, File(dir, "cache-${model.name}"), 1, ::println)
        println(report.summary())
        File(out, "${model.name}.json").writeText(GsonBuilder().setPrettyPrinting().create().toJson(report))
    }
}
