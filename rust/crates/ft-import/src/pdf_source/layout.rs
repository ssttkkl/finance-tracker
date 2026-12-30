//! PDFium 给出内容流中的文字和位置，旋转前后的坐标不能混用。
//! 只用坐标辨认列。金额始终来自该列原文。
use crate::RowIssue;
use ft_core::{FtError, FtResult};

type Point = [f32; 2];

#[derive(Default)]
pub struct Page {
    pub(super) text: String,
    runs: Vec<(usize, Point)>,
    length: usize,
}

impl From<String> for Page {
    fn from(text: String) -> Self {
        Self {
            text,
            ..Self::default()
        }
    }
}

impl Page {
    /// 同一个文本块内的空格属于原文。块间换行供卡号等表头字段识别。
    pub fn add_run(&mut self, text: &str, first: Point, last: Point) -> FtResult<()> {
        if text.is_empty() {
            return Ok(());
        }
        if self.runs.len() >= super::MAX_PDF_BYTES / size_of::<(usize, Point)>() {
            return Err(FtError::new(413, "import_file_too_large"));
        }
        let center = [(first[0] + last[0]) / 2., (first[1] + last[1]) / 2.];
        self.runs.push((self.length, center));
        self.text.push_str(text);
        self.text.push('\n');
        self.length += text.len();
        Ok(())
    }

    pub(super) fn columns<const N: usize>(
        &self,
        body: &str,
        header: [&str; N],
    ) -> Option<Columns<'_, N>> {
        let mut centers = [[0.; 2]; N];
        let start = body.find(&header.concat())?;
        let i = self.runs.binary_search_by_key(&start, |r| r.0).ok()?;
        let mut offset = start;
        for (k, label) in header.iter().enumerate() {
            let &(at, center) = self.runs.get(i + k)?;
            if at != offset {
                return None;
            }
            centers[k] = center;
            offset += label.len();
        }
        // 沿表头方向投影，页旋转不改变字段与表头的相对位置。
        let axis = [
            centers[N - 1][0] - centers[0][0],
            centers[N - 1][1] - centers[0][1],
        ];
        let positions = centers.map(|p| project(p, axis));
        if positions
            .windows(2)
            .any(|w| !w[0].is_finite() || !w[1].is_finite() || w[0] >= w[1])
        {
            return None;
        }
        Some(Columns {
            runs: &self.runs,
            positions,
            axis,
        })
    }
}

fn project([x, y]: Point, axis: Point) -> f32 {
    x * axis[0] + y * axis[1]
}

pub(super) struct Columns<'a, const N: usize> {
    runs: &'a [(usize, Point)],
    positions: [f32; N],
    axis: Point,
}

impl<const N: usize> Columns<'_, N> {
    pub(super) fn read<'a>(&self, start: usize, tail: &'a str) -> Result<[&'a str; N], RowIssue> {
        let start_run = self
            .runs
            .binary_search_by_key(&start, |r| r.0)
            .map_err(|_| RowIssue::Structure)?;
        let mut offsets = [tail.len(); N];
        let mut previous = None;
        for &(at, center) in &self.runs[start_run..] {
            if at >= start + tail.len() {
                break;
            }
            let p = project(center, self.axis);
            let col = self
                .positions
                .windows(2)
                .take_while(|w| p > (w[0] + w[1]) / 2.)
                .count();
            // 户名和场所会折行。金额和余额只能各占一格，不能拼接相邻数字。
            if !p.is_finite() || previous.is_some_and(|last| col < last || (last == col && col < 2))
            {
                return Err(RowIssue::Structure);
            }
            offsets[col] = offsets[col].min(at - start);
            previous = Some(col);
        }
        for i in (1..N).rev() {
            offsets[i - 1] = offsets[i - 1].min(offsets[i]);
        }
        Ok(std::array::from_fn(|i| {
            let end = offsets.get(i + 1).copied().unwrap_or(tail.len());
            &tail[offsets[i]..end]
        }))
    }
}
