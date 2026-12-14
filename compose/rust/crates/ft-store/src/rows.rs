//! 行解码：两个方言共用同一套按列名读取的辅助函数。

use ft_core::error::{FtError, FtResult};
use sqlx::Row;

fn decode_error(column: &str, err: sqlx::Error) -> FtError {
    tracing::error!(column, error = %err, "row decode failed");
    FtError::internal("storage_decode_failed")
}

pub fn get_str<R>(row: &R, name: &str) -> FtResult<String>
where
    R: Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    row.try_get(name).map_err(|err| decode_error(name, err))
}

pub fn get_opt_str<R>(row: &R, name: &str) -> FtResult<Option<String>>
where
    R: Row,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    row.try_get(name).map_err(|err| decode_error(name, err))
}

pub fn get_i64<R>(row: &R, name: &str) -> FtResult<i64>
where
    R: Row,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    match row.try_get::<i64, _>(name) {
        Ok(value) => Ok(value),
        Err(widen) => match row.try_get::<i32, _>(name) {
            Ok(value) => Ok(i64::from(value)),
            Err(_) => Err(decode_error(name, widen)),
        },
    }
}

pub fn get_opt_i64<R>(row: &R, name: &str) -> FtResult<Option<i64>>
where
    R: Row,
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i32>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    match row.try_get::<Option<i64>, _>(name) {
        Ok(value) => Ok(value),
        Err(widen) => match row.try_get::<Option<i32>, _>(name) {
            Ok(value) => Ok(value.map(i64::from)),
            Err(_) => Err(decode_error(name, widen)),
        },
    }
}

pub fn get_bool<R>(row: &R, name: &str) -> FtResult<bool>
where
    R: Row,
    for<'a> bool: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    match row.try_get::<bool, _>(name) {
        Ok(value) => Ok(value),
        Err(widen) => match row.try_get::<i64, _>(name) {
            Ok(value) => Ok(value != 0),
            Err(_) => Err(decode_error(name, widen)),
        },
    }
}
