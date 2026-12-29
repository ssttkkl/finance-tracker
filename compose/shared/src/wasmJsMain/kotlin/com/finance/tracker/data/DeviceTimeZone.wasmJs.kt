package com.finance.tracker.data

internal actual fun deviceTimeZoneExists(timeZoneId: String): Boolean = js("""(() => {
    if (!timeZoneId || /^[+-]/.test(timeZoneId)) return false;
    try { new Intl.DateTimeFormat('en', { timeZone: timeZoneId }); return true; }
    catch (error) { if (error instanceof RangeError) return false; throw error; }
})()""")
