#!/usr/bin/env kotlin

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

    fun save(context: Context, results: List<BenchmarkResult>) {
        val array = JSONArray()
        for (r in results) {
            val obj = JSONObject()
            obj.put("backendUsed", r.backendUsed)
            obj.put("ranOnRequestedBackend", r.ranOnRequestedBackend)
            obj.put("avgLatencyMs", r.avgLatencyMs)
            obj.put("minLatencyMs", r.minLatencyMs)
            obj.put("maxLatencyMs", r.maxLatencyMs)
            obj.put("iterations", r.iterations)
            obj.put("batteryBefore", r.telemetryBefore.batteryPercent)
            obj.put("batteryAfter", r.telemetryAfter.batteryPercent)
            obj.put("thermalBefore", r.telemetryBefore.thermalStatus)
            obj.put("thermalAfter", r.telemetryAfter.thermalStatus)
            obj.put("note", r.note)
            array.put(obj)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESULTS, array.toString())
            .apply()
    }

    fun load(context: Context): List<BenchmarkResult> {
        val json = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RESULTS, null) ?: return emptyList()
        val array = JSONArray(json)
        val out = mutableListOf<BenchmarkResult>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            out.add(
                BenchmarkResult(
                    backendUsed = obj.getString("backendUsed"),
                    ranOnRequestedBackend = obj.getBoolean("ranOnRequestedBackend"),
                    avgLatencyMs = obj.getDouble("avgLatencyMs"),
                    minLatencyMs = obj.getDouble("minLatencyMs"),
                    maxLatencyMs = obj.getDouble("maxLatencyMs"),
                    iterations = obj.getInt("iterations"),
                    telemetryBefore = TelemetrySnapshot(
                        obj.getInt("batteryBefore"), 0f, obj.getString("thermalBefore")
                    ),
                    telemetryAfter = TelemetrySnapshot(
                        obj.getInt("batteryAfter"), 0f, obj.getString("thermalAfter")
                    ),
                    note = obj.getString("note")
                )
            )
        }
        return out
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}