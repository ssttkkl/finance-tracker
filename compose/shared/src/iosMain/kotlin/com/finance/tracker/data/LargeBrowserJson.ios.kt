package com.finance.tracker.data

internal actual suspend fun fetchLargeBrowserJson(url: String, method: String, headers: Map<String, String>,
    body: String?, compress: Boolean, maxResponseBytes: Int?, beforeSend: suspend () -> Unit, onStatus: (Int) -> Unit): LargeBrowserJson? = null
