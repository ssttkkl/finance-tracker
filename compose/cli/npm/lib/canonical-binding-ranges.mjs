function invalidRange() {
    throw new Error('Invalid canonical binding range');
}

/** Locate objects in an already validated, locally serialized binding group. */
export function canonicalBindingRanges() {
    const closes = [];
    const ranges = [];
    let next = null;
    let start = 0;
    let needRow = true;
    let inString = false;
    let escaped = false;
    let active = true;
    return {
        accept(bytes, position) {
            if (!active || (next !== null && position !== next)) invalidRange();
            next = position + bytes.length;
            for (let index = 0; index < bytes.length; index++) {
                const byte = bytes[index];
                if (closes.length === 0) {
                    if (needRow) {
                        if (byte !== 0x7b) invalidRange();
                        closes.push(0x7d);
                        start = position + index;
                        needRow = false;
                    } else {
                        if (byte !== 0x2c) invalidRange();
                        needRow = true;
                    }
                } else if (inString) {
                    if (escaped) escaped = false;
                    else if (byte === 0x5c) escaped = true;
                    else if (byte === 0x22) inString = false;
                } else if (byte === 0x22) {
                    inString = true;
                } else if (byte === 0x7b || byte === 0x5b) {
                    closes.push(byte === 0x7b ? 0x7d : 0x5d);
                } else if (byte === 0x7d || byte === 0x5d) {
                    if (closes.pop() !== byte) invalidRange();
                    if (!closes.length) ranges.push(start, position + index + 1);
                }
            }
        },
        complete(count) {
            if (!active || needRow || closes.length || inString || ranges.length !== count * 2) invalidRange();
            active = false;
            return ranges;
        },
        discard() {
            active = false;
            closes.length = 0;
            ranges.length = 0;
        },
    };
}
