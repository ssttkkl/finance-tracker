use serde_json::Value;
use std::fmt::Write;

fn emit_fields(out: &mut String, model: &str, schema: &Value) {
    let fields = &schema["models"][model];
    for (name, value) in fields.as_object().unwrap() {
        let ty = value.as_str().unwrap();
        if name == "extends" {
            emit_fields(out, ty, schema);
            continue;
        }
        if let Some(default) = schema["defaults"][model].get(name) {
            if default.is_i64() {
                write!(out, "#[serde(default = \"{model}::default_{name}\")] ").unwrap();
            } else {
                assert_eq!(default, "");
                out.push_str("#[serde(default)] ");
            }
        }
        let rust = rust_type(ty);
        let name = if name == "type" { "r#type" } else { name };
        writeln!(out, "pub {name}: {rust},").unwrap();
    }
}

fn rust_type(ty: &str) -> String {
    if let Some(item) = ty.strip_suffix('?') {
        return format!("Option<{}>", rust_type(item));
    }
    if let Some(item) = ty.strip_suffix("[]") {
        return format!("Vec<{}>", rust_type(item));
    }
    match ty {
        "JsonObject" => {
            "std::collections::BTreeMap<String,Box<serde_json::value::RawValue>>".into()
        }
        "IdSet" => "std::collections::BTreeSet<String>".into(),
        "FilterMap" => "std::collections::BTreeMap<String,Option<String>>".into(),
        _ => ty.into(),
    }
}

fn main() {
    for (file, module) in [
        ("identity.json", "identity"),
        ("investment.json", "investment"),
        ("cash-ledger.json", "cash_ledger"),
    ] {
        println!("cargo:rerun-if-changed={file}");
        let schema: Value = serde_json::from_str(&std::fs::read_to_string(file).unwrap()).unwrap();
        generate(&schema, module);
    }
}

fn generate(schema: &Value, module: &str) {
    let mut out = String::new();
    if let Some(reasons) = schema["issue_reasons"].as_object() {
        out.push_str(
            "pub fn cash_issue_reason(code:&str) -> (&'static str, &'static str) { match code {",
        );
        for (code, pair) in reasons {
            writeln!(
                out,
                "{code:?} => ({:?},{:?}),",
                pair[0].as_str().unwrap(),
                pair[1].as_str().unwrap()
            )
            .unwrap();
        }
        out.push_str(r#"_ => ("这条记录暂时无法处理，可稍后重试", "retry") }}"#);
    }
    if let Some(roles) = schema["roles"].as_object() {
        out.push_str("#[derive(Debug,Clone,serde::Serialize,serde::Deserialize)] #[serde(rename_all=\"lowercase\")] pub enum Role {");
        for role in roles.keys() {
            writeln!(out, "{}{},", role[..1].to_uppercase(), &role[1..]).unwrap();
        }
        out.push_str("}\n");
    }
    for name in schema["models"].as_object().unwrap().keys() {
        if schema["inputs"]
            .as_array()
            .is_some_and(|models| models.iter().any(|m| m == name))
        {
            out.push_str("#[derive(Clone,serde::Serialize,serde::Deserialize)] #[serde(deny_unknown_fields)] ");
        } else {
            out.push_str("#[derive(Clone,serde::Serialize,serde::Deserialize)] ");
        }
        writeln!(out, "pub struct {name} {{").unwrap();
        emit_fields(&mut out, name, schema);
        out.push_str("}\n");
        if let Some(defaults) = schema["defaults"][name].as_object() {
            for (field, value) in defaults {
                if let Some(number) = value.as_i64() {
                    let ty = schema["models"][name][field].as_str().unwrap();
                    writeln!(
                        out,
                        "impl {name} {{ fn default_{field}() -> {ty} {{ {number} }} }}"
                    )
                    .unwrap();
                }
            }
        }
    }
    for (name, op) in schema["operations"].as_object().unwrap() {
        let input = op[2].as_str().unwrap_or("()");
        let output = op[3].as_str().unwrap();
        writeln!(out, "pub const {}: Operation<{input},{output}> = Operation {{ method:{}, path:{}, types:std::marker::PhantomData }};", name.to_uppercase(), op[0], op[1]).unwrap();
    }
    writeln!(
        out,
        "#[macro_export] macro_rules! {module}_routes {{ ($handlers:ident) => {{ axum::Router::new()"
    )
    .unwrap();
    for (name, op) in schema["operations"].as_object().unwrap() {
        let method = op[0].as_str().unwrap().to_ascii_lowercase();
        writeln!(
            out,
            ".route({}, axum::routing::{method}($handlers::{name}))",
            op[1]
        )
        .unwrap();
    }
    out.push_str("} }");
    let dir = std::path::PathBuf::from(std::env::var_os("OUT_DIR").unwrap());
    std::fs::write(dir.join(format!("{module}.rs")), out).unwrap();
}
