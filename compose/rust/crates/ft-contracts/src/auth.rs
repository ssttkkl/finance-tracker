//! 身份操作和传输类型由 identity.json 生成。
pub struct Operation<Input, Output> {
    pub method: &'static str,
    pub path: &'static str,
    pub(crate) types: std::marker::PhantomData<fn(Input) -> Output>,
}

include!(concat!(env!("OUT_DIR"), "/identity.rs"));
