package com.finance.tracker.business.domain

fun isCashOperationKey(key: String): Boolean = key.matches(Regex("[A-Za-z0-9_:.~-]{1,255}"))
