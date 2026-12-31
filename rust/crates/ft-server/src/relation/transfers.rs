//! 账号证据只在本次扫描中使用。先按唯一目标分配，再处理短窗口待确认建议。
use super::{graph, storage, Kind, MatchPosition, Proposal, Side, WorkspaceTx, DAY};
use ft_core::{FtError, FtResult};
use std::collections::{BTreeMap, BTreeSet};

type Accounts = BTreeSet<i64>;

#[derive(Default)]
struct Directory {
    full: BTreeMap<String, Accounts>,
    tails: BTreeMap<String, Accounts>,
    registered: Accounts,
}

fn digits(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|c| c.is_ascii_digit())
}

impl Directory {
    async fn load(tx: &mut WorkspaceTx, workspace: &str) -> FtResult<Self> {
        const SQL: &str = "SELECT x.alias_type, x.alias_value, CAST(x.account_id AS BIGINT)
            FROM account_aliases x JOIN accounts a ON a.workspace_id=x.workspace_id AND a.id=x.account_id
            WHERE x.workspace_id=$1 AND a.active AND x.alias_type IN ('account_identifier','card_tail')";
        let rows = match tx {
            WorkspaceTx::Sqlite(db) => {
                sqlx::query_as::<_, (String, String, i64)>(SQL)
                    .bind(workspace)
                    .fetch_all(&mut **db)
                    .await
            }
            WorkspaceTx::Postgres(db) => {
                sqlx::query_as::<_, (String, String, i64)>(SQL)
                    .bind(workspace)
                    .fetch_all(&mut **db)
                    .await
            }
        }
        .map_err(storage)?;
        let mut directory = Self::default();
        for (kind, value, account) in rows {
            directory.register(&kind, value, account);
        }
        Ok(directory)
    }

    fn register(&mut self, kind: &str, value: String, account: i64) {
        if !digits(&value) {
            return;
        }
        let map = match kind {
            "account_identifier" => &mut self.full,
            "card_tail" if value.len() == 4 => &mut self.tails,
            _ => return,
        };
        map.entry(value).or_default().insert(account);
        self.registered.insert(account);
    }

    // None 表示没有合法证据。合法但无命中的账号仍可以排除已登记且不匹配的账户。
    fn matches(&self, value: &str, attrs: &[String]) -> Option<Accounts> {
        let tail = |s: &str| s.len().checked_sub(4).and_then(|n| self.tails.get(&s[n..]));
        if (attrs == ["full"] || attrs == ["masked", "reconstructed"]) && digits(value) {
            return Some(
                self.full
                    .get(value)
                    .or_else(|| tail(value))
                    .cloned()
                    .unwrap_or_default(),
            );
        }
        if attrs == ["tail"] && digits(value) && value.len() == 4 {
            return Some(self.tails.get(value).cloned().unwrap_or_default());
        }
        if attrs != ["masked"] {
            return None;
        }
        let (prefix, rest) = value.split_once('*')?;
        let suffix = rest.trim_start_matches('*');
        if prefix.is_empty() && suffix.is_empty()
            || !prefix
                .bytes()
                .chain(suffix.bytes())
                .all(|b| b.is_ascii_digit())
        {
            return None;
        }
        let mut result = tail(suffix).cloned().unwrap_or_default();
        for (number, owners) in self.full.range(prefix.to_owned()..) {
            if !number.starts_with(prefix) {
                break;
            }
            if number.len() > prefix.len() + suffix.len() && number.ends_with(suffix) {
                result.extend(owners);
            }
        }
        Some(result)
    }
}

type AmountKey = (String, ft_core::cash::Amount);

fn amount_key(side: &Side) -> AmountKey {
    (
        side.part.currency.to_ascii_uppercase(),
        side.part.amount.magnitude(),
    )
}

#[derive(Default)]
pub(super) struct Transfers {
    outgoing: Vec<Side>,
    incoming: BTreeMap<MatchPosition, Side>,
    by_account: BTreeMap<i64, BTreeSet<MatchPosition>>,
    by_amount: BTreeMap<AmountKey, BTreeSet<MatchPosition>>,
    touched: BTreeSet<i64>,
    needs_new_peer: BTreeSet<i64>,
}

impl Transfers {
    pub(super) fn batch(&mut self, side: Side) {
        self.touched.insert(side.part.parent);
        self.track(side);
    }

    pub(super) fn history(&mut self, side: Side, ignored: bool) {
        if self.touched.is_empty() || self.touched.contains(&side.part.parent) {
            return;
        }
        if ignored {
            self.needs_new_peer.insert(side.part.parent);
        }
        self.track(side);
    }

    // 新流水在预览和提交重算时都使用计划内的负编号。仅更正旧流水不能重启曾拒绝的匹配。
    fn eligible(&self, out: i64, incoming: i64) -> bool {
        out < 0
            || incoming < 0
            || ((self.touched.contains(&out) || self.touched.contains(&incoming))
                && !self.needs_new_peer.contains(&out)
                && !self.needs_new_peer.contains(&incoming))
    }

    fn track(&mut self, side: Side) {
        if side.part.amount.negative() {
            self.outgoing.push(side);
        } else {
            let position = side.position();
            self.by_account
                .entry(side.part.account)
                .or_default()
                .insert(position.clone());
            self.by_amount
                .entry(amount_key(&side))
                .or_default()
                .insert(position.clone());
            self.incoming.insert(position, side);
        }
    }

    pub(super) async fn suggest(
        &mut self,
        tx: &mut WorkspaceTx,
        workspace: &str,
    ) -> FtResult<Vec<Proposal>> {
        if self.incoming.is_empty() || self.outgoing.is_empty() {
            return Ok(Vec::new());
        }
        let directory = Directory::load(tx, workspace).await?;
        self.outgoing
            .sort_unstable_by(|a, b| a.order_key().cmp(&b.order_key()));
        let mut queue = BTreeSet::new();
        for (i, out) in self.outgoing.iter().enumerate() {
            if let Some(best) = self.best(i, out, &directory, out.occurred.micros())? {
                queue.insert(best);
            }
        }
        // 队列只保存每笔转出的首选，避免同额密集流水产生全部组合。
        let mut created = Vec::new();
        while let Some(candidate) = queue.pop_first() {
            let i = candidate.index;
            let out = &self.outgoing[i];
            let Some(incoming) = self.incoming.remove(&candidate.destination) else {
                if let Some(next) = self.best(i, out, &directory, candidate.destination.time)? {
                    queue.insert(next);
                }
                continue;
            };
            if let Some(bucket) = self.by_account.get_mut(&incoming.part.account) {
                bucket.remove(&candidate.destination);
            }
            if let Some(bucket) = self.by_amount.get_mut(&amount_key(&incoming)) {
                bucket.remove(&candidate.destination);
            }
            created.push(Proposal::new(
                "transfer_pair",
                out,
                &incoming,
                ("outgoing".into(), "incoming".into()),
            ));
        }
        Ok(created)
    }

    fn best(
        &self,
        index: usize,
        out: &Side,
        directory: &Directory,
        from: i64,
    ) -> FtResult<Option<Candidate>> {
        let attrs: Vec<String> = serde_json::from_str(&out.account_attrs)
            .map_err(|_| FtError::internal("storage_decode_failed"))?;
        let matches = directory.matches(&out.account_number, &attrs);
        // 账号唯一时可跨币种；其他候选必须同币种且精确等额。
        let target = matches
            .as_ref()
            .filter(|ids| ids.len() == 1)
            .and_then(|ids| ids.first());
        let bucket = match target {
            Some(account) => self.by_account.get(account),
            None => self.by_amount.get(&amount_key(out)),
        };
        let Some(bucket) = bucket else {
            return Ok(None);
        };
        let unique = target.is_some();
        let start = out.occurred.micros();
        let end = start + if unique { 7 * DAY } else { 3 * DAY };
        let name = out.counterparty.trim().to_lowercase();
        let mut best: Option<Candidate> = None;
        for pos in bucket.range(MatchPosition::window(from, end)) {
            let incoming = &self.incoming[pos];
            if best
                .as_ref()
                .is_some_and(|candidate| candidate.destination.time != pos.time)
            {
                break;
            }
            if !self.eligible(out.part.parent, pos.parent) {
                continue;
            }
            let account = incoming.part.account;
            if matches.as_ref().is_some_and(|ids| {
                !ids.contains(&account) && (unique || directory.registered.contains(&account))
            }) {
                continue;
            }
            if graph::propose(Kind::TransferPair, &out.part, &incoming.part).is_err() {
                continue;
            }
            let same_name = !name.is_empty() && name == incoming.counterparty.trim().to_lowercase();
            let candidate = Candidate {
                short_window: !unique,
                gap: pos.time - start,
                no_name_match: !same_name,
                index,
                destination: pos.clone(),
            };
            if same_name || name.is_empty() {
                return Ok(Some(candidate));
            }
            best.get_or_insert(candidate);
        }
        Ok(best)
    }
}

// 账号指向优先，按时间差分配，同名仅打破平局。同分时用按来源排序的转出顺序和转入位置。
#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct Candidate {
    short_window: bool,
    gap: i64,
    no_name_match: bool,
    index: usize,
    destination: MatchPosition,
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn explicit_attributes_and_unique_owners() {
        let mut d = Directory::default();
        d.register("account_identifier", "1234567890".into(), 1);
        d.register("card_tail", "7890".into(), 2);
        let owners = |v, attrs: &[&str]| {
            d.matches(v, &attrs.iter().map(|a| a.to_string()).collect::<Vec<_>>())
        };
        assert_eq!(owners("1234567890", &["full"]), Some(Accounts::from([1])));
        assert_eq!(
            owners("1234567890", &["masked", "reconstructed"]),
            Some(Accounts::from([1]))
        );
        assert_eq!(owners("123*890", &["masked"]), Some(Accounts::from([1])));
        assert_eq!(
            owners("12**7890", &["masked"]),
            Some(Accounts::from([1, 2]))
        );
        assert_eq!(owners("7890", &["tail"]), Some(Accounts::from([2])));
        assert_eq!(owners("99997890", &["full"]), Some(Accounts::from([2])));
        assert_eq!(owners("99999999", &["full"]), Some(Accounts::new()));
        for attrs in [
            &[][..],
            &["tail"],
            &["masked"],
            &["full", "full"],
            &["reconstructed", "masked"],
        ] {
            assert_eq!(owners("1234567890", attrs), None);
        }
        assert_eq!(owners("1*2*3", &["masked"]), None);
        assert_eq!(owners("****", &["masked"]), None);
    }
}
