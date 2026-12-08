package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill

internal val ledgerAssistantSummaryScript = BuiltinSkillResource("""
    const summary = await ft.transactions.summarize(input.filter);
    return { months: summary.months, pending_item_count: summary.pending_item_count };
""".trimIndent(), executable = true)

internal val ledgerAssistantWorkflowResources = mapOf(
    LedgerAssistantBuiltinSkill.RECORD to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow to prepare one income, expense, or internal transfer. The user can edit and confirm the
            resulting draft. Wait for the host's saved receipt before saying that the ledger changed.
            Ask for a missing amount. The confirmation form can collect an unknown account or currency.
            If no time was requested, omit occurred_at so the host uses the device time.
            Use account and category IDs from the ledger. You can look them up through the
            ledger-transactions skill or the shared ft-api methods.

            Use draft.js with amount and record_type, and include known account_id, currency and occurred_at.
            Use exact nonnegative decimal text and an ISO-8601 timestamp with offset.
            record_type is consumption, income or transfer. For a transfer supply the known values for
            from_account_id, to_account_id, from_currency, to_currency and to_amount. Ordinary records
            may include category_id, counterparty, counterparty_account and counterparty_account_attrs.
            Either mode may include note. The script stages a single draft for confirmation.

            Example run_script arguments:
            {"skill_id":"ledger-record","resource":"draft.js","input":{"account_id":"1","amount":"36.50","currency":"CNY","occurred_at":"2026-12-05T12:00:00+08:00","record_type":"consumption","counterparty":"Lunch"}}
        """.trimIndent()),
        "draft.js" to BuiltinSkillResource("""
            return await ft.transactions.proposeCreate(input);
        """.trimIndent(), executable = true),
    ),
    LedgerAssistantBuiltinSkill.TRANSACTIONS to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow to find transactions or inspect their source records. The shared ft-api
            skill defines filters, timestamps, account IDs, and the distinction between projection_id
            and transaction_id. Use the device zone for relative dates unless the user specifies a zone.
            Ask the user in the conversation if you cannot identify the intended transaction.
            Report results in ordinary Markdown with the exact amounts and currencies.

            search.js accepts input.filter and an optional integer input.limit from 1 to 20 (default 10).
            It returns the first matching rows in ledger order with IDs, dates, amounts and currencies.
            detail.js accepts input.projection_id from search.js and returns the displayed transaction,
            account and number of source records. Accounts and categories can be found by accounts.js
            and categories.js, each with optional input.name for matching and no other parameters.

            Example run_script arguments:
            {"skill_id":"ledger-transactions","resource":"search.js","input":{"filter":{"date_from":"2026-12-01","date_to":"2026-12-06"},"limit":5}}
        """.trimIndent()),
        "search.js" to BuiltinSkillResource("""
            const limit = input.limit ?? 10;
            if (!Number.isInteger(limit) || limit < 1 || limit > 20) throw new Error("Invalid limit");
            const rows = [];
            for await (const row of ft.transactions.list(input.filter)) {
              rows.push({
                projection_id: row.projection_id, occurred_at: row.occurred_at,
                amount: row.amount, currency: row.currency,
                counterparty: row.counterparty?.slice(0, 32) ?? null
              });
              if (rows.length >= limit) break;
            }
            return { rows };
        """.trimIndent(), executable = true),
        "detail.js" to BuiltinSkillResource("""
            const detail = await ft.transactions.get(input.projection_id);
            const row = detail.entry;
            return {
              projection_id: row.projection_id, occurred_at: row.occurred_at,
              amount: row.amount, currency: row.currency, account: row.account?.name ?? null,
              counterparty: row.counterparty?.slice(0, 64) ?? null, source_count: detail.records.length
            };
        """.trimIndent(), executable = true),
        "accounts.js" to BuiltinSkillResource("""
            if (input.name != null && typeof input.name !== "string") throw new Error("Invalid name");
            const rows = await ft.accounts.list();
            const matching = rows.filter(row => !input.name || row.name.includes(input.name));
            return { count: matching.length, accounts: matching.slice(0, 20).map(
              row => ({ id: row.id, name: row.name.slice(0, 40), currencies: row.currencies, active: row.active ?? true })
            ) };
        """.trimIndent(), executable = true),
        "categories.js" to BuiltinSkillResource("""
            if (input.name != null && typeof input.name !== "string") throw new Error("Invalid name");
            const rows = await ft.categories.list();
            const matching = rows.filter(row => !input.name || row.path.some(part => part.includes(input.name)));
            return { count: matching.length, categories: matching.slice(0, 20).map(
              row => ({ id: row.id, path: row.path.join(" / ").slice(0, 64) })
            ) };
        """.trimIndent(), executable = true),
    ),
    LedgerAssistantBuiltinSkill.SUMMARY to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow for cash income and expense totals by local month and currency.
            Determine the requested period and use the effective zone. Ask in the conversation when a
            required filter cannot be resolved. Keep currencies separate and
            use the ledger's exact totals. Present them in Markdown. Consult ft-api for filters and boundary rules. Use the export
            workflow when the user requests a file instead of an answer in the conversation.

            summarize.js takes optional input.filter. It returns monthly currency totals and a pending
            count. For an account breakdown, call by-account.js with the same filter as the earlier
            summary. It reads one ledger version and returns totals per account. If more accounts
            remain, pass result.next_offset as offset and result.ledger_seq as ledger_seq alongside the
            same filter. Discard earlier pages and restart if the script reports ledger_changed.
            Never add different currencies.
            If a broad result exceeds the output budget, narrow the period or use a report.

            Example run_script arguments:
            {"skill_id":"ledger-summary","resource":"summarize.js","input":{"filter":{"date_from":"2026-12-01","date_to":"2026-12-31","time_zone_id":"Asia/Shanghai"}}}
        """.trimIndent()),
        "summarize.js" to ledgerAssistantSummaryScript,
        "by-account.js" to BuiltinSkillResource("""
            const filter = input.filter ?? {};
            const offset = input.offset ?? 0;
            if (!Number.isSafeInteger(offset) || offset < 0) throw new Error("Invalid offset");
            const { pending_item_count, ledger_seq } = await ft.transactions.summarize(filter);
            if (offset > 0 && input.ledger_seq !== ledger_seq) return { error: "ledger_changed" };
            const accounts = (await ft.accounts.list()).filter(
              account => filter.account_id == null || account.id === filter.account_id
            );
            const groups = [];
            for (const account of accounts.slice(offset, offset + 6)) {
              const totals = await ft.transactions.summarize({ ...filter, account_id: account.id });
              if (totals.months.length) {
                groups.push({ account_id: account.id, name: account.name.slice(0, 64), months: totals.months });
              }
            }
            return { groups, pending_item_count, ledger_seq, next_offset: offset + 6 < accounts.length ? offset + 6 : null };
        """.trimIndent(), executable = true),
    ),
)
