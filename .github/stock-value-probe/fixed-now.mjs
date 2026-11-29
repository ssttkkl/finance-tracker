const epoch = Number(process.env.FT_DIAGNOSTIC_REVIEW_EPOCH);
if (!Number.isSafeInteger(epoch) || epoch <= 0) throw new Error('review epoch must be fixed');
const realDate = Date;
globalThis.Date = new Proxy(realDate, {
    apply() { return new realDate(epoch).toString(); },
    construct(target, args, newTarget) {
        return Reflect.construct(target, args.length ? args : [epoch], newTarget);
    },
    get(target, key, receiver) {
        return key === 'now' ? () => epoch : Reflect.get(target, key, receiver);
    },
});
