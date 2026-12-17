use ft_core::{FtError, FtResult};
use std::{fmt, sync::Arc};

#[derive(Clone, Default, PartialEq, Eq)]
pub struct OriginalRow(Arc<str>);

impl fmt::Debug for OriginalRow {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("OriginalRow")
    }
}

impl OriginalRow {
    pub(crate) fn from_fields(fields: impl IntoIterator<Item = (String, String)>) -> Self {
        let object = fields
            .into_iter()
            .map(|(k, v)| (k, serde_json::Value::String(v)))
            .collect::<serde_json::Map<_, _>>();
        Self(serde_json::Value::Object(object).to_string().into())
    }

    pub fn from_worker(json: String) -> FtResult<Self> {
        serde_json::from_str::<std::collections::BTreeMap<String, String>>(&json)
            .map_err(|_| FtError::internal("worker_response_invalid"))?;
        Ok(Self(json.into()))
    }

    pub fn json(&self) -> FtResult<&str> {
        if self.0.is_empty() {
            return Err(FtError::bad_request("import_parse_failed"));
        }
        Ok(&self.0)
    }
}
