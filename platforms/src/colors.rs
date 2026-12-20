//! Keep the selected appearance and its effective color in one transaction.
//! Color 0 is a reference to each style's recommended swatch.
use serde_json::{json, Value};

pub fn change(doc: &mut Value, style: &str, key: &str, value: i32) {
    if key == style && doc["rememberAccent"] == 1 {
        let old = doc[style].as_i64().unwrap_or(0);
        if old != i64::from(value) {
            // Read only validated swatches. Private slots cannot be addressed
            // by the public preference API.
            let color = doc[format!("accent.{value}")]
                .as_i64()
                .filter(|n| (0..=16).contains(n))
                .unwrap_or(0);
            doc["accent"] = json!(color);
        }
    }
    doc[key] = json!(value);
    if (key == style || key == "accent" || key == "rememberAccent") && doc["rememberAccent"] == 1 {
        let current = doc[style].as_i64().unwrap_or(0);
        doc[format!("accent.{current}")] = json!(doc["accent"].as_i64().unwrap_or(0));
    }
}

#[test]
fn styles_remember_accent_or_follow_recommended() {
    let mut doc = json!({});
    change(&mut doc, "look", "accent", 9);
    change(&mut doc, "look", "look", 4);
    assert_eq!(doc["accent"], 9);
    change(&mut doc, "look", "rememberAccent", 1);
    change(&mut doc, "look", "look", 5);
    assert_eq!(doc["accent"], 0);
    change(&mut doc, "look", "accent", 16);
    change(&mut doc, "look", "look", 4);
    assert_eq!(doc["accent"], 9);
    change(&mut doc, "look", "accent", 0);
    change(&mut doc, "look", "look", 5);
    assert_eq!(doc["accent"], 16);
    change(&mut doc, "look", "look", 4);
    assert_eq!(doc["accent"], 0);
    doc["accent.7"] = json!(-2);
    change(&mut doc, "look", "look", 7);
    assert_eq!(doc["accent"], 0);
}
