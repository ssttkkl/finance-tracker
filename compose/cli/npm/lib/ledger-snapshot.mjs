import { createHash, randomBytes } from 'node:crypto';
import { isMarkedAsUntransferable } from 'node:worker_threads';

const blockBytes = 128 * 1024;
const envelopeBytes = 28;
const wrappedBytes = 60;
const manifestSlot = slot => slot + '.snapshot.manifest';
const accountSlot = slot => slot + '.snapshot.accounts';
const pendingOverlaySlot = slot => slot + '.snapshot.pending-overlay';
const pendingIndexSlot = slot => slot + '.snapshot.pending-key-index';
const pendingOverlayMaxBytes = 262144;
const maxAccountProofBytes = 65536;

const blocksPrefix = slot => slot + '.snapshot.blocks.';
const sectionPrefix = slot => slot + '.snapshot.sections.';
const indexSlot = slot => slot + '.snapshot.binding_index';
const sectionSlot = (slot, name) => name === 'binding_index' ? indexSlot(slot) : sectionPrefix(slot) + name;
const factNames = [
    'accounts', 'account_aliases', 'statement_account_mappings', 'cash_categories', 'cash_transactions',
    'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations',
    'cash_relation_candidates', 'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries', 'cash_entry_members',
    'cash_investment_funding_relations',
];
const blockSlot = (slot, generation, index) => blocksPrefix(slot) + generation + '.' + index;

class LedgerIntegrityError extends Error {}

function eligibleAccountRows(text) {
    if (typeof text !== 'string' || text.length > 16_384) return false;
    let depth = 0;
    let quoted = false;
    for (let index = 0; index < text.length; index++) {
        const character = text[index];
        if (quoted) {
            if (character === '\\') index++;
            else if (character === '"') quoted = false;
        } else if (character === '"') {
            quoted = true;
        } else if (character === '[' || character === '{') {
            if (++depth > 16) return false;
        } else if (character === ']' || character === '}') {
            depth--;
        }
    }
    return true;
}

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

function releaseOwnedBuffer(bytes) {
    if (!bytes || bytes.byteLength === 0) return;
    const backing = bytes.buffer;
    if (!(backing instanceof ArrayBuffer) || bytes.byteOffset !== 0 || bytes.byteLength !== backing.byteLength ||
        isMarkedAsUntransferable(backing)) return;
    try { backing.transfer(0); } catch { /* The runtime can recover the buffer normally. */ }
}

function validateIdentity(meta) {
    if (typeof meta?.generation !== 'string' || !/^[a-zA-Z0-9-]{1,64}$/.test(meta.generation) ||
        typeof meta.workspace !== 'string' || !meta.workspace ||
        typeof meta.ledgerSeq !== 'string' || !/^(?:0|[1-9][0-9]*)$/.test(meta.ledgerSeq) ||
        typeof meta.rules !== 'string' || !meta.rules ||
        typeof meta.syncedAt !== 'string' || !meta.syncedAt) throw integrity();
}

export function ledgerSnapshots({ database, server, key, aad, seal, open, generatedStateText, stateStamp, trace }) {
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
        let wrapped;
        let payload;
        try {
            wrapped = seal(key, associated, dataKey, releaseOwnedBuffer);
            payload = seal(dataKey, associated, bytes, releaseOwnedBuffer);
            put.run(server, slot, wrapped, payload);
            if (digest) digest.update(wrapped).update(payload);
        } finally {
            dataKey.fill(0);
            releaseOwnedBuffer(payload);
            releaseOwnedBuffer(wrapped);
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
                if (manifest.format === 5) {
                    const { base, baseStamp, changes } = manifest;
                    validateIdentity(base);
                    validateSectionManifest(base);
                    if (base.format !== 2 || base.workspace !== manifest.workspace || base.rules !== manifest.rules ||
                        base.epoch !== manifest.epoch || base.categoryDirectoryRevision !== manifest.categoryDirectoryRevision ||
                        BigInt(base.ledgerSeq) >= BigInt(manifest.ledgerSeq) || base.generation === manifest.generation ||
                        typeof baseStamp !== 'string' || !baseStamp || !validBlocks(changes) || changes.bytes > pendingOverlayMaxBytes)
                        throw integrity();
                } else if (manifest.format === 2) validateSectionManifest(manifest);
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
                    releaseOwnedBuffer(encoded);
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
        remove.run(server, accountSlot(slot));
    }

    function accountEvidence(slot, manifest) {
        return [
            manifest.generation, manifest.workspace, manifest.ledgerSeq, manifest.rules, manifest.digest,
            stateStamp(manifestSlot(slot), true),
        ];
    }

    function readAccountDirectorySidecar(slot, manifest) {
        if (manifest.format !== 1) return null;
        const name = accountSlot(slot);
        const row = read.get(server, name, wrappedBytes, envelopeBytes, maxAccountProofBytes + envelopeBytes);
        if (!row) return null;
        try {
            const text = decrypt(name, row);
            try {
                const proof = JSON.parse(text.toString('utf8'));
                return JSON.stringify(proof.source) === JSON.stringify(accountEvidence(slot, manifest)) &&
                    typeof proof.rows === 'string' ? proof.rows : null;
            } finally { text.fill(0); }
        } catch (_error) {
            return null;
        } finally {
            releaseSqliteBlob(row.payload);
            releaseSqliteBlob(row.wrapped_key);
        }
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
            if (!validBlocks(d) || typeof d.generation !== 'string' || !/^[a-zA-Z0-9-]{1,64}$/.test(d.generation) ||
                typeof d.ledgerSeq !== 'string' || !/^(?:0|[1-9][0-9]*)$/.test(d.ledgerSeq)) throw integrity();
        }
    }

    function requireSectionBlockCount(slot, m) {
        if (countPrefix(sectionPrefix(slot)) !== m.sections.reduce((n, d) => n + (d.name === 'binding_index' ? 0 : d.blocks), 0)) throw integrity();
    }

    function walkSection(slot, m, descriptor, readPlaintext) {
        const part = { ...descriptor, workspace: m.workspace, rules: m.rules };
        const storageSlot = sectionSlot(slot, descriptor.name);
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

    function verifyPublishedLedger(slot, manifest) {
        if (manifest.format === 5) {
            verifySections(slot, manifest.base);
            walk(pendingOverlaySlot(slot), { ...manifest, ...manifest.changes }, null);
        } else if (manifest.format === 2) verifySections(slot, manifest);
        else walk(slot, manifest, null);
    }

    function publishLedgerOverlay(slot, expectedGeneration, expectedStamp, meta, text) {
        validateIdentity(meta);
        if (typeof text !== 'string' || Buffer.byteLength(text) > pendingOverlayMaxBytes) return false;
        return savepoint(() => {
            const previous = readLedgerManifest(slot);
            if (previous?.format !== 2 || previous.generation !== expectedGeneration ||
                stateStamp(manifestSlot(slot), true) !== expectedStamp) return false;
            if (previous.workspace !== meta.workspace || previous.rules !== meta.rules || previous.epoch !== meta.epoch ||
                previous.categoryDirectoryRevision !== meta.categoryDirectoryRevision ||
                BigInt(previous.ledgerSeq) >= BigInt(meta.ledgerSeq) || previous.generation === meta.generation) throw integrity();
            verifySections(slot, previous);
            const dataSlot = pendingOverlaySlot(slot);
            clearPrefix(blocksPrefix(dataSlot));
            const changes = writeBlocks(dataSlot, meta, () => {
                let item = text;
                return () => {
                    const output = item;
                    item = null;
                    return output;
                };
            });
            writeManifest(slot, { ...meta, format: 5, base: previous, baseStamp: expectedStamp, changes });
            return true;
        });
    }

    function publishLedgerSections(slot, expectedGeneration, meta, sections, expectedLegacyStamp = null, writePendingIndex = null) {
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
            if (previous) verifyPublishedLedger(slot, previous);
            const old = new Map((previous?.format === 2 ? previous : null)?.sections?.map(d => [d.name, d]));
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
                    clearPrefix(blocksPrefix(part));
                    const blocks = writeBlocks(part, meta, section.cursor);
                    descriptors.push({ name: section.name, generation: meta.generation, ledgerSeq: meta.ledgerSeq, ...blocks });
                }
            }
            for (const name of old.keys()) clearPrefix(blocksPrefix(sectionSlot(slot, name)));
            const manifest = { ...meta, format: 2, sections: descriptors };
            validateSectionManifest(manifest);
            requireSectionBlockCount(slot, manifest);
            writeManifest(slot, manifest);
            clearPrefix(blocksPrefix(slot));
            clearPrefix(blocksPrefix(pendingOverlaySlot(slot)));
            remove.run(server, pendingIndexSlot(slot));
            if (typeof writePendingIndex === 'function') {
                try { savepoint(writePendingIndex); }
                catch (error) {
                    if (!database.isTransaction) throw error;
                }
            }
            return true;
        });
    }

    return {
        readLedgerManifest,
        readAccountDirectorySidecar,
        writeLedgerSnapshot(slot, meta, createCursor, proof = null) {
            validateIdentity(meta);
            savepoint(() => {
                clearPrefix(blocksPrefix(slot));
                const descriptor = writeBlocks(slot, meta, createCursor);
                const manifest = { ...meta, format: 1, ...descriptor };
                writeManifest(slot, manifest);
                if (typeof proof === 'function') {
                    try {
                        savepoint(() => {
                            const rows = proof();
                            if (!eligibleAccountRows(rows)) return;
                            const encoded = JSON.stringify({ source: accountEvidence(slot, manifest), rows });
                            if (Buffer.byteLength(encoded) > maxAccountProofBytes) return;
                            const text = Buffer.from(encoded);
                            try { write(accountSlot(slot), text); }
                            finally { text.fill(0); }
                        });
                    } catch (error) {
                        if (!database.isTransaction) throw error;
                    }
                }
                clearPrefix(sectionPrefix(slot));
                clearPrefix(blocksPrefix(indexSlot(slot)));
                clearPrefix(blocksPrefix(pendingOverlaySlot(slot)));
                remove.run(server, pendingIndexSlot(slot));
                trace('ledger_snapshot_written', descriptor.bytes + descriptor.blocks * (wrappedBytes + envelopeBytes));
            });
        },
        publishLedgerSections,
        publishLedgerOverlay,
        readLedgerOverlay(slot, manifest) {
            if (manifest.format !== 5) throw integrity();
            return readText(pendingOverlaySlot(slot), { ...manifest, ...manifest.changes });
        },
        readLedgerSection,
        verifyLedgerSnapshot(slot, manifest) {
            trace('ledger_snapshot_verify_start');
            verifyPublishedLedger(slot, manifest);
        },
        readLedgerSnapshot(slot, manifest) {
            if (manifest.format === 5) throw integrity();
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
