//! 仅供隔离解析进程与导入暂存使用。公开的 ParsedRow 不携带原文、卡号或跳过标记。
use ft_core::{FtError, FtResult};
use ft_import::{OriginalRow, ParsedDocument, ParsedRow, SourcePosition, SourceType};
use serde::{ser::SerializeSeq, Deserialize, Serialize, Serializer};

#[derive(Serialize)]
struct DocumentRef<'a> {
    source_type: Option<SourceType>,
    position: Option<SourcePosition>,
    coverage: &'a Option<ft_import::Coverage>,
    owner: &'a Option<String>,
    warnings: &'a [String],
    rows: Rows<'a>,
}

pub(crate) fn document(doc: &ParsedDocument) -> impl Serialize + '_ {
    DocumentRef {
        source_type: doc.source_type,
        position: doc.position,
        coverage: &doc.coverage,
        owner: &doc.owner,
        warnings: &doc.warnings,
        rows: Rows(&doc.rows),
    }
}

struct Rows<'a>(&'a [ParsedRow]);
impl Serialize for Rows<'_> {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let mut seq = serializer.serialize_seq(Some(self.0.len()))?;
        for row in self.0 {
            let original = row
                .original
                .json()
                .map_err(|_| serde::ser::Error::custom("missing original"))?;
            seq.serialize_element(&(row, original, &row.card, row.missing_transfer_direction))?;
        }
        seq.end()
    }
}

#[derive(Deserialize)]
pub(crate) struct Document {
    source_type: Option<SourceType>,
    position: Option<SourcePosition>,
    coverage: Option<ft_import::Coverage>,
    owner: Option<String>,
    warnings: Vec<String>,
    rows: Vec<(ParsedRow, String, Option<String>, bool)>,
}

impl Document {
    pub(crate) fn unpack(self, max: usize) -> FtResult<ParsedDocument> {
        if self.rows.len() > max {
            return Err(FtError::new(422, "import_rows_too_large"));
        }
        let mut rows = Vec::with_capacity(self.rows.len());
        for (mut row, original, card, missing_direction) in self.rows {
            row.missing_transfer_direction = missing_direction;
            row.original = OriginalRow::from_worker(original)?;
            row.card = card;
            rows.push(row);
        }
        Ok(ParsedDocument {
            source_type: self.source_type,
            position: self.position,
            coverage: self.coverage,
            owner: self.owner,
            warnings: self.warnings,
            rows,
        })
    }
}
