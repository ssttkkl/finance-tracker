import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { downloadSnapshotProbe } from './snapshot-generation-probe.mjs';

const blockBytes = 128 * 1024;
const envelopeBytes = 28;
const wrappedBytes = 60;
const manifestSlot = slot => slot + '.snapshot.manifest';
const blocksPrefix = slot => slot + '.snapshot.blocks.';
const sectionPrefix = slot => slot + '.snapshot.sections.';
const indexSlot = slot => slot + '.snapshot.binding_index';
const stagePrefix = slot => slot + '.snapshot.probe.';
const sectionStorage = (slot, descriptor) => descriptor.storageGeneration === undefined
    ? sectionSlot(slot, descriptor.name) : stagePrefix(slot) + descriptor.storageGeneration + '.' + descriptor.name;
const safeGeneration = value => typeof value === 'string' && /^[a-zA-Z0-9-]{1,64}$/.test(value);
const sectionSlot = (slot, name) => name === 'binding_index' ? indexSlot(slot) : sectionPrefix(slot) + name;
const factNames = [
    'accounts', 'account_aliases', 'statement_account_mappings', 'cash_categories', 'cash_transactions',
    'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations',
    'cash_relation_candidates', 'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries', 'cash_entry_members',
    'cash_investment_funding_relations',
];
const blockSlot = (slot, generation, index) => blocksPrefix(slot) + generation + '.' + index;

class LedgerIntegrityError extends Error {}

function integrity(cause) {
    return new LedgerIntegrityError('Ledger snapshot integrity check failed', { cause });
}

function snapshotHash(slot, meta) {
    return createHash('sha256').update(JSON.stringify([
        'ft-ledger-snapshot-v1', slot, meta.generation, meta.workspace, meta.ledgerSeq, meta.rules,
    ]));
}

function releaseSqliteBlob(bytes) {
    // Each BLOB returned by node:sqlite owns its ArrayBuffer.
    if (bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength) bytes.buffer.transfer(0);
}

function validateIdentity(meta) {
    if (typeof meta?.generation !== 'string' || !/^[a-zA-Z0-9-]{1,64}$/.test(meta.generation) ||
        typeof meta.workspace !== 'string' || !meta.workspace ||
        typeof meta.ledgerSeq !== 'string' || !/^(?:0|[1-9][0-9]*)$/.test(meta.ledgerSeq) ||
        typeof meta.rules !== 'string' || !meta.rules ||
        typeof meta.syncedAt !== 'string' || !meta.syncedAt) throw integrity();
}

export function ledgerSnapshots({ database, server, key, aad, seal, open, generatedStateText, stateStamp, trace }) {
    const stages = new WeakMap();
    const put = database.prepare('INSERT OR REPLACE INTO client_state VALUES (?, ?, ?, ?)');
    const remove = database.prepare('DELETE FROM client_state WHERE server = ? AND slot = ?');
    const removeRange = database.prepare('DELETE FROM client_state WHERE server = ? AND slot >= ? AND slot < ?');
    const countRange = database.prepare('SELECT count(*) AS count FROM client_state WHERE server = ? AND slot >= ? AND slot < ?');
    const read = database.prepare(`SELECT wrapped_key, payload FROM client_state
        WHERE server = ? AND slot = ? AND length(wrapped_key) = ? AND length(payload) BETWEEN ? AND ?`);
    const exists = database.prepare('SELECT 1 FROM client_state WHERE server = ? AND slot = ?');
    const upper = prefix => prefix.slice(0, -1) + '/';

    function write(slot, bytes, digest) {
        const associated = aad(slot);
        // Each block and the manifest have independent keys and associated data.
        const dataKey = randomBytes(32);
        try {
            const wrapped = seal(key, associated, dataKey);
            const payload = seal(dataKey, associated, bytes);
            put.run(server, slot, wrapped, payload);
            if (digest) digest.update(wrapped).update(payload);
        } finally {
            dataKey.fill(0);
        }
    }

    function decrypt(slot, row) {
        const associated = aad(slot);
        const dataKey = open(key, associated, row.wrapped_key);
        try {
            return open(dataKey, associated, row.payload);
        } finally {
            dataKey.fill(0);
        }
    }

    function readLedgerManifest(slot) {
        const name = manifestSlot(slot);
        const row = read.get(server, name, wrappedBytes, envelopeBytes, 16384 + envelopeBytes);
        if (!row) {
            const prefix = blocksPrefix(slot);
            if (exists.get(server, name) || countRange.get(server, prefix, upper(prefix)).count !== 0 ||
                countPrefix(sectionPrefix(slot)) !== 0) throw integrity();
            return null;
        }
        try {
            const text = decrypt(name, row);
            try {
                const manifest = JSON.parse(text.toString('utf8'));
                validateIdentity(manifest);
                if (manifest.format === 2) validateSectionManifest(manifest);
                else if (manifest.format !== 1 || !validBlocks(manifest)) throw integrity();
                return manifest;
            } finally {
                text.fill(0);
            }
        } catch (error) {
            throw integrity(error);
        } finally {
            releaseSqliteBlob(row.payload);
            releaseSqliteBlob(row.wrapped_key);
        }
    }

    function walk(slot, manifest, consume) {
        const prefix = blocksPrefix(slot);
        if (countRange.get(server, prefix, upper(prefix)).count !== manifest.blocks) throw integrity();
        const digest = snapshotHash(slot, manifest);
        const observed = process.env.FT_DIAGNOSTIC_CASH_PHASES;
        for (let index = 0; index < manifest.blocks; index++) {
            const name = blockSlot(slot, manifest.generation, index);
            const size = Math.min(blockBytes, manifest.bytes - index * blockBytes) + envelopeBytes;
            const row = read.get(server, name, wrappedBytes, size, size);
            if (!row) throw integrity();
            try {
                digest.update(row.wrapped_key).update(row.payload);
                if (observed && index % 32 === 0) trace('ledger_snapshot_block_loaded', size + wrappedBytes);
                if (consume) {
                    const plaintext = decrypt(name, row);
                    try { consume(plaintext); }
                    finally { plaintext.fill(0); }
                }
            } catch (error) {
                throw integrity(error);
            } finally {
                releaseSqliteBlob(row.payload);
                releaseSqliteBlob(row.wrapped_key);
            }
        }
        if (digest.digest('hex') !== manifest.digest) throw integrity();
        trace('ledger_snapshot_verified', manifest.bytes + manifest.blocks * (wrappedBytes + envelopeBytes));
    }

    function writeBlocks(slot, meta, createCursor) {
        const buffer = Buffer.allocUnsafe(blockBytes);
        try {
            const digest = snapshotHash(slot, meta);
            let count = 0;
            let bytes = 0;
            let used = 0;
            for (const part of generatedStateText(createCursor)) {
                const encoded = Buffer.from(part, 'utf8');
                try {
                    for (let offset = 0; offset < encoded.length;) {
                        const length = Math.min(buffer.length - used, encoded.length - offset);
                        encoded.copy(buffer, used, offset, offset + length);
                        offset += length;
                        used += length;
                        bytes += length;
                        if (used === blockBytes) {
                            write(blockSlot(slot, meta.generation, count++), buffer, digest);
                            used = 0;
                        }
                    }
                } finally {
                    encoded.fill(0);
                }
            }
            if (bytes <= 0 || bytes > 0x7fffffff) throw integrity();
            if (used > 0) write(blockSlot(slot, meta.generation, count++), buffer.subarray(0, used), digest);
            return { bytes, blocks: count, digest: digest.digest('hex') };
        } finally {
            buffer.fill(0);
        }
    }

    function savepoint(action) {
        database.exec('SAVEPOINT write_ledger_snapshot');
        try {
            const result = action();
            database.exec('RELEASE write_ledger_snapshot');
            return result;
        } catch (error) {
            if (database.isTransaction) {
                try { database.exec('ROLLBACK TO write_ledger_snapshot; RELEASE write_ledger_snapshot'); }
                catch (rollback) {
                    database.exec('ROLLBACK');
                    throw new AggregateError([error, rollback], 'Ledger snapshot rollback failed');
                }
            }
            throw error;
        }
    }

    function countPrefix(prefix) { return countRange.get(server, prefix, upper(prefix)).count; }
    function clearPrefix(prefix) { removeRange.run(server, prefix, upper(prefix)); }

    function writeManifest(slot, manifest) {
        const bytes = Buffer.from(JSON.stringify(manifest));
        try {
            if (bytes.length > 16384) throw integrity();
            write(manifestSlot(slot), bytes);
        } finally { bytes.fill(0); }
        remove.run(server, slot);
        remove.run(server, slot + '.snapshot.first');
        remove.run(server, slot + '.snapshot.position-first');
    }

    function validBlocks(d) {
        return Number.isSafeInteger(d.bytes) && d.bytes > 0 && d.bytes <= 0x7fffffff &&
            d.blocks === Math.ceil(d.bytes / blockBytes) && typeof d.digest === 'string' && /^[0-9a-f]{64}$/.test(d.digest);
    }

    function validateNames(sections) {
        if (!Array.isArray(sections) || (sections.length !== factNames.length && sections.length !== factNames.length + 1) ||
            sections.some((s, i) => s?.name !== (factNames[i] ?? 'binding_index'))) throw integrity();
    }

    function validateSectionManifest(m) {
        validateNames(m.sections);
        if (typeof m.categoryDirectoryRevision !== 'string' || !m.categoryDirectoryRevision ||
            typeof m.epoch !== 'string' || !m.epoch) throw integrity();
        for (const d of m.sections) {
            if (!validBlocks(d) || !safeGeneration(d.generation) ||
                (d.storageGeneration !== undefined && (!safeGeneration(d.storageGeneration) || d.name === 'binding_index')) ||
                (d.probeSha256 !== undefined && (typeof d.probeSha256 !== 'string' || !/^[0-9a-f]{64}$/.test(d.probeSha256))) ||
                typeof d.ledgerSeq !== 'string' || !/^(?:0|[1-9][0-9]*)$/.test(d.ledgerSeq)) throw integrity();
        }
    }

    function requireSectionBlockCount(slot, m) {
        if (countPrefix(sectionPrefix(slot)) !== m.sections.reduce((n, d) => n + (d.name === 'binding_index' || d.storageGeneration !== undefined ? 0 : d.blocks), 0)) throw integrity();
    }

    function walkSection(slot, m, descriptor, readPlaintext) {
        const part = { ...descriptor, workspace: m.workspace, rules: m.rules };
        const storageSlot = sectionStorage(slot, descriptor);
        return readPlaintext ? readText(storageSlot, part) : walk(storageSlot, part, null);
    }

    function verifySections(slot, m) {
        requireSectionBlockCount(slot, m);
        for (const d of m.sections) {
            if (d.name !== 'binding_index') walkSection(slot, m, d, false);
        }
    }

    function readLedgerSection(slot, m, name) {
        const d = m.sections.find(s => s.name === name);
        if (!d) throw integrity();
        return walkSection(slot, m, d, true);
    }

    function readText(slot, manifest) {
        const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
        let text = '';
        walk(slot, manifest, chunk => { text += decoder.decode(chunk, { stream: true }); });
        return text + decoder.decode();
    }

    function publishLedgerSections(slot, expectedGeneration, meta, sections, expectedLegacyStamp = null) {
        validateIdentity(meta);
        validateNames(sections);
        return savepoint(() => {
            const previous = readLedgerManifest(slot);
            // The caller authenticates and decodes the legacy state before requesting its replacement.
            // A concurrent session invalidation replaces its wrapped key just like an ordinary write.
            if (expectedLegacyStamp !== null) {
                if (previous || typeof expectedLegacyStamp !== 'string' || stateStamp(slot, true) !== expectedLegacyStamp)
                    return false;
            } else if (!previous && exists.get(server, slot)) return false;
            if ((previous?.generation ?? null) !== expectedGeneration) return false;
            if (previous?.epoch === meta.epoch && BigInt(meta.ledgerSeq) < BigInt(previous.ledgerSeq)) return false;
            if (previous?.generation === meta.generation || previous && previous.workspace !== meta.workspace) throw integrity();
            if (previous?.format === 2) verifySections(slot, previous);
            else if (previous) walk(slot, previous, null);
            const old = new Map(previous?.sections?.map(d => [d.name, d]));
            const reuseBindings = sections.find(s => s.name === 'cash_source_bindings').cursor == null;
            const descriptors = [];
            for (const section of sections) {
                const d = old.get(section.name);
                old.delete(section.name);
                if (section.cursor == null) {
                    if (!d || section.sourceGeneration !== previous.generation || previous.rules !== meta.rules ||
                        previous.epoch !== meta.epoch) throw integrity();
                    if (section.name === 'binding_index') {
                        if (!reuseBindings) throw integrity();
                        try { walkSection(slot, previous, d, false); }
                        catch (error) {
                            if (!(error instanceof LedgerIntegrityError)) throw error;
                            clearPrefix(blocksPrefix(indexSlot(slot)));
                            continue;
                        }
                    }
                    descriptors.push(d);
                } else {
                    if (typeof section.cursor !== 'function' || section.sourceGeneration != null) throw integrity();
                    const part = sectionSlot(slot, section.name);
                    if (d) clearPrefix(blocksPrefix(sectionStorage(slot, d)));
                    else clearPrefix(blocksPrefix(part));
                    const blocks = writeBlocks(part, meta, section.cursor);
                    descriptors.push({ name: section.name, generation: meta.generation, ledgerSeq: meta.ledgerSeq, ...blocks });
                }
            }
            for (const descriptor of old.values()) clearPrefix(blocksPrefix(sectionStorage(slot, descriptor)));
            const manifest = { ...meta, format: 2, sections: descriptors };
            validateSectionManifest(manifest);
            requireSectionBlockCount(slot, manifest);
            writeManifest(slot, manifest);
            clearPrefix(blocksPrefix(slot));
            return true;
        });
    }

    function newProbeStage(slot, manifest, ready, reused) {
        const storageGeneration = randomUUID();
        const descriptors = [];
        for (const [section, descriptor] of reused) descriptors[section] = descriptor;
        const buffer = Buffer.alloc(blockBytes);
        const waiting = [];
        let index = -1;
        let used = 0;
        let state;

        function flush() {
            if (!waiting.length) return;
            try {
                if (database.isTransaction) throw integrity();
                savepoint(() => { for (const {name, raw, digest} of waiting) write(name, raw, digest); });
            } finally {
                for (const {raw} of waiting) raw.fill(0);
                waiting.length = 0;
            }
        }

        function queueBlock() {
            const {storage, descriptor, digest} = state;
            waiting.push({ name: blockSlot(storage, storageGeneration, descriptor.blocks++),
                raw: Buffer.from(buffer.subarray(0, used)), digest });
            descriptor.bytes += used;
            used = 0;
            if (waiting.length === 8) flush();
        }

        function finishSection() {
            if (!state) return;
            if (used) queueBlock();
            flush();
            state.descriptor.digest = state.digest.digest('hex');
            descriptors[index] = state.descriptor;
        }

        return {
            push(sectionNumber, raw) {
                if (sectionNumber !== index) {
                    finishSection();
                    index = sectionNumber;
                    const descriptor = {name: manifest.sections[index].name, storageGeneration,
                        generation: storageGeneration, ledgerSeq: manifest.ledgerSeq,
                        probeSha256: manifest.sections[index].sha256, blocks: 0, bytes: 0};
                    const storage = sectionStorage(slot, descriptor);
                    state = {storage, descriptor, digest: snapshotHash(storage, {...descriptor,
                        workspace: manifest.workspace, rules: manifest.rules})};
                }
                try {
                    for (let offset = 0; offset < raw.length;) {
                        const count = Math.min(blockBytes - used, raw.length - offset);
                        raw.copy(buffer, used, offset, offset + count);
                        offset += count;
                        used += count;
                        if (used === blockBytes) queueBlock();
                    }
                } finally { raw.fill(0); }
            },
            finish() {
                try {
                    finishSection();
                    const handle = Object.freeze({generation: manifest.generation, ready,
                        categoryDirectoryRevision: manifest.categoryDirectoryRevision});
                    stages.set(handle, {slot, manifest, descriptors, storageGeneration, reused});
                    return handle;
                } finally { buffer.fill(0); }
            },
            abandon() {
                buffer.fill(0);
                for (const {raw} of waiting) raw.fill(0);
                clearPrefix(stagePrefix(slot) + storageGeneration + '.');
            },
        };
    }

    function abandonSnapshotProbe(slot, staged) {
        const value = stages.get(staged);
        if (!value || value.slot !== slot) return;
        clearPrefix(stagePrefix(slot) + value.storageGeneration + '.');
        stages.delete(staged);
    }

    function publishSnapshotProbe(slot, expectedGeneration, meta, staged, expectedLegacyStamp = null) {
        validateIdentity(meta);
        const value = stages.get(staged);
        if (!value || slot !== value.slot || meta.workspace !== value.manifest.workspace ||
            meta.ledgerSeq !== value.manifest.ledgerSeq || meta.rules !== value.manifest.rules ||
            meta.epoch !== value.manifest.epoch || meta.categoryDirectoryRevision !== value.manifest.categoryDirectoryRevision)
            throw integrity();
        return savepoint(() => {
            const previous = readLedgerManifest(slot);
            if (expectedLegacyStamp !== null) {
                if (previous || typeof expectedLegacyStamp !== 'string' || stateStamp(slot, true) !== expectedLegacyStamp)
                    return false;
            } else if (!previous && exists.get(server, slot)) return false;
            if ((previous?.generation ?? null) !== expectedGeneration ||
                previous?.epoch === meta.epoch && BigInt(meta.ledgerSeq) < BigInt(previous.ledgerSeq)) return false;
            if (previous && (previous.generation === meta.generation || previous.workspace !== meta.workspace)) throw integrity();
            if (previous?.format === 2) verifySections(slot, previous);
            else if (previous) walk(slot, previous, null);
            const manifest = {...meta, format: 2, sections: value.descriptors};
            validateSectionManifest(manifest);
            if (value.reused.size) {
                if (previous?.format !== 2 || previous.epoch !== meta.epoch || previous.rules !== meta.rules) return false;
                for (const [index, part] of value.reused) {
                    const prior = previous.sections[index];
                    if (part.name !== prior.name || part.generation !== prior.generation ||
                        part.storageGeneration !== prior.storageGeneration || part.digest !== prior.digest ||
                        part.ledgerSeq !== prior.ledgerSeq || part.probeSha256 !== prior.probeSha256 ||
                        part.blocks !== prior.blocks || part.bytes !== prior.bytes) return false;
                }
            }
            // New stages persisted across network reads; verify their durable ciphertext before switching.
            manifest.sections.forEach((part, index) => {
                if (!value.reused.has(index)) walkSection(slot, manifest, part, false);
            });
            if (previous?.format === 2) {
                previous.sections.forEach((part, index) => {
                    if (!value.reused.has(index)) clearPrefix(blocksPrefix(sectionStorage(slot, part)));
                });
            }
            requireSectionBlockCount(slot, manifest);
            writeManifest(slot, manifest);
            clearPrefix(blocksPrefix(slot));
            stages.delete(staged);
            trace('ledger_probe_published');
            return true;
        });
    }

    return {
        readLedgerManifest,
        downloadSnapshotProbe(slot, origin, token, workspace, seq, epoch, rules, previous = null, validateRow = null) {
            if (database.isTransaction) throw integrity();
            function selectReuse(manifest) {
                const reused = new Map();
                if (previous?.format !== 2 || previous.workspace !== workspace || previous.epoch !== epoch ||
                    previous.rules !== rules || BigInt(previous.ledgerSeq) > BigInt(seq)) return reused;
                validateSectionManifest(previous);
                manifest.sections.forEach((section, index) => {
                    const part = previous.sections[index];
                    if (part.probeSha256 === section.sha256 && part.bytes === section.bytes) reused.set(index, part);
                });
                return reused;
            }
            return downloadSnapshotProbe(origin, token, {workspace, seq, epoch, rules}, factNames,
                (manifest, ready, reused) => newProbeStage(slot, manifest, ready, reused), selectReuse, trace, validateRow);
        },
        publishSnapshotProbe,
        abandonSnapshotProbe,
        writeLedgerSnapshot(slot, meta, createCursor) {
            validateIdentity(meta);
            savepoint(() => {
                const previous = readLedgerManifest(slot);
                if (previous?.format === 2) {
                    for (const part of previous.sections) if (part.storageGeneration !== undefined)
                        clearPrefix(blocksPrefix(sectionStorage(slot, part)));
                }
                clearPrefix(blocksPrefix(slot));
                const descriptor = writeBlocks(slot, meta, createCursor);
                writeManifest(slot, { ...meta, format: 1, ...descriptor });
                clearPrefix(sectionPrefix(slot));
                clearPrefix(blocksPrefix(indexSlot(slot)));
                trace('ledger_snapshot_written', descriptor.bytes + descriptor.blocks * (wrappedBytes + envelopeBytes));
            });
        },
        publishLedgerSections,
        readLedgerSection,
        verifyLedgerSnapshot(slot, manifest) {
            trace('ledger_snapshot_verify_start');
            if (manifest.format === 2) verifySections(slot, manifest);
            else walk(slot, manifest, null);
        },
        readLedgerSnapshot(slot, manifest) {
            if (manifest.format !== 2) {
                const text = readText(slot, manifest);
                trace('ledger_snapshot_decrypted', manifest.bytes);
                return text;
            }
            requireSectionBlockCount(slot, manifest);
            const facts = [];
            for (const descriptor of manifest.sections) {
                if (descriptor.name === 'binding_index') continue;
                facts.push(JSON.stringify(descriptor.name) + ':' + walkSection(slot, manifest, descriptor, true));
            }
            facts.push('"category_directory_revision":' + JSON.stringify(manifest.categoryDirectoryRevision));
            const q = JSON.stringify;
            return '{"generation":' + q(manifest.generation) + ',"ledger":{"snapshot":{"workspace_id":' +
                q(manifest.workspace) + ',"ledger_seq":' + q(manifest.ledgerSeq) + ',"rules_version":' +
                q(manifest.rules) + ',"facts":{' + facts.join(',') + '}},"synced_at":' + q(manifest.syncedAt) + '}}';
        },
    };
}
