package com.finance.tracker.data

internal val ledgerAssistantFtApi = """
    The global ft API reads only the signed-in workspace's local ledger. It does not write data.
    Call the following examples as run_script function bodies. Expose only the small result needed
    for the answer; keep transaction rows and private notes on the device.

    ## Public types

    ```ts
    type Decimal = string; // Exact signed decimal text. Do not coerce it to Number to sum amounts.
    type Id = string; // Use IDs as returned, even if they look numeric.
    type Account = { id: Id; name: string; type: string; active?: boolean; currencies?: string[] | null };
    type DirectoryCategory = {
      id: Id; parent_id: Id | null; name: string; description: string | null; path: string[];
      depth: number; sort_order: number; revision: number;
    };
    type ProjectionCategory = {
      id: Id; name: string; parent_id?: Id | null; description?: string | null;
      path?: { id: Id; name: string }[]; depth?: number; sort_order?: number; revision?: number;
    };
    type Transaction = {
      projection_id: Id; occurred_at: string | null; amount: Decimal | null; currency: string | null;
      economic_type: string | null; record_id: Id; transaction_id: Id;
      account?: Account | null; category?: ProjectionCategory | null; counterparty?: string; note?: string;
      business_label?: string | null; composition?: string[]; member_count?: number;
      accepted_relation_summary?: { kind: string; count?: number }[];
      source_type?: string | null; source_types?: string[]; visible?: boolean; hidden_reason?: string | null;
      transfer?: {
        from_account: Account; from_amount: Decimal; from_currency: string;
        to_account: Account; to_amount: Decimal; to_currency: string;
      } | null;
      state?: string; statistics_eligible?: boolean; attention_count?: number; confirmation_status?: string;
      projection_version?: Id | null; entry_id?: Id | null; record_type?: string | null;
      record_subtype?: string | null; attention_codes?: string[];
    };
    type Filter = {
      date_from?: string; date_to?: string; time_zone_id?: string; account_id?: Id; category_id?: Id;
      currency?: string; economic_type?: string; counterparty?: string; amount_min?: Decimal; amount_max?: Decimal;
    };
    type Summary = {
      workspace_id: Id; ledger_seq: Id; filters: Record<string, string | null>;
      months: { month: string; currencies?: { currency: string; income: Decimal; expense: Decimal }[] }[];
      pending_item_count: number;
    };
    type Detail = {
      group: { projection_version: Id; members: { transaction_id: Id; row_revision: Id; confirmation_status: string }[] };
      entry: Transaction;
      records: {
        id: Id; row_revision: Id; occurred_at?: string | null; amount?: Decimal | null; currency?: string | null;
        counterparty?: string; note?: string; account?: Account | null; account_name?: string | null;
        components?: {
          id: Id; amount?: Decimal | null; currency?: string | null;
          account?: Account | null; account_name?: string | null; label?: string;
        }[];
      }[];
    };
    ```

    Optional properties may be omitted when they have their serializer defaults. An absent account
    active field means true. Empty default strings and arrays may be omitted. Direction and sign are
    part of the ledger semantics; do not take absolute values or add amounts across currencies.

    Filter values must be strings; omit unused keys. Unspecified or null Filter means no filters.
    date_from and date_to are inclusive local dates; use YYYY-MM-DD and a supported IANA time_zone_id
    (for example Asia/Shanghai). Omit date bounds for an open interval. The active round's device zone
    is used when available and can be overridden by an explicit zone. With no round or explicit zone,
    the ledger's existing query default applies. account_id and category_id use directory IDs;
    currency and economic_type use ledger currency and economic type codes, not display labels.
    counterparty is a text filter. amount_min and amount_max are signed decimal bounds.

    ## Failures

    An unavailable local snapshot fails with ledger_read_unavailable: wait for the ledger to become
    available and try again. ledger_changed means the version pinned at the first ft read changed;
    run a fresh script instead of combining snapshots. Await all host calls. Uncaught host failures
    surface as the run_script error code. Inside JS a catch can detect a rejected call, but the Error
    exposes only the generic message "Ledger host call failed", not the protected error code.
    Invalid arguments require correcting the input. For result_too_large, narrow filters or process a
    small range at a time. Use smaller runs if host call or runtime limits are reached.

    ## ft.accounts.list

    Look up account identifiers and currencies. Signature: ft.accounts.list(): Promise<Account[]>.
    No parameters. Returns account references, including status where present, or [] when empty.
    On ledger_read_unavailable or ledger_changed follow the shared recovery above.

    ```js
    const accounts = await ft.accounts.list();
    return { count: accounts.length, firstId: accounts[0]?.id ?? null };
    ```

    ## ft.categories.list

    Find category IDs and paths. Signature: ft.categories.list(): Promise<DirectoryCategory[]>.
    No parameters. Returns category items (not a directory wrapper); path is a list of names and
    parent_id is null at the root. An empty directory returns []. Retry local snapshot failures as above.

    ```js
    const categories = await ft.categories.list();
    return { count: categories.length, firstPath: categories[0]?.path ?? null };
    ```

    ## ft.transactions.summarize

    Aggregate matching entries by local month and currency. Signature:
    ft.transactions.summarize(filter?: Filter | null): Promise<Summary>.
    The optional filter uses the defaults and fields above. Returns the applied filters, ledger version,
    a pending item count and monthly totals. Empty matches have no monthly totals (months is []).
    Correct invalid_arguments (including bad ranges or zone); retry snapshot failures as above.

    ```js
    const summary = await ft.transactions.summarize(input.filter);
    return { ledgerSeq: summary.ledger_seq, months: summary.months };
    ```

    ## ft.transactions.list

    Stream matching projected ledger rows using the ledger's list ordering. Signature:
    ft.transactions.list(filter?: Filter | null): AsyncIterable<Transaction>.
    The optional Filter is defined above. Use for await; the host paginates automatically and exposes
    no cursor. An empty result yields zero rows. Stop iteration once you have enough rows.
    Failures can occur on any page. Fix invalid_arguments or narrow an oversized result; if the snapshot
    changed, restart the script from the beginning instead of continuing the old iterator.

    ```js
    for await (const row of ft.transactions.list(input.filter)) {
      return { id: row.projection_id, amount: row.amount, currency: row.currency };
    }
    return null;
    ```

    ## ft.transactions.get

    Inspect one projected transaction and its source records. Signature:
    ft.transactions.get(projectionId: Id): Promise<Detail>.
    The required projectionId is a string of 1 to 4096 characters from list; do not pass a transaction_id or
    numeric value. Returns entry, group membership and sanitized source records. Missing rows reject
    with transaction_not_found; refresh the list and use a current projection_id. Retry ledger_changed
    using a new script; fix invalid_arguments before retrying.

    ```js
    if (typeof input.projectionId !== "string") return null;
    const detail = await ft.transactions.get(input.projectionId);
    return { id: detail.entry.projection_id, sourceCount: detail.records.length };
    ```
""".trimIndent()

internal val ledgerAssistantFtApiDraft = """
    ## ft.transactions.proposeCreate

    Prepare one editable draft for the signed-in user. Signature:
    ft.transactions.proposeCreate(fields: DraftFields): Promise<true>.
    DraftFields contains string amount and record_type (consumption, income or transfer). Use exact
    nonnegative decimal text, positive for transfers. Optional occurred_at is an ISO-8601 timestamp
    with offset; omit it to use the device's current time. For income and expenses, supply known
    account_id, currency, category_id, counterparty, counterparty_account and counterpart account
    format (counterparty_account_attrs: full, tail or masked). For transfers supply known
    from_account_id, to_account_id, from_currency, to_currency and to_amount; the last is for currency
    exchanges. Note is optional. The confirmation form can collect unknown account or currency.

    Success only stages a draft when the entire script finishes successfully. The host then shows
    the existing confirmation card and reports the actual saved or cancelled outcome for this tool call.
    The script itself changes no ledger records. A draft script cannot change conversation files.
    For draft_not_allowed, ask a workspace member with write access. For invalid_arguments or
    draft_account_unavailable/draft_currency_unavailable, correct the supplied fields. Propose only one
    draft per script. For the usual flow, read the ledger-record skill and use its draft.js resource.

    ```js
    return await ft.transactions.proposeCreate(input);
    ```
""".trimIndent()
