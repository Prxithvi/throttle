package com.hackathon.npubench

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saves your benchmark results to disk so they survive an app restart.
 * Uses org.json, which ships with Android — no new Gradle dependency needed.
 */
object ResultsStore {

    private const val PREFS_NAME = "npu_bench_results"
    private const val KEY_RESULTS = "results_json"

    /** Saves the full list, overwriting whatever was there before. */
    fun save(context: Context, results: List<BenchmarkResult>) {
        val array = JSONArray()
        for (r in results) {
            val obj = JSONObject()
            obj.put("backendUsed", r.backendUsed.name)
            obj.put("backendLabel", r.backendLabel)
            obj.put("ranOnRequestedBackend", r.ranOnRequestedBackend)
            obj.put("avgLatencyMs", r.avgLatencyMs)
            obj.put("medianLatencyMs", r.medianLatencyMs)
            obj.put("p95LatencyMs", r.p95LatencyMs)
            obj.put("minLatencyMs", r.minLatencyMs)
            obj.put("maxLatencyMs", r.maxLatencyMs)
            obj.put("stdDevMs", r.stdDevMs)
            obj.put("iterations", r.iterations)
            obj.put("batteryBefore", r.telemetryBefore.batteryPercent)
            obj.put("tempBefore", r.telemetryBefore.batteryTempCelsius)
            obj.put("batteryAfter", r.telemetryAfter.batteryPercent)
            obj.put("tempAfter", r.telemetryAfter.batteryTempCelsius)
            obj.put("thermalBefore", r.telemetryBefore.thermalStatus)
            obj.put("thermalAfter", r.telemetryAfter.thermalStatus)
            obj.put("note", r.note)
            obj.put("opSupportNote", r.opSupportNote)
            obj.put("timestamp", r.timestamp)
            array.put(obj)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESULTS, array.toString())
            .apply()
    }

    /** Appends one new result to whatever is already saved, then persists the full list. */
    fun saveResult(context: Context, result: BenchmarkResult) {
        val current = loadResults(context).toMutableList()
        current.add(result)
        save(context, current)
    }

    fun loadResults(context: Context): List<BenchmarkResult> {
        val json = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RESULTS, null) ?: return emptyList()

        val array = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
        val results = mutableListOf<BenchmarkResult>()

        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val backend = try { Backend.valueOf(obj.getString("backendUsed")) } catch (e: Exception) { Backend.CPU }
            results.add(
                BenchmarkResult(
                    backendUsed = backend,
                    backendLabel = obj.getString("backendLabel"),
                    ranOnRequestedBackend = obj.getBoolean("ranOnRequestedBackend"),
                    avgLatencyMs = obj.getDouble("avgLatencyMs"),
                    medianLatencyMs = obj.optDouble("medianLatencyMs", obj.getDouble("avgLatencyMs")),
                    p95LatencyMs = obj.optDouble("p95LatencyMs", obj.getDouble("avgLatencyMs")),
                    minLatencyMs = obj.getDouble("minLatencyMs"),
                    maxLatencyMs = obj.getDouble("maxLatencyMs"),
                    stdDevMs = obj.optDouble("stdDevMs", 0.0),
                    iterations = obj.getInt("iterations"),
                    telemetryBefore = TelemetrySnapshot(
                        batteryPercent = obj.getInt("batteryBefore"),
                        batteryTempCelsius = obj.optDouble("tempBefore", -1.0).toFloat(),
                        thermalStatus = obj.getString("thermalBefore")
                    ),
                    telemetryAfter = TelemetrySnapshot(
                        batteryPercent = obj.getInt("batteryAfter"),
                        batteryTempCelsius = obj.optDouble("tempAfter", -1.0).toFloat(),
                        thermalStatus = obj.getString("thermalAfter")
                    ),
                    note = obj.getString("note"),
                    opSupportNote = obj.optString("opSupportNote", ""),
                    timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                )
            )
        }
        return results
    }

    fun clearResults(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}