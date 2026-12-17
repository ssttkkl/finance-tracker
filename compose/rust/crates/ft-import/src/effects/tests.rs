use super::*;
use serde_json::Value;

#[test]
fn existing_source_vectors() {
    let cases:Vec<Value>=serde_json::from_str(include_str!("../../../../../business-domain/src/commonTest/resources/oracles/python-cash-source-effects.json")).unwrap();
    assert_eq!(cases.len(), 2208);
    let mut failed = 0;
    for (index, row) in cases.iter().enumerate() {
        let i = &row["input"];
        let values = &i["values"];
        let raw = values["source_payload"]
            .as_object()
            .cloned()
            .unwrap_or_default();
        let cells = serde_json::from_value(Value::Object(raw)).unwrap();
        let source = i["source"].as_str().unwrap();
        let original = serde_json::from_value(Value::Object(
            i["explanation"].as_object().cloned().unwrap_or_default(),
        ))
        .unwrap();
        let amount = values["amount"]
            .as_str()
            .map(|a| Amount::from_fact(a).unwrap());
        let patch = i["patch"].as_object().unwrap();
        let keep = patch.contains_key("note")
            || i["protected"]
                .as_array()
                .unwrap()
                .iter()
                .any(|k| k == "note");
        let note = if patch.contains_key("source_payload") && !keep {
            source_note(source, &cells)
        } else {
            values["note"].as_str().unwrap().into()
        };
        let explanation = if patch.contains_key("source_payload") || patch.contains_key("amount") {
            Value::Object(explain(source, &cells, amount.as_ref(), &original))
        } else if patch.contains_key("record_type") || patch.contains_key("record_subtype") {
            Value::Object(stored(&original))
        } else {
            Value::Null
        };
        if row["values"]["note"] != note || explanation != row["explanation"] {
            failed += 1;
            if failed <= 8 {
                eprintln!(
                    "{} {} note={:?} expected={:?} actual={} expected={}",
                    index, source, note, row["values"]["note"], explanation, row["explanation"]
                );
            }
        }
    }
    assert_eq!(failed, 0);
}
