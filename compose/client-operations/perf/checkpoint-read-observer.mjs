// Runs inside installed CLI processes only when the receipt diagnostic opts in.
import { writeSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';

const prepare = DatabaseSync.prototype.prepare;
DatabaseSync.prototype.prepare = function (sql) {
    const statement = Reflect.apply(prepare, this, arguments);
    if (sql !== 'SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ?') return statement;
    const get = statement.get;
    statement.get = function (_server, slot) {
        const row = Reflect.apply(get, this, arguments);
        const kind = typeof slot !== 'string' ? null :
            /\.import\.[^.]+$/.test(slot) ? 'parent' :
            /\.import\.[^.]+\.file\.committed-receipt$/.test(slot) ? 'journal' : null;
        if (kind && row) {
            writeSync(2, 'ft checkpoint read: ' + JSON.stringify({
                kind, bytes: row.payload.byteLength, rssBytes: process.memoryUsage.rss(),
                peakRssBytes: process.resourceUsage().maxRSS * 1024, unixMs: performance.timeOrigin + performance.now(),
            }) + '\n');
        }
        return row;
    };
    return statement;
};
