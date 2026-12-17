//! 领域原语：金额、时间、规范 JSON、错误。
//!
//! 只放「会决定财务结果」的逻辑；不出现 HTTP、数据库与 UI 关切。

pub mod error;
pub mod json;
pub mod money;
pub mod time;

pub use error::{FtError, FtResult};
pub use money::Money;
pub use time::LedgerTime;
pub mod cash;
pub mod investment;
