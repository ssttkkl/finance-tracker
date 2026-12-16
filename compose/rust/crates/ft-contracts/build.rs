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
            assert_eq!(default, "");
            out.push_str("#[serde(default)] ");
        }
        let rust = if let Some(item) = ty.strip_suffix("[]") {
            format!("Vec<{item}>")
        } else if let Some(item) = ty.strip_suffix('?') {
            format!("Option<{item}>")
        } else {
            ty.to_string()
        };
        writeln!(out, "pub {name}: {rust},").unwrap();
    }
}

fn main() {
    println!("cargo:rerun-if-changed=identity.json");
    let schema: Value = serde_json::from_str(include_str!("identity.json")).unwrap();
    let mut out = String::new();
    let roles = schema["roles"].as_object().unwrap();
    out.push_str("#[derive(Debug,Clone,serde::Serialize,serde::Deserialize)] #[serde(rename_all=\"lowercase\")] pub enum Role {");
    for role in roles.keys() {
        writeln!(out, "{}{},", role[..1].to_uppercase(), &role[1..]).unwrap();
    }
    out.push_str("}\n");
    for name in schema["models"].as_object().unwrap().keys() {
        writeln!(
            out,
            "#[derive(Clone,serde::Serialize,serde::Deserialize)] pub struct {name} {{"
        )
        .unwrap();
        emit_fields(&mut out, name, &schema);
        out.push_str("}\n");
    }
    for (name, op) in schema["operations"].as_object().unwrap() {
        let input = op[2].as_str().unwrap_or("()");
        let output = op[3].as_str().unwrap();
        writeln!(out, "pub const {}: Operation<{input},{output}> = Operation {{ method:{}, path:{}, types:std::marker::PhantomData }};", name.to_uppercase(), op[0], op[1]).unwrap();
    }
    out.push_str("#[macro_export] macro_rules! identity_routes { () => { axum::Router::new()");
    for (name, op) in schema["operations"].as_object().unwrap() {
        let method = op[0].as_str().unwrap().to_ascii_lowercase();
        writeln!(
            out,
            ".route({}, axum::routing::{method}(crate::{name}))",
            op[1]
        )
        .unwrap();
    }
    out.push_str("} }");
    let dir = std::path::PathBuf::from(std::env::var_os("OUT_DIR").unwrap());
    std::fs::write(dir.join("identity.rs"), out).unwrap();
}
